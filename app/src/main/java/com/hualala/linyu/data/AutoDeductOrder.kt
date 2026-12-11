package com.hualala.linyu.data

import com.hualala.linyu.model.UnpaidBill

/** 上一次已确认结束的本地订单，用已持久化的订单号精确匹配服务端待扣账单。 */
internal data class AutoDeductOrder(
    val owner: String,
    val orderNo: String,
    val attempted: Boolean = false
) {
    fun matchingConsumeDate(bills: List<UnpaidBill>): String? {
        if (orderNo.isBlank()) return null
        val bill = bills.filter { it.orderNo == orderNo }.singleOrNull() ?: return null
        val amount = bill.consumeMoney?.toDoubleOrNull() ?: return null
        if (!amount.isFinite() || amount <= 0.0) return null
        val date = bill.consumeDate?.takeIf { it.isNotBlank() } ?: return null
        return date.takeIf { bills.count { it.consumeDate == date } == 1 }
    }
}

/**
 * 开水前自动代扣账单筛选策略（纯函数，可单测）。
 *
 * 服务端 `/order/weixinScorePay/unPay/queryBill` 按当前登录账户返回全部未支付水费账单
 * （含昨日遗留账单、使用码账单、无订单号蓝牙账单），只要存在任一未结清账单服务端就会拒开阀。
 * 因此按唯一非空 `consumeDate` + 正数有效金额校验，并结合本地持久化 `attemptedDates` 防止超时盲重试双扣。
 */
internal object AutoDeductBillPolicy {
    sealed interface Plan {
        data object NothingToDeduct : Plan
        data class Ready(val consumeDates: List<String>) : Plan
        data class Blocked(val reason: String) : Plan
    }

    fun plan(
        bills: List<UnpaidBill>,
        attemptedDates: Set<String>
    ): Plan {
        if (bills.isEmpty()) return Plan.NothingToDeduct
        val normalizedDates = ArrayList<String>(bills.size)
        for (bill in bills) {
            val date = bill.consumeDate?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Plan.Blocked("存在缺少消费时间的未结清账单，请到账单页处理")
            val amount = bill.consumeMoney?.toDoubleOrNull()
            if (amount == null || !amount.isFinite() || amount <= 0.0) {
                return Plan.Blocked("存在金额待确认的未结清账单，请到账单页核对")
            }
            normalizedDates.add(date)
        }
        if (normalizedDates.distinct().size != normalizedDates.size) {
            return Plan.Blocked("存在相同消费时间的未结清账单，请到账单页处理")
        }
        if (normalizedDates.any { it in attemptedDates }) {
            return Plan.Blocked("上一笔自动代扣结果尚未确认，请到账单页核对处理")
        }
        return Plan.Ready(normalizedDates.sorted())
    }
}
