package com.hualala.linyu.data

import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.model.BaseResponse
import com.hualala.linyu.model.OrderStatus

/** 已准备写入费率、但尚未确认的蓝牙订单。独立于活跃订单。 */
internal data class PendingBleOpen(
    val session: BleShowerController.Session,
    val startedAt: Long,
    /** 失败上报（reportFail）已被服务端拒绝/未确认的次数，跨进程持久化。 */
    val failReportAttempts: Int = 0
) {
    /**
     * 是否放弃继续重试失败上报、降级放行开阀。
     *
     * 服务端若持久回 success=false（订单已被服务端清理、口径变化等），
     * 以前 pending 没有 TTL / 次数上限 / 逃生口，这台设备就永远开不了阀。
     * 尝试满 [MAX_FAIL_REPORT_ATTEMPTS] 次、或 pending 已超过
     * [FAIL_REPORT_TTL_MS] 后，降级为只记日志并放行：预扣最坏挂到
     * 服务端自己超时，也不能把用户永久锁在门外。
     */
    fun shouldGiveUpFailReport(nowMs: Long): Boolean =
        failReportAttempts >= MAX_FAIL_REPORT_ATTEMPTS ||
            (startedAt > 0L && nowMs - startedAt >= FAIL_REPORT_TTL_MS)

    companion object {
        const val MAX_FAIL_REPORT_ATTEMPTS = 5
        const val FAIL_REPORT_TTL_MS = 24L * 60 * 60 * 1000
    }

    private fun macMatches(stored: String, current: String): Boolean =
        stored.equals(current, ignoreCase = true) || MacFormat.isSameDeviceMac(stored, current)

    fun matchesDevice(owner: String, context: ProjectAuthContext, sn: String, address: String): Boolean =
        session.authOwner == owner && session.projectId == context.projectId &&
            session.accountId == context.accountId && session.snCode == sn &&
            macMatches(session.mac, address)

    fun identifiesRunningOrder(state: Int, server: BaseResponse<OrderStatus>): Boolean =
        state == 1 && session.orderNo.isNotBlank() && server.ownedOrderNo(session.snCode) == session.orderNo
}
