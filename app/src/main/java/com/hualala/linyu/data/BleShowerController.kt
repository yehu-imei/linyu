package com.hualala.linyu.data

import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.api.bluetoothFailOrderSafe
import com.hualala.linyu.api.bluetoothRateOrderSafe
import com.hualala.linyu.api.bluetoothUploadDataSafe
import com.hualala.linyu.api.queryUsingSafe
import com.hualala.linyu.ble.BleConnectResult
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.ble.BleFrame
import com.hualala.linyu.ble.DeviceQueryState
import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.KlcxkjCrypto
import com.hualala.linyu.utils.KlcxkjSigner
import com.hualala.linyu.utils.PrefsHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 蓝牙水表的**开阀 / 结算编排**。
 *
 * 对应 4G 表那条链路的 [ShowerController]——但两者差别很大：
 *
 * | | 4G 表（ShowerController） | 蓝牙表（本类） |
 * |---|---|---|
 * | 控制通道 | 云端下发 | **手机当网关**，BLE 直连 |
 * | 服务端角色 | 直接控制设备 | 只下发费率包、记账 |
 * | 断连后果 | 云端能兜 | **设备可能停在「开了但没记账」** |
 * | 额外依赖 | 无 | 无（签名纯 Kotlin，AES 写回已降级跳过） |
 *
 * ## 完整流程
 *
 * ```
 * 开阀：连接 → 查询状态 → 下费率(HTTP) → 写费率包(BLE 0x21) → 成功
 * 结算：关阀(0x22) → 采集(0x85) → 上传(HTTP) → 解密 → 写回(0x86)
 * ```
 *
 * ## ⚠️ 三个必须守住的点
 *
 * 1. **费率包必须来自服务端**——自己造一个写进设备，可能多扣钱或损坏设备
 * 2. **`randomNumber` 必须用设备给的**——它在状态帧里，本地生成的对不上
 * 3. **确认未写设备才报失败**（[reportFail]）——蓝牙通道没有服务端兜底，
 *    不报的话预扣会一直挂着；但关阀/结算未确认时报失败可能作废订单、
 *    让后续 upload 被拒丢账单，那种情况只能保留 session 重试。
 */
object BleShowerController {

    /** 一次蓝牙用水会话——开阀成功后拿到，结算时要用 */
    data class Session(
        val snCode: String,
        val mac: String,
        /** 设备状态帧里取到的协议版本 */
        val protocolType: String,
        /** 设备给的随机数 */
        val randomNumber: String,
        /** 服务端给的消费时间戳，**失败上报要用** */
        val consumeDate: String,
        val orderNo: String,
        val projectId: String? = null,
        val accountId: String? = null,
        val authOwner: String? = null
    )

    sealed interface OpenOutcome {
        /** 开阀成功（设备已确认） */
        data class Opened(val session: Session) : OpenOutcome

        /**
         * 恢复用水——设备本来就在出水（`state != 0`），且本地有这台设备的活跃订单，
         * 说明是自己上一次没关干净 / App 被杀过。**不再重新开阀**，直接沿用当前
         * 会话进入使用页，让用户能继续计时、也能关阀。
         */
        data class Resumed(val session: Session) : OpenOutcome

        /**
         * 补结算完成——上一笔遗留账单已结清，但设备**不会立即**为下一个订单生成新的
         * randomNumber（只有 rateOrder 时才更新）。立刻开阀会复用旧 random 被服务端
         * 判 `226 加密校验失败`。所以这里断开连接、让上层提示用户**重新点开阀**。
         */
        data class Recovered(val message: String) : OpenOutcome

        /** 明确失败——可以安全重试 */
        data class Failed(val message: String) : OpenOutcome

        /** 设备处于非空闲运行态（他人使用中或状态滞留），不可在运行态直接下发费率 */
        data class Occupied(val message: String) : OpenOutcome

        /**
         * 没确认成功。
         * ⚠️ 费率包**可能已经写进去了**，不能当成失败让用户重试，
         * 也不能当成成功让用户以为能洗澡——要引导他核对设备状态。
         */
        data class Unconfirmed(val message: String) : OpenOutcome

        /**
         * 蓝牙连上了，但设备上**没有水控服务**——这台**不是**蓝牙表。
         *
         * 上层收到这个应当**撤销**「该 snCode 需要蓝牙」的标记：
         * 说明用户当初猜错了，以后再走云端流程就好。
         */
        data class NotBleDevice(val message: String) : OpenOutcome
    }

    sealed interface SettleOutcome {
        /** 服务端已记账；设备清理是否确认单独记录，绝不能因此上报订单失败。 */
        data class Uploaded(val rawUpMoney: Int?, val recordCleared: Boolean) : SettleOutcome

        /** 关阀成功，但尚未确认消费上传成功 */
        data class PartialSettlement(val message: String) : SettleOutcome

        /** 关阀都没成功 */
        data class CloseFailed(val message: String) : SettleOutcome
    }

    /** 上传接口把这些错误码也算成功（服务端历史遗留，不同学校口径不一） */
    private val UPLOAD_OK_CODES = setOf(0, 206, 209)

    /** 设备状态：已关阀但有遗留未结算记录（官方 App 的 stateText="有遗留数据"，需补结算） */
    private const val STATE_PENDING_SETTLE = 3

    /** state=6：实测到的另一种「有遗留数据」状态（官方不识别，先与 3 同处理） */
    private const val STATE_PENDING_SETTLE_ALT = 6

    /**
     * 「签名错误，请更新版本」——服务端认为上传的数据与签名对不上。
     * 定案根因是 xfData 大小写不一致（签名小写、上传字段大写），已在两处统一
     * lowercase；保留此码做兜底识别，避免用户盲目重试。
     */
    private const val ERROR_SIGNATURE_REJECTED = 170

    /** 消费体重载的最小长度：官方 SDK 的基础记录是 42 字节（扩展记录 63 字节） */
    private const val CONSUMPTION_MIN_BYTES = 42

    /** 设备应答里的成功标记字节 */
    private const val ACK_OK = 0x80

    sealed interface CandidateConnectResult {
        data class Ready(val mac: String, val source: MacFormat.BleConnectSource) : CandidateConnectResult
        data object NoService : CandidateConnectResult
        data class Failed(val reason: String) : CandidateConnectResult
    }

    /**
     * 依次尝试连接候选广播地址。
     *
     * - 单候选维持 15s 超时（与历史行为一致）。
     * - 双候选时首候选 8s、后续候选 10s，并在候选之间留出 250ms 给蓝牙栈释放旧连接。
     * - 仅在 [BleConnectResult.Failed.retryableAddress] 为 true 时才尝试下一个候选；
     *   [BleConnectResult.NoService] 与本地错误（无适配器/蓝牙未开/地址无效等）立即终止。
     */
    internal suspend fun connectWithCandidates(
        candidates: List<MacFormat.BleConnectCandidate>,
        connectAttempt: suspend (MacFormat.BleConnectCandidate, Long) -> BleConnectResult,
        betweenAttemptsDelay: suspend (Long) -> Unit = { delay(it) }
    ): CandidateConnectResult {
        if (candidates.isEmpty()) {
            return CandidateConnectResult.Failed("设备缺少有效的蓝牙地址，无法连接")
        }
        var lastError = "连接超时，请靠近设备后重试"
        for ((index, candidate) in candidates.withIndex()) {
            val timeoutMs = when {
                candidates.size == 1 -> 15_000L
                index == 0 -> 8_000L
                else -> 10_000L
            }
            when (val cr = connectAttempt(candidate, timeoutMs)) {
                is BleConnectResult.Ready ->
                    return CandidateConnectResult.Ready(candidate.mac, candidate.source)
                is BleConnectResult.NoService ->
                    return CandidateConnectResult.NoService
                is BleConnectResult.Failed -> {
                    lastError = cr.reason
                    if (!cr.retryableAddress || index == candidates.lastIndex) {
                        return CandidateConnectResult.Failed(lastError)
                    }
                    betweenAttemptsDelay(250L)
                }
            }
        }
        return CandidateConnectResult.Failed(lastError)
    }

    /** 使用候选地址策略连接设备，并在连接成功后记住实际命中的空口 MAC。 */
    internal suspend fun connectDevice(
        ble: BleController,
        snCode: String,
        ledgerMac: String,
        realMac: String? = null,
        preferredMac: String? = null,
        diagTag: String = "蓝牙开阀",
        deviceMeta: String = ""
    ): CandidateConnectResult {
        val candidates = MacFormat.connectCandidates(
            ledgerMac = ledgerMac,
            realMac = realMac,
            scannedMac = DeviceInfoCache.broadcastMacFor(snCode),
            savedMac = PrefsHelper.bleConnectMac(snCode),
            preferredMac = preferredMac
        )
        val metaSuffix = if (deviceMeta.isNotBlank()) ", $deviceMeta" else ""
        val result = connectWithCandidates(
            candidates = candidates,
            connectAttempt = { candidate, timeoutMs ->
                AppLogger.i("$diagTag：连接 ${candidate.mac}（source=${candidate.source.tag}$metaSuffix）")
                ble.connect(candidate.mac, timeoutMs = timeoutMs)
            }
        )
        if (result is CandidateConnectResult.Ready) {
            PrefsHelper.saveBleConnectMac(snCode, result.mac)
        }
        return result
    }

    // ════════════════════════════════════════════
    //  开阀
    // ════════════════════════════════════════════

    /**
     * 开阀。
     *
     * @param device    设备信息（要 `macAddress` / `realMac`、`deviceId`、类型 id）
     * @param loginCode 会话密钥，签名用
     * @param telephone 手机号，签名用
     */
    suspend fun openValve(
        ble: BleController,
        device: DeviceInfo,
        loginCode: String,
        telephone: String,
        restoreTarget: ShowerOrderTarget? = null,
        canStartNewOrder: () -> Boolean = { true },
        /** 「结束并开始」：设备被占用时先关阀、结清设备侧遗留记录、重连确认空闲后再申请费率。 */
        forceReplace: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): OpenOutcome {
        // 签名已改为纯 Kotlin 实现（算法见 KlcxkjSigner），不再依赖 native 库，
        // 所以这里没有「加密库不可用」这条分支了。
        if (loginCode.isEmpty() || telephone.isEmpty()) {
            return OpenOutcome.Failed("登录信息不完整，请重新登录")
        }
        val snCode = device.snCode?.takeIf { it.isNotBlank() }
            ?: return OpenOutcome.Failed("设备信息不完整，请刷新后重试")
        val login = NetworkModule.session()
        val context = try { ProjectAuthRepository.forDevice(snCode, device) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { return OpenOutcome.Failed(e.message ?: "设备账户不可用") }
        if (context.loginCode != loginCode || context.telephone != telephone) {
            return OpenOutcome.Failed("登录状态已变化，请重试")
        }

        // realMac 优先：部分设备 macAddress 是虚拟的，连不上。
        //
        // ⚠️ 这里**故意去掉冒号**——服务端接口（`rateOrder` 的 `macAddress` 参数）
        // 要的是无冒号格式 `AABBCCDDEEFF`。
        // 而 BLE 侧 `getRemoteDevice()` 要的是**带冒号**的，那个转换在
        // [BleController.connect] 内部做（只有那一层知道系统的要求）。
        // 两边要求相反，别在这里"统一"成一种。
        val mac = (device.realMac?.takeIf { it.isNotBlank() } ?: device.macAddress.orEmpty())
            .replace(":", "")
            .replace("-", "")
            .uppercase()
        if (mac.length != 12) {
            AppLogger.w("蓝牙开阀中止：MAC 长度不对（$mac）")
            return OpenOutcome.Failed("设备缺少有效的蓝牙地址，无法连接")
        }

        // ⚠️ 连接用的地址**不等于**上面那个（服务端接口要的）地址，别把它俩"统一"成一个。
        //
        // - 服务端接口的 `macAddress` 仍用台账地址 `mac`。
        // - 蓝牙 `getRemoteDevice()` 通过 [connectDevice] 按「扫描实测 → 历史成功 → 台账原址 → 派生地址」
        //   依次尝试，避免把直接广播 `00:15:83:...` 的设备强行改写成不存在的 `C0:15:83:...`。
        //
        // [Session.mac] 存实际连接成功的地址：断开后重连（`ble.connect(session.mac)`）用它。
        val deviceMeta = "type=${device.smallTypeId ?: "-"}, comm=${device.communicationTypeId ?: "-"}, isBle=${device.isBle ?: "-"}"

        // ① 连接
        val connectAddress = when (
            val cr = connectDevice(
                ble = ble,
                snCode = snCode,
                ledgerMac = device.macAddress.orEmpty(),
                realMac = device.realMac,
                diagTag = "蓝牙开阀",
                deviceMeta = deviceMeta
            )
        ) {
            is CandidateConnectResult.Ready -> cr.mac
            is CandidateConnectResult.NoService ->
                return OpenOutcome.NotBleDevice("这台设备不支持蓝牙控制")
            is CandidateConnectResult.Failed ->
                return OpenOutcome.Failed(cr.reason)
        }

        try {
            // ② 查询设备状态——protocolType 和 randomNumber 都必须用设备给的
            var st = ble.query()
                ?: return OpenOutcome.Failed("设备无响应，请靠近后重试")
            AppLogger.i("蓝牙状态：protocol=${st.protocolType} random=${st.randomNumber} state=${st.state}")

            ProjectAuthRepository.requireCurrent(login)
            suspend fun queryCurrentOrder(): com.hualala.linyu.model.BaseResponse<com.hualala.linyu.model.OrderStatus>? {
                val response = try {
                    NetworkModule.apiService.queryUsingSafe(snCode = snCode, auth = context.fields())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) { null }
                ProjectAuthRepository.requireCurrent(login)
                return response
            }

            if (restoreTarget != null) {
                val original = restoreTarget.currentOrder()
                    ?.takeIf { it.snCode == snCode }
                    ?: return OpenOutcome.Failed("原订单无法确认，请核对设备")
                if (st.state == 0) {
                    ble.disconnect()
                    return OpenOutcome.Recovered("设备已关闭")
                }
                if (st.state == STATE_PENDING_SETTLE || st.state == STATE_PENDING_SETTLE_ALT) {
                    // 阀其实已经关了，只剩设备里的遗留未结算记录：交给下面的通用补结算流程，
                    // 不能因为「本地订单号为空」就把用户挡在这里——这台设备已经不出水了。
                    AppLogger.i("蓝牙恢复用水：设备 state=${st.state}，先补结算")
                } else if (st.state != 1) {
                    return OpenOutcome.Failed("原订单无法确认，请在官方客户端核对")
                } else {
                    // 服务端能确认「当前使用中的订单」时，要求它就是本地这一条；明确回
                    // 「他人使用中」同样是反证，不能恢复。确认不了（部分项目 queryUsing
                    // 对正在出水的表返回 data=null）时按本地记录恢复，否则订单号没下发时
                    // 用户永远进不了用水页，也就没法关阀。
                    val server = queryCurrentOrder()
                    if (bleServerContradictsResume(snCode, original.orderNo, server)) {
                        ble.disconnect()
                        return OpenOutcome.Recovered("原订单已被替换，请核对设备")
                    }
                    if (restoreTarget.currentOrder() == null) {
                        return OpenOutcome.Failed("原订单已结束")
                    }
                    val resumedOrderNo = original.orderNo.ifBlank {
                        server?.ownedOrderNo(snCode).orEmpty()
                    }
                    AppLogger.i("蓝牙恢复用水：orderNo=${resumedOrderNo.ifBlank { "服务端未返回" }}")
                    return OpenOutcome.Resumed(Session(
                        snCode, connectAddress, st.protocolType, st.randomNumber, "", resumedOrderNo,
                        context.projectId, context.accountId, login.owner
                    ))
                }
            }

            var pending = PrefsHelper.pendingBleOpen(login.owner, snCode)
            if (pending != null && !forceReplace) {
                if (!pending.matchesDevice(login.owner, context, snCode, connectAddress)) {
                    return OpenOutcome.Unconfirmed("上次开启的设备信息已变化，请核对设备")
                }
                if (st.state == 0) {
                    // 设备确认空闲 ⇒ 费率包没写进去（或已无记录），这时报失败
                    // 释放预扣是安全的。报失败没确认前**保留 pending**，
                    // 下次开启先重试上报，不能清掉后让预扣一直挂着无人重试。
                    if (pending.session.consumeDate.isNotBlank()) {
                        AppLogger.i("蓝牙待确认订单回空闲，补报失败释放预扣：sn=$snCode")
                        if (!reportFailOrGiveUp(loginCode, telephone, pending)) {
                            return OpenOutcome.Failed("上次预扣释放未确认，请稍后重试")
                        }
                    }
                    PrefsHelper.clearPendingBleOpen(pending)
                    return OpenOutcome.Failed("设备当前空闲，请重新开启")
                }
                if (st.state == STATE_PENDING_SETTLE || st.state == STATE_PENDING_SETTLE_ALT) {
                    // 费率包其实写进去了、阀也已关，只剩遗留记录：走补结算
                    // （upload），**不能报 fail**——fail 与 upload 在服务端
                    // 是否互斥未经证实，保守起见已产生消费记录就只走 upload，
                    // 结算没确认前保留 pending 供下次重试。
                    AppLogger.i("蓝牙待确认订单已关阀待结算（state=${st.state}），补结算")
                    val settleResult = settlePending(ble, st, loginCode, telephone, context)
                    if (settleResult !is SettleOutcome.Uploaded) {
                        return OpenOutcome.Failed("设备有未结算记录，自动补结算失败，请稍后重试")
                    }
                    PrefsHelper.clearPendingBleOpen(pending)
                    if (!settleResult.recordCleared) {
                        return OpenOutcome.Failed("账单已结清，设备清理未确认，请靠近后重试")
                    }
                    ble.disconnect()
                    return OpenOutcome.Recovered("上笔账单已结清，请重新开启")
                }
                if (st.state == 1 && pending.session.orderNo.isNotBlank()) {
                    val order = queryCurrentOrder()
                    if (order != null && pending.identifiesRunningOrder(st.state, order)) {
                        ShowerController.ensureActiveOrder(snCode, pending.session.orderNo, device,
                            newOrderStartedAtMs = pending.startedAt, context = context, owner = login.owner)
                        PrefsHelper.clearPendingBleOpen(pending)
                        return OpenOutcome.Resumed(pending.session.copy(
                            protocolType = st.protocolType, randomNumber = st.randomNumber
                        ))
                    }
                }
                if (InstalledPlugins.isInstalled(InstalledPlugins.BLE_IGNORE_OCCUPIED)) {
                    return OpenOutcome.Occupied("上次开启未确认且设备占用中，是否强制重开？")
                }
                return OpenOutcome.Unconfirmed("上次开启结果仍未确认，请检查设备或在官方客户端核对")
            }
            // 2026-10-22 真机实测：0x22 关阀并重连后，水表在「刚关阀→生成待结算记录」过渡态
            // 首次 0x23 可能不回包（同一条 GATT 连接稍等重发即通），不能一超时就立刻拆连接重连。
            suspend fun queryWithRetry(): DeviceQueryState? {
                for (qAttempt in 1..3) {
                    val q = ble.query(timeoutMs = 4_000)
                    if (q != null) return q
                    if (qAttempt < 3) delay(600)
                }
                return null
            }
            suspend fun reconnectAndQuery(waitForValveClose: Boolean = false): DeviceQueryState? {
                ble.disconnect()
                delay(600)
                var latest: DeviceQueryState? = null
                for (attempt in 1..3) {
                    val connected = try {
                        ble.connect(connectAddress) is BleConnectResult.Ready
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    if (!connected) {
                        delay(400)
                        continue
                    }
                    val queried = queryWithRetry()
                    if (queried != null) {
                        latest = queried
                        // 刚发完 0x22 关阀时机械阀可能仍在转动（短暂保持 state=1），在同一连接上轮询等待落稳
                        if (waitForValveClose && queried.state == 1) {
                            for (poll in 1..4) {
                                delay(600)
                                val again = ble.query(timeoutMs = 4_000) ?: continue
                                latest = again
                                if (again.state != 1) return again
                            }
                        }
                        return latest
                    }
                    delay(400)
                }
                return latest
            }

            // state != 0 说明设备不是空闲
            if (st.state != 0) {
                val localOrder = ShowerController.activeOrderFor(snCode)
                if (!forceReplace && st.state == 1 && localOrder != null &&
                    localBleOrderBelongsTo(localOrder, snCode, login.owner,
                        context.projectId, context.accountId)
                ) {
                    val server = queryCurrentOrder()
                    // 查询期间本地订单被换掉/清掉时也不能恢复，身份对不上就按占用处理。
                    if (!bleServerContradictsResume(snCode, localOrder.orderNo, server) &&
                        ShowerController.activeOrderFor(snCode) == localOrder
                    ) {
                        // 本地订单号为空、但服务端确认了属于当前账户的订单号时回填，
                        // 后面的关阀/结算才有凭据；顺带把账户上下文补齐落盘。
                        val confirmedOrderNo = server?.ownedOrderNo(snCode)
                        val resumedOrderNo = localOrder.orderNo.ifBlank { confirmedOrderNo.orEmpty() }
                        if (localOrder.orderNo.isBlank() && confirmedOrderNo != null) {
                            ActiveOrderRepository.update { list ->
                                val i = list.indexOfFirst { it.snCode == snCode }
                                if (i >= 0 && list[i] == localOrder) {
                                    list[i] = localOrder.copy(
                                        orderNo = confirmedOrderNo,
                                        projectId = context.projectId,
                                        accountId = context.accountId,
                                        authOwner = login.owner
                                    )
                                }
                            }
                        }
                        AppLogger.i("蓝牙设备已在用水（state=${st.state}），本地订单归属确认，判定为恢复")
                        return OpenOutcome.Resumed(
                            Session(
                                snCode = snCode,
                                mac = connectAddress,
                                protocolType = st.protocolType,
                                randomNumber = st.randomNumber,
                                consumeDate = "",   // 恢复没重新走 rateOrder，拿不到；只有失败上报才用
                                orderNo = resumedOrderNo,
                                projectId = context.projectId,
                                accountId = context.accountId,
                                authOwner = login.owner
                            )
                        )
                    }
                    AppLogger.w("蓝牙设备已在用水，但本地订单无法确认是当前订单，按占用处理")
                }

                // state=3/6 且非强制换单：保持原有两步补结算逻辑（也可在补结算后重连）
                if (!forceReplace && (st.state == STATE_PENDING_SETTLE || st.state == STATE_PENDING_SETTLE_ALT)) {
                    onProgress("正在结清设备遗留账单…")
                    AppLogger.i("蓝牙设备有遗留未结算数据（state=${st.state}），先补结算")
                    val settleResult = settlePending(ble, st, loginCode, telephone, context)
                    if (settleResult !is SettleOutcome.Uploaded) {
                        return OpenOutcome.Failed("设备有未结算记录，自动补结算失败，请稍后重试")
                    }
                    if (!settleResult.recordCleared) {
                        return OpenOutcome.Failed("账单已结清，设备清理未确认，请靠近后重试")
                    }
                    ble.disconnect()
                    return OpenOutcome.Recovered("上笔账单已结清，请重新开启")
                }

                if (forceReplace) {
                    // 「结束并开始」完整硬件状态机：
                    // 1. 若阀门仍在出水（如 state=1），先发 0x22 关阀，再断开重连读取新状态；
                    // 2. 关阀后若有消费记录，水表硬件必然进入 state=3/6（待采集结算态，而非直接回 0）！
                    //    此时必须走 0x85 采集 → 上传 → 0x86 写回清掉设备记录，再断开重连拿到全新 randomNumber；
                    // 3. 只有确认新连接上 state == 0 后，才向服务端申请我们自己的 rateOrder。
                    if (!InstalledPlugins.isInstalled(InstalledPlugins.BLE_IGNORE_OCCUPIED)) {
                        return OpenOutcome.Failed("请先在插件管理里安装「抢占开阀（开发中）」，再结束他人用水")
                    }
                    if (st.state != STATE_PENDING_SETTLE && st.state != STATE_PENDING_SETTLE_ALT) {
                        onProgress("正在关闭当前用水阀门…")
                        AppLogger.w("蓝牙强制换单：设备 state=${st.state}，先发 0x22 结束当前用水")
                        if (!ble.closeValve()) {
                            AppLogger.w("蓝牙强制换单：关阀未确认")
                            return OpenOutcome.Failed("未能关阀，请靠近设备后重试")
                        }
                        onProgress("正在确认设备关阀状态…")
                        st = reconnectAndQuery(waitForValveClose = true)
                            ?: return OpenOutcome.Unconfirmed("已结束当前用水，但重连设备无响应，请稍后重试")
                        AppLogger.i("蓝牙强制换单：关阀重连后设备 state=${st.state}")
                    }

                    var uploadedPendingRecord = false
                    if (st.state == STATE_PENDING_SETTLE || st.state == STATE_PENDING_SETTLE_ALT) {
                        onProgress("正在清理设备上一笔记录…")
                        AppLogger.i("蓝牙强制换单：关阀后设备处于待结算态（state=${st.state}），执行采集清理")
                        val settleResult = settlePending(ble, st, loginCode, telephone, context)
                        if (settleResult !is SettleOutcome.Uploaded) {
                            ble.disconnect()
                            val detail = (settleResult as? SettleOutcome.PartialSettlement)?.message
                                ?.let { com.hualala.linyu.utils.UserFeedback.message(it, "") }
                                .orEmpty()
                            val suffix = if (detail.isNotBlank()) "（$detail）" else ""
                            return OpenOutcome.Failed("已关闭阀门，但清理设备上一笔记录失败$suffix，请稍后重试")
                        }
                        uploadedPendingRecord = true
                        if (!settleResult.recordCleared) {
                            ble.disconnect()
                            return OpenOutcome.Failed("已关阀并上传，设备清理未确认，请靠近重试")
                        }
                        // 补结算写回 0x86 后，必须断开重连才能在下次连接里拿到新的可用会话参数（避免 226）
                        onProgress("正在重新连接设备…")
                        st = reconnectAndQuery(waitForValveClose = false)
                            ?: return OpenOutcome.Failed("已结束上笔用水，重连失败，请重新开始")
                        AppLogger.i("蓝牙强制换单：清理记录重连后设备 state=${st.state}")
                    }

                    if (st.state != 0) {
                        ble.disconnect()
                        // ⚠️ 文案严禁包含英文字母（如 state=），否则会被 UserFeedback.message 过滤成通用「开启失败，请重试」！
                        return OpenOutcome.Failed(
                            if (st.state == 1) "阀门仍未关闭，请稍后重试"
                            else "关阀后设备未空闲（状态码 ${st.state}），请重试"
                        )
                    }
                    pending?.let { p ->
                        // 设备已确认空闲且遗留记录不是靠 upload 结清的，才报 fail；
                        // 没确认上报成功就保留 pending 并中止本次开启——
                        // 继续走下去新 pending 会覆盖旧的，预扣就再没人重试释放。
                        if (!uploadedPendingRecord && p.session.consumeDate.isNotBlank() &&
                            !reportFailOrGiveUp(loginCode, telephone, p)
                        ) {
                            return OpenOutcome.Failed("上次预扣释放未确认，请稍后重试")
                        }
                        PrefsHelper.clearPendingBleOpen(p)
                        pending = null
                    }
                    onProgress("正在获取计费信息并开启…")
                    AppLogger.w("蓝牙强制换单：设备已确认空闲（state=0），开始正常开阀")
                } else {
                    // 严禁在 state != 0 时直接向服务端申请 rateOrder：实测设备运行态拒收 0x21（8s 超时），
                    // 服务端却已建单扣预扣，会直接制造挂单。必须走二次确认的「结束并开始」(forceReplace)。
                    val msg = if (InstalledPlugins.isInstalled(InstalledPlugins.BLE_IGNORE_OCCUPIED)) {
                        "设备当前正在使用中，是否结束当前用水并重新开启？"
                    } else {
                        "设备使用中。若无人使用，可安装「抢占开阀」插件强制开启"
                    }
                    return OpenOutcome.Occupied(msg)
                }
            }

            if (forceReplace && st.state == 0) {
                pending?.let { p ->
                    if (p.session.consumeDate.isNotBlank() &&
                        !reportFailOrGiveUp(loginCode, telephone, p)
                    ) {
                        return OpenOutcome.Failed("上次预扣释放未确认，请稍后重试")
                    }
                    PrefsHelper.clearPendingBleOpen(p)
                    pending = null
                }
            }

            fun failMessage(reason: String): String {
                val cleanReason = com.hualala.linyu.utils.UserFeedback.message(reason, "获取计费信息失败，请重试")
                return if (forceReplace) "已结束当前用水，但本次开启失败：$cleanReason" else cleanReason
            }

            // ③ 向服务端要费率包
            if (!canStartNewOrder()) return OpenOutcome.Failed(failMessage("设备选择已变化，请刷新后重试"))
            val signature = BleSignBuilder.signRateOrder(
                loginCode = loginCode,
                telephone = telephone,
                deviceId = device.deviceId.toString(),
                xfModel = XF_MODEL,
                randomNumber = st.randomNumber
            ) ?: return OpenOutcome.Failed(failMessage("设备验证失败，请重新登录"))

            val resp = NetworkModule.apiService.bluetoothRateOrderSafe(
                deviceId = device.deviceId.toString(),
                macAddress = mac,
                macType = BleSignBuilder.macType(st.devType, st.a1),
                bigTypeId = (device.bigTypeId ?: 0).toString(),
                smallTypeId = (device.smallTypeId ?: 0).toString(),
                protocolType = st.protocolType,
                randomNumber = st.randomNumber.lowercase(),
                xfModel = XF_MODEL,
                signature = signature,
                auth = context.fields()
            )
            if (!resp.success || resp.data == null) {
                val msg = resp.displayMessage ?: "获取计费信息失败，请重试"
                AppLogger.w("蓝牙开阀失败：$msg")
                return OpenOutcome.Failed(failMessage(msg))
            }

            val downDataHex = resp.data.downData.orEmpty()
            val consumeDate = resp.data.consumeDate.orEmpty()

            // ⚠️ rateOrder 一成功服务端就已建单预扣。先把 session 持久化成
            // pending，再做任何可能放弃的校验——否则费率包无效/保存失败/
            // 鉴权变化这类放弃路径会让预扣挂着，且本地没有任何重试凭据。
            val session = Session(
                snCode = snCode,
                mac = connectAddress,
                protocolType = st.protocolType,
                randomNumber = st.randomNumber,
                consumeDate = consumeDate,
                // 服务端不同学校口径下 orderNo 可能放在 liquidOrderNo 里（实测有学校
                // 两个都空）。存下来是为了对账/故障恢复时有凭据，空就空着，不强求。
                orderNo = resp.data.orderNo.orEmpty().ifEmpty { resp.data.liquidOrderNo.orEmpty() },
                projectId = context.projectId,
                accountId = context.accountId,
                authOwner = login.owner
            )
            val pendingWrite = PendingBleOpen(session, System.currentTimeMillis())
            if (!withContext(Dispatchers.IO) { PrefsHelper.savePendingBleOpen(pendingWrite) }) {
                // 设备还没写任何东西，确认未写 ⇒ 可以报 fail 释放预扣；
                // 连 pending 都存不下时只能靠内存里这份 session 立刻上报。
                AppLogger.w("蓝牙 pending 保存失败，立即上报失败释放预扣")
                reportFail(loginCode, telephone, session)
                return OpenOutcome.Failed("无法保存订单状态，请重试")
            }
            val downBytes = BleFrame.fromHex(downDataHex)
            // 费率包不合法就绝不能往设备里写——写进去的东西不对，后果不是"失败"而是"扣错钱"。
            // 此时确认未写设备，报 fail 释放预扣；上报没确认就保留 pending 下次重试。
            if (downBytes == null || downBytes.isEmpty()) {
                AppLogger.e("费率包无效：${downDataHex.take(64)}", null)
                if (reportFail(loginCode, telephone, session)) {
                    PrefsHelper.clearPendingBleOpen(pendingWrite)
                }
                return OpenOutcome.Failed(failMessage("获取计费信息失败，请重试"))
            }

            // ④ 写入费率包——这一步真正开阀。鉴权变化时 pending 已落盘，
            // 设备未写，下次开启会在 state=0 分支补报 fail，不会丢。
            ProjectAuthRepository.requireCurrent(login)
            val written = ble.writeRate(downBytes)
            ProjectAuthRepository.requireCurrent(login)

            return if (written) {
                AppLogger.i("蓝牙开阀成功 orderNo=${session.orderNo}")
                // ⚠️ 必须在返回成功**之前**落盘活跃订单——上层拿到 Opened 就会启动
                // ShowerWatchService，服务要读活跃订单构建「使用中」通知。
                // 蓝牙路径以前漏了这一步（4G 路径在 openValve 里有），
                // 服务拿到空列表直接 `first()` 崩溃，进程死掉、连接丢失、阀关不了。
                ShowerController.ensureActiveOrder(snCode, session.orderNo, device,
                    newOrderStartedAtMs = pendingWrite.startedAt, context = context, owner = login.owner)
                PrefsHelper.clearPendingBleOpen(pendingWrite)
                OpenOutcome.Opened(session)
            } else {
                // 命令发出去了但设备没回确认——**不能当失败**，费率包可能已经写进去了
                AppLogger.w("费率包已发送但设备未确认，结果未知")
                OpenOutcome.Unconfirmed("开启结果未确认，请检查是否出水")
            }
        } finally {
            // 连接留给结算流程复用（关阀还要用），这里不断开。
            // 会话结束、或判定失败时由调用方 disconnect()。
        }
    }

    // ════════════════════════════════════════════
    //  关阀 + 结算
    // ════════════════════════════════════════════

    /**
     * 补结算：设备已关阀（state=3/6）但有遗留未结算记录，采集并上传，清掉设备记录。
     *
     * 对应官方 App 的 confirmValveClosed(collect=true)：0x85 采集 → 上传 →
     * 0x86 写回。写回成功后设备回到空闲（state=0），否则下次仍会卡在「有遗留数据」。
     *
     * @return 上传结果和设备清理结果分别记录；已记账的订单不能再上报失败。
     */
    private suspend fun settlePending(
        ble: BleController,
        st: DeviceQueryState,
        loginCode: String,
        telephone: String,
        context: com.hualala.linyu.api.ProjectAuthContext
    ): SettleOutcome {
        ProjectAuthRepository.requireCurrent(context)
        val collectPayload = ble.collect()
        if (collectPayload == null || collectPayload.isEmpty()) {
            AppLogger.w("结算：采集消费数据失败")
            return SettleOutcome.PartialSettlement("未能读取消费数据")
        }
        // ⚠️ 设备回的不是账单就不能上传。
        // 官方 SDK 的消费体是 42 字节起步（长格式 63 字节），首字节 `0x80` 是成功标记。
        // 采集拿到错误应答（首字节非 0x80）或半截载荷时，若直接上传，服务端会把它当
        // 一条消费记录处理——轻则报错，重则记错账。宁可在本地拦下、提示重试。
        // 这里只做长度与标记校验，**不裁剪也不改写**载荷本身（原样作为 xfData 上传）。
        if (collectPayload.size < CONSUMPTION_MIN_BYTES ||
            collectPayload[0].toInt() and 0xFF != ACK_OK
        ) {
            AppLogger.w("结算：消费数据无效（${collectPayload.size}B，首字节 0x${String.format("%02X", collectPayload[0])}），放弃上传")
            return SettleOutcome.PartialSettlement("设备返回的消费数据无效，请靠近后重试")
        }
        // ⚠️ xfData 必须**小写**：服务端对大小写敏感，签名用小写、上传字段也得用小写，
        // 否则重算签名对不上（2026-09-29 实测 170）。Funnyass_school 也是 upload 前 lowercase。
        val xfData = BleFrame.toHex(collectPayload).lowercase()
        val signature = BleSignBuilder.signUpload(loginCode, telephone, xfData)
            ?: return SettleOutcome.PartialSettlement("签名失败")
        val resp = NetworkModule.apiService.bluetoothUploadDataSafe(
            protocolType = st.protocolType,
            randomNumber = st.randomNumber.lowercase(),
            xfData = xfData,
            signature = signature,
            auth = context.fields()
        )
        val accepted = resp.success || resp.errorCode in UPLOAD_OK_CODES
        val allowNullData = resp.errorCode == 206 || resp.errorCode == 209
        if (!accepted || (resp.data == null && !allowNullData)) {
            // 170「签名错误」= 签名原文与上传字段不一致（已统一小写，若复现带日志反馈）。
            if (resp.errorCode == ERROR_SIGNATURE_REJECTED) {
                AppLogger.e("结算上传被拒（170）：签名与上传字段不一致，请带日志反馈", null)
                return SettleOutcome.PartialSettlement("结算签名校验未通过，请稍后重试")
            }
            AppLogger.w("结算上传失败（errorCode=${resp.errorCode}）：${resp.displayMessage ?: ""}")
            return SettleOutcome.PartialSettlement(resp.displayMessage ?: "上传失败")
        }
        // 解密 clData → 0x86 写回，清掉设备记录（纯 Kotlin AES，见 KlcxkjCrypto）
        val clData = resp.data?.clData.orEmpty()
        val plain = KlcxkjCrypto.decryptByAes(clData)
        val dataHex = plain?.let { if ('-' in it) it.substringAfter("-") else it }?.takeIf { it.isNotBlank() }
        val backBytes = dataHex?.let { BleFrame.fromHex(it) }
        val recordCleared = BleSettlementCleanup.confirm(
            writeBack = {
                if (backBytes == null || backBytes.isEmpty()) {
                    AppLogger.w("结算写回数据无效（服务端已记账）")
                } else if (!ble.writeBack(backBytes)) {
                    AppLogger.w("结算写回应答未确认（服务端已记账）")
                }
            },
            readState = { ble.query(timeoutMs = 4_000)?.state }
        )
        AppLogger.i(if (recordCleared) "结算后设备已空闲，记录已清" else "账单已结清，设备清理未确认")
        AppLogger.i("结算上传成功，upMoney=${resp.data?.upMoney}")
        return SettleOutcome.Uploaded(resp.data?.upMoney, recordCleared)
    }

    /**
     * 关阀并完成结算。
     *
     * ⚠️ 这里**绝不报 [reportFail]**，两个时机都错：
     * - 关阀未确认：阀可能其实已关、设备已生成消费记录，此时报 fail
     *   一旦服务端把订单作废，后续 upload 就可能被拒，账单直接丢失；
     * - 上传未成功：消费记录明确存在，只能保留 session 重试 upload。
     *
     * 服务端 fail 与 upload 是否互斥未经证实，保守取舍是宁可预扣多挂
     * 一段时间等重试/服务端超时，也不在未确认时报 fail 赌账单。
     * reportFail 只用在「确认费率包没写进设备」的开阀放弃路径。
     */
    suspend fun closeAndSettle(
        ble: BleController,
        session: Session,
        loginCode: String,
        telephone: String
    ): SettleOutcome {
        // 先持久化 session 再动阀：进程被杀/关阀未确认后，
        // 小组件与监控服务还能凭落盘会话重试关阀与补结算。
        persistSessionForRetry(session)
        // ① 关阀。未确认时保留 session/活跃订单供重试，不报 fail。
        if (!ble.closeValve()) {
            AppLogger.w("蓝牙关阀未确认，保留会话重试，不上报失败")
            return SettleOutcome.CloseFailed("关闭设备未确认，请重试")
        }

        // ② ⚠️ 关阀后**断开重连**，再走结算。
        // 实测（2026-09-30，同一笔订单 97547 对比）：在同一连接里"关阀后立刻采集"的
        // 数据会被服务端判 226「加密校验失败」（账单停在 0.0）；而"重新连接后采集"的
        // 数据能被接受（补结算路径稳定成功，见 openValve 的 state=3 分支）。
        ble.disconnect()
        delay(600)
        suspend fun tryReconnect(): Boolean = try {
            ble.connect(session.mac) is BleConnectResult.Ready
        } catch (t: Throwable) {
            AppLogger.e("关阀后重连异常", t)
            false
        }
        var reconnected = tryReconnect()
        if (!reconnected) {
            delay(500)
            reconnected = tryReconnect()
        }
        if (!reconnected) {
            AppLogger.w("关阀后重连失败，结算推迟到下次连接")
            return SettleOutcome.PartialSettlement("已关闭，结算待完成；再次连接后重试")
        }

        // ③ 查设备状态（过渡态允许重试 + 等机械阀从 state=1 落稳到待结算态） → 采集 + 上传 + 写回
        var st: DeviceQueryState? = null
        for (qAttempt in 1..3) {
            st = ble.query(timeoutMs = 4_000)
            if (st != null) break
            if (qAttempt < 3) delay(600)
        }
        if (st != null && st.state == 1) {
            for (poll in 1..4) {
                delay(600)
                val again = ble.query(timeoutMs = 4_000) ?: continue
                st = again
                if (again.state != 1) break
            }
        }
        if (st == null) {
            AppLogger.w("关阀重连后读取状态失败")
            return SettleOutcome.PartialSettlement("已关闭，结算待完成；再次连接后重试")
        }
        AppLogger.i("关阀重连后设备状态：state=${st.state} random=${st.randomNumber}")
        if (st.state == 0) {
            AppLogger.i("关阀重连后设备已空闲，无需采集写回")
            return SettleOutcome.Uploaded(null, recordCleared = true)
        }
        val context = try { sessionContext(session, loginCode) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return SettleOutcome.PartialSettlement("已关闭，账户待核对，请重新登录后结算") }
        // 上传没确认就原样返回 PartialSettlement，session 已落盘，
        // 下次连接（开阀 state=3/6 分支或监控补结算）重试 upload，不报 fail。
        return settlePending(ble, st, loginCode, telephone, context)
    }

    /**
     * 把会话落盘供重试，但不覆盖另一台设备/另一笔订单的会话
     * （`bleSessionJson` 是单槽，覆盖了别人的重试凭据就丢了）。
     */
    private fun persistSessionForRetry(session: Session) {
        if (session.consumeDate.isBlank() && session.orderNo.isBlank()) return
        val existingJson = PrefsHelper.bleSessionJson
        val existing = runCatching {
            com.google.gson.Gson().fromJson(existingJson, Session::class.java)
        }.getOrNull()
        val sameOrder = existing != null && existing.snCode == session.snCode &&
            (existing.orderNo.isBlank() || session.orderNo.isBlank() ||
                existing.orderNo == session.orderNo)
        if (existing == null || sameOrder) {
            PrefsHelper.bleSessionJson = com.google.gson.Gson().toJson(session)
        }
    }

    /**
     * 上报失败订单（`order/upload/bluetooth/fail`）。
     *
     * **只允许在确认费率包没写进设备时调用**（设备空闲、费率包无效、
     * pending 保存失败等开阀放弃路径）。关阀/结算未确认时调用会赌掉账单，
     * 见 [closeAndSettle]。
     *
     * @return true = 服务端已确认（或没有 consumeDate、无从上报）；
     *         false = 没确认，调用方必须保留 pending 下次重试，不能清掉。
     *         本方法不抛出（协程取消除外）。
     */
    /**
     * 带逃生口的失败上报：服务端持久拒绝时不能把这台设备永久锁死。
     * 每次未确认都把尝试次数持久化进 pending；满次数或超 TTL 后
     * 降级记日志并返回 true 放行（调用方随即清 pending 继续开阀）。
     */
    private suspend fun reportFailOrGiveUp(
        loginCode: String,
        telephone: String,
        pending: PendingBleOpen
    ): Boolean {
        if (pending.shouldGiveUpFailReport(System.currentTimeMillis())) {
            AppLogger.w(
                "失败上报已放弃（尝试 ${pending.failReportAttempts} 次，" +
                    "pending 自 ${pending.startedAt}）：降级放行，避免设备被永久锁死"
            )
            return true
        }
        if (reportFail(loginCode, telephone, pending.session)) return true
        val bumped = pending.copy(failReportAttempts = pending.failReportAttempts + 1)
        if (!PrefsHelper.savePendingBleOpen(bumped)) {
            AppLogger.w("失败上报尝试次数保存失败，下次仍按旧次数重试")
        }
        return false
    }

    private suspend fun reportFail(loginCode: String, telephone: String, session: Session): Boolean {
        if (session.consumeDate.isBlank()) {
            AppLogger.w("跳过失败上报：没有 consumeDate（开阀时就没拿到）")
            return true
        }
        return try {
            val context = sessionContext(session, loginCode)
            val signature = BleSignBuilder.signFail(loginCode, telephone, session.consumeDate)
            if (signature == null) {
                AppLogger.w("失败上报签名失败")
                return false
            }
            val resp = NetworkModule.apiService.bluetoothFailOrderSafe(
                consumeDate = session.consumeDate,
                signature = signature,
                auth = context.fields()
            )
            AppLogger.i("失败上报${if (resp.success) "成功" else "被拒：${resp.displayMessage}"}")
            resp.success
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("失败上报异常", t)
            false
        }
    }

    /** 恢复/结算只使用原设备及原账户，不把换号后的身份用于旧订单。 */
    private suspend fun sessionContext(session: Session, loginCode: String): com.hualala.linyu.api.ProjectAuthContext {
        val context = ProjectAuthRepository.forDevice(session.snCode)
        if (context.loginCode != loginCode ||
            (session.authOwner != null && session.authOwner != NetworkModule.session().owner) ||
            (session.projectId != null && session.projectId != context.projectId) ||
            (session.accountId != null && session.accountId != context.accountId)) {
            throw com.hualala.linyu.api.ProjectAuthException("订单账户已变化，请切回原账户")
        }
        return context
    }

    /** 计费模式。蓝牙表这条链路沿用 0，与 4G 表一致 */
    private const val XF_MODEL = "0"
}
