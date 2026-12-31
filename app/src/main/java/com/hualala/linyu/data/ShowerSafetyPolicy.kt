package com.hualala.linyu.data

import com.hualala.linyu.model.ActiveOrder

enum class CloseDisposition(val mayAnnounceFinished: Boolean) {
    COMPLETE(true),
    RESTORE_FAILED(false),
    RESTORE_UNCONFIRMED(false)
}

fun closeDisposition(outcome: CloseOutcome): CloseDisposition = when (outcome) {
    is CloseOutcome.Closed -> CloseDisposition.COMPLETE
    is CloseOutcome.Failed -> CloseDisposition.RESTORE_FAILED
    is CloseOutcome.Unconfirmed -> CloseDisposition.RESTORE_UNCONFIRMED
}

fun monitorSerials(orders: List<ActiveOrder>): List<String> =
    orders.map(ActiveOrder::snCode).filter(String::isNotBlank).distinct()

fun canLogoutVoluntarily(orders: List<ActiveOrder>): Boolean = orders.isEmpty()

fun shouldPreserveForRecovery(key: String): Boolean =
    key == "activeOrders" ||
        key.startsWith("lastDevice") ||
        key.startsWith("startedAt_") ||
        key.startsWith("autoDiscon_") ||
        // downRate 已发出但未确认的开阀记录：会话过期重登后仍要靠它对账，
        // 丢了就会回到空闲、诱导重复下单。主动登出（不保留恢复）时照常清掉。
        key.startsWith("widgetOpenRecovery.")
