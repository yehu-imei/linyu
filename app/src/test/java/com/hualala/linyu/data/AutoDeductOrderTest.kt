package com.hualala.linyu.data

import com.hualala.linyu.model.UnpaidBill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDeductOrderTest {
    private val previous = AutoDeductOrder("user:project:account", "previous")
    private val bill = UnpaidBill(orderNo = "previous", consumeDate = "2026-11-28 23:50:00", consumeMoney = "1.90")

    @Test
    fun `selects only the exact last order even when older bills are unpaid`() {
        assertEquals(bill.consumeDate, previous.matchingConsumeDate(listOf(
            bill.copy(orderNo = "older", consumeDate = "2026-11-27 23:50:00"), bill
        )))
        assertNull(previous.matchingConsumeDate(listOf(bill.copy(orderNo = "older"))))
        assertNull(previous.copy(orderNo = "").matchingConsumeDate(listOf(bill.copy(orderNo = ""))))
    }

    @Test
    fun `automatic payment requires an unambiguous bill key and a positive known amount`() {
        assertNull(previous.matchingConsumeDate(listOf(bill, bill.copy(orderNo = "other"))))
        assertNull(previous.matchingConsumeDate(listOf(bill, bill.copy(consumeDate = "different"))))
        assertNull(previous.matchingConsumeDate(listOf(bill.copy(consumeDate = ""))))
        assertNull(previous.matchingConsumeDate(listOf(bill.copy(consumeMoney = "NaN"))))
        assertNull(previous.matchingConsumeDate(listOf(bill.copy(consumeMoney = "0.00"))))
    }

    @Test
    fun `pre-open policy settles pre-existing and orderNo-less unpaid bills chronologically`() {
        val yesterdayBle = UnpaidBill(orderId = "9001", orderNo = null, consumeDate = "2026-11-30 22:15:08", consumeMoney = "1.36")
        val olderCloud = UnpaidBill(orderId = "9000", orderNo = "1320001", consumeDate = "2026-11-29 21:00:00", consumeMoney = "0.80")

        val plan = AutoDeductBillPolicy.plan(listOf(yesterdayBle, olderCloud), emptySet())
        assertEquals(AutoDeductBillPolicy.Plan.Ready(listOf("2026-11-29 21:00:00", "2026-11-30 22:15:08")), plan)
        assertEquals(AutoDeductBillPolicy.Plan.NothingToDeduct, AutoDeductBillPolicy.plan(emptyList(), emptySet()))
    }

    @Test
    fun `pre-open policy blocks unconfirmed attempted dates and malformed bills`() {
        val yesterday = UnpaidBill(orderNo = null, consumeDate = "2026-11-30 22:15:08", consumeMoney = "1.36")
        assertTrue(AutoDeductBillPolicy.plan(listOf(yesterday), setOf("2026-11-30 22:15:08")) is AutoDeductBillPolicy.Plan.Blocked)
        assertTrue(AutoDeductBillPolicy.plan(listOf(yesterday.copy(consumeDate = "")), emptySet()) is AutoDeductBillPolicy.Plan.Blocked)
        assertTrue(AutoDeductBillPolicy.plan(listOf(yesterday.copy(consumeMoney = "0.00")), emptySet()) is AutoDeductBillPolicy.Plan.Blocked)
        assertTrue(AutoDeductBillPolicy.plan(listOf(yesterday, yesterday.copy(consumeMoney = "2.00")), emptySet()) is AutoDeductBillPolicy.Plan.Blocked)
    }
}
