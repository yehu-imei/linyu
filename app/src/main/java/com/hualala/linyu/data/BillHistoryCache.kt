package com.hualala.linyu.data

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.model.BillDTO
import com.hualala.linyu.model.BillItem
import java.time.YearMonth

/** JSON codec for the account-scoped bill snapshot shown while refresh is running. */
object BillHistoryCache {
    private val gson = Gson()
    private val type = object : TypeToken<List<BillItem>>() {}.type

    fun keyFor(accountKey: String): String = "billCache_$accountKey"

    /** 项目列表有多个账户，按登录所有者、账单来源和月份分别刷新。 */
    fun monthAccountKey(owner: String, source: ProjectAuthContext, month: YearMonth): String =
        "$owner/${source.projectId}/${source.accountId}/$month"

    fun fromProject(bills: List<BillItem?>, source: ProjectAuthContext): List<BillItem> =
        bills.mapNotNull { item ->
            // 接口也可能返回充值/退款等不含 consumeBillDTO 的记录。
            val dto: BillDTO = item?.consumeBillDTO ?: return@mapNotNull null
            // 日期全坏也不丢整行：账单金额/描述仍是真的，丢掉会让
            // 余额估算和账单列表凭空少一笔。原 consumeDate 原样保留
            // （它是服务端定位账单的键，覆盖成 dealDate 会对不上）；
            // fallback 日期只在排序/估算时用，见 effectiveTimeMs。
            val description = dto.description.orEmpty().ifBlank { dto.deviceDescription.orEmpty() }
            val ordinaryAmount = dto.consumeMoney.orEmpty()
            val thirdPartyAmount = dto.thirdTradeMoney.orEmpty()
            val ordinarySign = ordinaryAmount.toBigDecimalOrNull()?.signum() ?: 0
            val amount = if (ordinarySign == 0 &&
                thirdPartyAmount.toBigDecimalOrNull()?.signum() == 1) thirdPartyAmount else ordinaryAmount
            BillItem(
                dto.copy(
                    orderId = dto.orderId.orEmpty().ifBlank { dto.orderNo.orEmpty() },
                    consumeMoney = amount,
                    description = description
                ),
                source.projectId,
                source.accountId
            )
        }

    fun newestFirst(bills: List<BillItem>): List<BillItem> {
        val orderNumbers = mutableSetOf<Pair<String, String?>>()
        val scopedIds = mutableSetOf<List<String?>>()
        return bills.filter { bill ->
            // Gson 可能把缺失的 consumeBillDTO 塞成 null，尽管模型声明非空。
            val dto: BillDTO = bill.consumeBillDTO ?: return@filter false
            val orderNo = dto.orderNo?.takeIf { it.isNotBlank() && it != "0" }
            val orderId = dto.orderId?.takeIf { it.isNotBlank() && it != "0" }
            when {
                orderNo != null -> orderNumbers.add(orderNo to dto.consumeDate)
                orderId != null -> scopedIds.add(
                    listOf(bill.sourceProjectId, bill.sourceAccountId, orderId, dto.consumeDate)
                )
                else -> true
            }
        }.map { bill ->
            effectiveTimeMs(bill.consumeBillDTO) to bill
        }
            .sortedByDescending { it.first }
            .map { it.second }
    }

    /**
     * 排序/估算用的有效时间：consumeDate 可解析就用它，否则退到
     * dealDate / createTime，全坏返回 0（排最后、不计入估算窗口）。
     * 只用于计算，绝不回写覆盖原 consumeDate。
     */
    fun effectiveTimeMs(dto: BillDTO): Long =
        listOf(dto.consumeDate, dto.dealDate, dto.createTime)
            .firstNotNullOfOrNull { raw ->
                raw?.takeIf { it.isNotBlank() }
                    ?.let { BillDateParser.toEpochMillis(it).takeIf { ms -> ms > 0L } }
            } ?: 0L

    fun encode(bills: List<BillItem>): String = gson.toJson(bills, type)

    fun decode(json: String): List<BillItem> = runCatching {
        // 缓存是 Gson 反序列化的，列表元素和 consumeBillDTO 都可能实际为 null，
        // 尽管 Kotlin 类型声明非空；在这里过滤掉，下游就不用处处防空。
        (gson.fromJson<List<BillItem?>>(json, type) ?: emptyList())
            .filterNotNull()
            .filter { it.consumeBillDTO != null }
    }.getOrDefault(emptyList())
}
