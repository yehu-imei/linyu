package com.hualala.linyu.api

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.hualala.linyu.model.AccountInfo
import com.hualala.linyu.model.BaseResponse
import com.hualala.linyu.model.BillDetail
import com.hualala.linyu.model.BillItem
import com.hualala.linyu.model.BleDownRateData
import com.hualala.linyu.model.BleUploadData
import com.hualala.linyu.model.CampusUserInfo
import com.hualala.linyu.model.CloseOrderResult
import com.hualala.linyu.model.DownRateResult
import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.model.GenerateUseCodeResult
import com.hualala.linyu.model.LoginData
import com.hualala.linyu.model.OrderStatus
import com.hualala.linyu.model.ProjectInfo
import com.hualala.linyu.model.UnpaidBill
import com.hualala.linyu.model.UseCodeData
import com.hualala.linyu.model.WalletData
import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val gson = Gson()

private suspend fun Call<ResponseBody>.awaitString(): String {
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { this.cancel() }
        this.enqueue(object : Callback<ResponseBody> {
            override fun onResponse(call: Call<ResponseBody>, response: Response<ResponseBody>) {
                // Reading the body can throw (connection drop, read/call timeout,
                // or the call being cancelled while the body is streaming in).
                // That happens on OkHttp's dispatcher thread, so an uncaught
                // throw here crashes the app instead of failing the request;
                // route it back into the coroutine like onFailure does.
                try {
                    if (response.isSuccessful) {
                        val body = response.body()
                        if (body != null) {
                            val text = body.use { it.string() }
                            if (cont.isActive) cont.resume(text)
                        } else if (cont.isActive) {
                            cont.resumeWithException(Exception("Empty response body"))
                        }
                    } else {
                        // Close the error body so the connection returns to the pool;
                        // polling callers would otherwise leak one per HTTP error.
                        response.errorBody()?.close()
                        response.body()?.close()
                        if (cont.isActive) {
                            cont.resumeWithException(Exception("HTTP ${response.code()}: ${response.message()}"))
                        }
                    }
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }

            override fun onFailure(call: Call<ResponseBody>, t: Throwable) {
                if (cont.isActive) cont.resumeWithException(t)
            }
        })
    }
}

/**
 * 响应信封（success / errorCode / errorMessage / msg）的统一安全解析。
 *
 * 服务端（或中间的网关、校园网认证页）并不保证永远回标准 JSON：空体、HTML
 * 拦截页、`[]`、字段类型漂移（`success:"true"`、`errorCode:"12"`）都真实出现过。
 * 以前这里直接 `asJsonObject` / `asBoolean` / `asInt` 强转，任何一种都会抛
 * IllegalStateException / NumberFormatException 把调用方打崩——而调用方普遍只按
 * 「请求失败」处理异常，崩溃和失败完全是两回事。
 *
 * 规则：
 * - 根节点不是 JSON 对象（空体、HTML、数组、null、坏 JSON）→ [IOException]，
 *   和网络失败走同一条失败路径；
 * - `success` 只认布尔、字符串 "true"/"false"、数字 1/0。缺失、为 null 或
 *   其它任何值时，若同时带 errorMessage / msg 或非零 errorCode，按失败
 *   保留文案（服务端已经把话说清了，抛 IOException 只会把文案丢掉）；
 *   全无信息才抛 [IOException]，绝不猜成成功；
 * - `errorCode` 认数字和数字字符串，解析不了按 0；
 * - `errorMessage` / `msg` 只认基本类型，对象/数组/null 一律当没有；
 * - 失败响应也尝试解析 `data`：307「已有订单」这类失败里 data 带的
 *   orderNo/isOwner 正是恢复流程要的，丢掉就永远恢复不了。data 解析
 *   失败时置 null 并保留 errorMessage，不顶掉服务端的原话。
 */
private class Envelope(
    val root: JsonObject,
    val success: Boolean,
    val errorCode: Int,
    val errorMessage: String?,
    val msg: String?
) {
    fun <T> response(data: T?): BaseResponse<T> =
        BaseResponse(success, data, errorCode, errorMessage, msg)
}

private fun parseEnvelope(json: String): Envelope {
    if (json.isBlank()) throw IOException("Empty response body")
    val root = try {
        JsonParser().parse(json)
    } catch (e: JsonParseException) {
        throw IOException("Response is not valid JSON", e)
    }
    if (root == null || !root.isJsonObject) {
        throw IOException("Response is not a JSON object")
    }
    val obj = root.asJsonObject
    val errorCode = parseErrorCode(obj.get("errorCode"))
    val errorMessage = parseMessage(obj.get("errorMessage"))
    val msg = parseMessage(obj.get("msg"))
    val hasFailureInfo = errorCode != 0 ||
        !errorMessage.isNullOrBlank() || !msg.isNullOrBlank()
    return Envelope(
        root = obj,
        success = parseSuccess(obj.get("success"), hasFailureInfo),
        errorCode = errorCode,
        errorMessage = errorMessage,
        msg = msg
    )
}

private fun parseSuccess(element: JsonElement?, hasFailureInfo: Boolean): Boolean {
    fun unparseable(): Boolean {
        // success 判定不了、但服务端给了错误码/文案：按失败保留文案，
        // 比抛 IOException 把原话丢掉、让上层只能报「网络异常」强。
        if (hasFailureInfo) return false
        throw IOException("Response success field is missing or not parseable")
    }
    if (element == null || !element.isJsonPrimitive) return unparseable()
    val primitive = element.asJsonPrimitive
    return when {
        primitive.isBoolean -> primitive.asBoolean
        primitive.isString -> when (primitive.asString.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> unparseable()
        }
        primitive.isNumber -> when (primitive.asString.trim().toDoubleOrNull()) {
            1.0 -> true
            0.0 -> false
            else -> unparseable()
        }
        else -> unparseable()
    }
}

private fun parseErrorCode(element: JsonElement?): Int {
    if (element == null || !element.isJsonPrimitive) return 0
    val text = element.asJsonPrimitive.asString.trim()
    return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt() ?: 0
}

private fun parseMessage(element: JsonElement?): String? =
    element?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.asString

internal fun <T> parse(json: String, dataClass: Class<T>): BaseResponse<T> {
    val envelope = parseEnvelope(json)
    val dataElement = envelope.root.get("data")
    val data: T? = if (dataElement != null && !dataElement.isJsonNull) {
        try {
            gson.fromJson(dataElement, dataClass)
        } catch (e: JsonParseException) {
            // 成功响应 data 坏了是真异常；失败响应 data 坏了只置 null，
            // errorMessage 还在，不能让解析异常把服务端的原话顶掉。
            if (envelope.success) {
                throw IOException("Response data field is not parseable", e)
            }
            null
        }
    } else null
    return envelope.response(data)
}

internal fun <T> parseList(
    json: String,
    elementClass: Class<T>,
    include: (JsonElement) -> Boolean = { true }
): BaseResponse<List<T>> {
    val envelope = parseEnvelope(json)
    val dataElement = envelope.root.get("data")
    val data: List<T>? = when {
        dataElement == null || dataElement.isJsonNull -> null
        !dataElement.isJsonArray ->
            if (envelope.success) {
                throw IOException("Response data field is not a JSON array")
            } else null
        else -> {
            val result = mutableListOf<T>()
            var malformed = false
            for (item in dataElement.asJsonArray) {
                if (item.isJsonNull || !include(item)) continue
                val parsed = try {
                    gson.fromJson(item, elementClass)
                } catch (e: JsonParseException) {
                    if (envelope.success) {
                        throw IOException("Response data item is not parseable", e)
                    }
                    malformed = true
                    null
                }
                if (parsed != null) result.add(parsed)
            }
            if (malformed) null else result
        }
    }
    return envelope.response(data)
}

suspend fun QzxyService.loginSafe(
    telephone: String,
    password: String,
    phoneSystem: String = "android",
    type: Int = 0,
    version: String = "6.5.28"
): BaseResponse<LoginData> = parse(login(telephone, password, phoneSystem, type, version).awaitString(), LoginData::class.java)

suspend fun QzxyService.getWalletSafe(): BaseResponse<WalletData> =
    parse(getWallet().awaitString(), WalletData::class.java)

suspend fun QzxyService.getUserProjectsSafe(auth: Map<String, String>): BaseResponse<List<UserProjectItem>> =
    parseList(getUserProjects(auth).awaitString(), UserProjectItem::class.java)

suspend fun QzxyService.getDeviceInfoSafe(mac: String): BaseResponse<DeviceInfo> {
    val response = parse(getDeviceInfo(mac).awaitString(), DeviceInfo::class.java)
    return if (response.success && response.data?.hasDeviceIdentity == false) {
        response.copy(success = false, data = null, errorMessage = "设备信息不完整，请刷新后重试")
    } else response
}

suspend fun QzxyService.downRateSafe(
    xfModel: Int = 0,
    snCode: String,
    auth: Map<String, String>
): BaseResponse<DownRateResult> = parse(downRate(xfModel, snCode, auth).awaitString(), DownRateResult::class.java)

suspend fun QzxyService.closeOrderSafe(
    snCode: String,
    orderNo: String,
    auth: Map<String, String>
): BaseResponse<Unit> = parse(closeOrder(snCode, orderNo, auth).awaitString(), Unit::class.java)

suspend fun QzxyService.downRateResultSafe(
    snCode: String,
    auth: Map<String, String>
): BaseResponse<DownRateResult> = parse(downRateResult(snCode, auth).awaitString(), DownRateResult::class.java)

suspend fun QzxyService.closeOrderResultSafe(
    snCode: String,
    orderNo: String,
    auth: Map<String, String>
): BaseResponse<CloseOrderResult> = parse(closeOrderResult(snCode, orderNo, auth).awaitString(), CloseOrderResult::class.java)

suspend fun QzxyService.consumeOrderResultSafe(
    snCode: String,
    orderNo: String,
    auth: Map<String, String>
): BaseResponse<CloseOrderResult> = parse(consumeOrderResult(snCode, orderNo, auth).awaitString(), CloseOrderResult::class.java)

/**
 * 同上，但要**原始响应体**。
 *
 * ## 为什么留这条口子
 *
 * 这个接口的响应结构以前一直没抓到过（`API-qzxy.md` 里只有汇总表和 Retrofit 签名，
 * 没有响应样例），当时的解析模型是拿隔壁接口套的、纯猜。
 * 09-18 真机跑通后已经拿到真实结构（见下方 `ConsumeOrderResult`），
 * 但**解析仍然走原始串**，理由有两条：
 *
 * 1. **字段名可能因学校而异**。目前只有一个学校（某职业技术大学）的样本，
 *    而服务端在别的接口上确实有过按学校改字段名的先例（见 `CloseOrderResult` 的注释）。
 *    按名字找金额比死认一个字段名耐操。
 * 2. **出问题时日志里得有官方原话**。用户报「结算金额不对」，让他导出日志，
 *    原始响应直接摆在那儿，不用再让他去抓包。
 *
 * `parse()` 会把 JSON 吃干抹净只吐 `BaseResponse<T>`，原始串在那一层就丢了，
 * 所以要拿原话就必须从这儿绕过去。
 */
suspend fun QzxyService.consumeOrderResultRaw(
    snCode: String,
    orderNo: String,
    auth: Map<String, String>
): String = consumeOrderResult(snCode, orderNo, auth).awaitString()

suspend fun QzxyService.queryUsingSafe(
    xfModel: Int = 0,
    snCode: String,
    auth: Map<String, String>
): BaseResponse<OrderStatus> = parse(queryUsing(xfModel, snCode, auth).awaitString(), OrderStatus::class.java)

suspend fun QzxyService.getBillListSafe(
    month: String,
    billRequestType: Int = 2,
    auth: Map<String, String> = emptyMap()
): BaseResponse<List<BillItem>> = parseList(
    getBillList(month, billRequestType, auth).awaitString(), BillItem::class.java
) { element ->
    if (!element.isJsonObject) return@parseList false
    val row = element.asJsonObject
    row.get("consumeBillDTO")?.isJsonObject == true &&
        nonConsumptionBillFields.none { row.get(it)?.isJsonNull == false }
}

private val nonConsumptionBillFields = listOf(
    "rechargeBillDTO", "refundBillDTO", "monthCardBillDTO", "laundryBillDTO"
)

/** 跨项目账单采用 MudLife 的全类型查询，由解析器只保留用水消费记录。 */
suspend fun QzxyService.getProjectBillListSafe(
    month: String,
    session: ProjectAuthContext,
    source: ProjectAuthContext
): BaseResponse<List<BillItem>> = getBillListSafe(
    month = month,
    billRequestType = if (source.projectId == session.projectId) 2 else 0,
    auth = source.fields()
)

suspend fun QzxyService.getBillDetailSafe(
    orderId: String,
    consumeDate: String
): BaseResponse<BillDetail> = parse(getBillDetail(orderId, consumeDate).awaitString(), BillDetail::class.java)

suspend fun QzxyService.updateUseCodeStatusSafe(
    status: Int,
    auth: Map<String, String>
): BaseResponse<Unit> = parse(updateUseCodeStatus(status, auth).awaitString(), Unit::class.java)

suspend fun QzxyService.getUseCodeSafe(): BaseResponse<UseCodeData> =
    parse(getUseCode().awaitString(), UseCodeData::class.java)

suspend fun QzxyService.generateUseCodeSafe(
    auth: Map<String, String>
): BaseResponse<GenerateUseCodeResult> =
    parse(generateUseCode(auth).awaitString(), GenerateUseCodeResult::class.java)

suspend fun QzxyService.setUseCodeSafe(
    useCode: String,
    auth: Map<String, String>
): BaseResponse<Unit> = parse(setUseCode(useCode, auth).awaitString(), Unit::class.java)

suspend fun QzxyService.getVerificationCodeSafe(
    telephone: String,
    secret: String,
    typeId: Int = 3
): BaseResponse<Unit> =
    parse(getVerificationCode(telephone, secret, typeId).awaitString(), Unit::class.java)

suspend fun QzxyService.registerAndLoginSafe(telephone: String, smsCode: String): BaseResponse<LoginData> =
    parse(registerAndLogin(telephone, smsCode).awaitString(), LoginData::class.java)

// ── 账号信息 / 一卡通 ──

suspend fun QzxyService.getAccountInfoSafe(): BaseResponse<AccountInfo> =
    parse(getAccountInfo().awaitString(), AccountInfo::class.java)

/** 字段是 [getAccountInfoSafe] 的超集，复用同一个模型即可（Gson 只映射存在的字段） */
suspend fun QzxyService.getBindCardInfoSafe(): BaseResponse<AccountInfo> =
    parse(getBindCardInfo().awaitString(), AccountInfo::class.java)

suspend fun QzxyService.forgetPasswordSafe(
    password: String,
    code: String,
    auth: Map<String, String>
): BaseResponse<Unit> = parse(forgetPassword(password, code, auth).awaitString(), Unit::class.java)

suspend fun QzxyService.getProjectInfoSafe(): BaseResponse<ProjectInfo> =
    parse(getProjectInfo().awaitString(), ProjectInfo::class.java)

// ── 残留账单的手动代扣 ──

suspend fun QzxyService.queryUnpaidBillsSafe(auth: Map<String, String>): BaseResponse<List<UnpaidBill>> =
    parseList(queryUnpaidBills(auth).awaitString(), UnpaidBill::class.java)

/**
 * 手动请求代扣。
 *
 * body 是 **JSON**（本项目唯一一个），字段固定就那几个，直接拼更省事——
 * 但**值必须转义**，所以走 Gson 而不是字符串模板。
 *
 * ⚠️ `phoneSystem` 传 `WeChat` 是**照抄抓包**的。这个接口是官方 App 里那个 H5
 * 页面调的，和 Android 原生请求（`phoneSystem=android`）不是一条路。
 * 服务端万一校验这个字段，传 android 就会被拒；照抄成功过的那份最稳。
 */
suspend fun QzxyService.requestDeductSafe(
    consumeDate: String,
    auth: Map<String, String>,
    deductType: Int = DEDUCT_TYPE
): BaseResponse<Unit> {
    val body = Gson().toJson(
        mapOf(
            "deductType" to deductType,
            "consumeDate" to consumeDate,
            "projectId" to (auth["projectId"] ?: ""),
            "accountId" to (auth["accountId"] ?: ""),
            "loginCode" to (auth["loginCode"] ?: ""),
            "userId" to (auth["userId"] ?: ""),
            "phoneSystem" to "WeChat"
        )
    )
    return parse(requestDeduct(body.toRequestBody(JSON_MEDIA_TYPE)).awaitString(), Unit::class.java)
}

/**
 * 代扣类型。**只有一个样本，不保证是常量**——万一服务端按扣款渠道变，
 * 会返回错误码而不是扣错钱，改这一处即可。
 * 抓包实测 `{"deductType":7,...}` → `{"success":true}`。
 */
const val DEDUCT_TYPE = 7

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

suspend fun QzxyService.getCampusUserInfoSafe(): BaseResponse<CampusUserInfo> =
    parse(getCampusUserInfo().awaitString(), CampusUserInfo::class.java)

suspend fun QzxyService.updatePhoneSafe(
    newTelephone: String,
    code: String,
    auth: Map<String, String>
): BaseResponse<Unit> =
    parse(updatePhone(newTelephone, code, auth).awaitString(), Unit::class.java)

suspend fun QzxyService.updatePasswordSafe(
    oldPassword: String,
    newPassword: String,
    auth: Map<String, String>
): BaseResponse<Unit> =
    parse(updatePassword(oldPassword, newPassword, auth).awaitString(), Unit::class.java)

// ── 蓝牙水表通道 ──
//
// 走这三个接口的设备**没有 4G**，手机是网关：服务端只下发费率包（downData），
// 阀由手机通过 BLE 写进设备。详见 docs/蓝牙表适配调研.md
//
// 服务端自 2026-12 起对旧蓝牙接口拦截 Android 旧客户端标识，仅对 iOS 高版本放行；
// 签名仅由业务字段计算（phoneSystem / version 不参与签名），故仅在此处覆盖蓝牙三接口的平台与版本字段。
internal const val BLE_COMPAT_PHONE_SYSTEM = "ios"
internal const val BLE_COMPAT_VERSION = "6.5.34"

internal fun bleCompatAuth(auth: Map<String, String>): Map<String, String> =
    auth + mapOf(
        "phoneSystem" to BLE_COMPAT_PHONE_SYSTEM,
        "version" to BLE_COMPAT_VERSION
    )

suspend fun QzxyService.bluetoothRateOrderSafe(
    deviceId: String,
    macAddress: String,
    macType: String,
    bigTypeId: String,
    smallTypeId: String,
    protocolType: String,
    randomNumber: String,
    xfModel: String,
    signature: String,
    auth: Map<String, String>
): BaseResponse<BleDownRateData> = parse(
    bluetoothRateOrder(
        deviceId = deviceId,
        macAddress = macAddress,
        macType = macType,
        bigTypeId = bigTypeId,
        smallTypeId = smallTypeId,
        protocolType = protocolType,
        randomNumber = randomNumber,
        xfModel = xfModel,
        signature = signature,
        auth = bleCompatAuth(auth)
    ).awaitString(),
    BleDownRateData::class.java
)

internal fun parseBleUploadResponse(json: String): BaseResponse<BleUploadData> {
    val envelope = parseEnvelope(json)
    val dataElement = envelope.root.get("data")
    val data = if (dataElement != null && dataElement.isJsonObject) {
        val d = dataElement.asJsonObject
        fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            d.get(k)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        }
        // 部分学校蓝牙接口金额字段返回浮点数或浮点字符串（如 "0.0" / 0.0），
        // 直接交给 Gson Int? 会抛 JsonSyntaxException 中断补结算；仅明确整数或 0.0 才转 Int，非零小数留空交账单对账。
        fun milliInt(vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
            val raw = d.get(k)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim()
                ?: return@firstNotNullOfOrNull null
            raw.toIntOrNull() ?: raw.toDoubleOrNull()?.takeIf { it == 0.0 }?.let { 0 }
        }
        BleUploadData(
            clData = str("clData"),
            upMoney = milliInt("upMoney", "consumeMoney"),
            upLeadMoney = milliInt("upLeadMoney", "preDeductMoneyAfter"),
            perMoney = milliInt("perMoney", "preDeductMoney"),
            fishTime = str("fishTime", "consumeTime")
        )
    } else null
    return envelope.response(data)
}

suspend fun QzxyService.bluetoothUploadDataSafe(
    protocolType: String,
    randomNumber: String,
    xfData: String,
    signature: String,
    auth: Map<String, String>
): BaseResponse<BleUploadData> = parseBleUploadResponse(
    bluetoothUploadData(
        protocolType = protocolType,
        randomNumber = randomNumber,
        xfData = xfData,
        signature = signature,
        auth = bleCompatAuth(auth)
    ).awaitString()
)

suspend fun QzxyService.bluetoothFailOrderSafe(
    consumeDate: String,
    signature: String,
    auth: Map<String, String>
): BaseResponse<Unit> = parse(
    bluetoothFailOrder(consumeDate, signature, bleCompatAuth(auth)).awaitString(),
    Unit::class.java
)
