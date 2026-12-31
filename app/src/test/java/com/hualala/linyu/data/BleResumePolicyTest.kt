package com.hualala.linyu.data

import com.hualala.linyu.model.ActiveOrder
import com.hualala.linyu.model.BaseResponse
import com.hualala.linyu.model.OrderStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleResumePolicyTest {
    private val order = ActiveOrder(
        snCode = "SN-1",
        orderNo = "order-1",
        deviceName = "热水器",
        deviceMac = "00:00:00:00:00:AA",
        deviceEmoji = "🚿",
        preDeduct = 5.0,
        projectId = "project-1",
        accountId = "account-1",
        authOwner = "user-1:home:home-account"
    )

    private fun belongs(candidate: ActiveOrder?) = localBleOrderBelongsTo(
        candidate, "SN-1", "user-1:home:home-account", "project-1", "account-1"
    )

    @Test
    fun `only a local order owned by the current account can resume implicitly`() {
        assertTrue(belongs(order))
        // 上一账号留下的订单、以及无法证明归属的老数据，都不能接管正在出水的设备。
        assertFalse(belongs(order.copy(authOwner = "user-2:home:home-account")))
        assertFalse(belongs(order.copy(authOwner = null)))
        assertFalse(belongs(null))
        assertFalse(belongs(order.copy(snCode = "SN-2")))
    }

    @Test
    fun `recorded project and account must match the resolved device account`() {
        assertFalse(belongs(order.copy(projectId = "project-2")))
        assertFalse(belongs(order.copy(accountId = "account-2")))
        // 老数据没记录项目/账户时不因此挡住自己的恢复，会话会带上本次解析的上下文。
        assertTrue(belongs(order.copy(projectId = null, accountId = null)))
    }

    @Test
    fun `explicit foreign occupancy contradicts a local resume`() {
        val foreign = BaseResponse(
            success = false, errorCode = 307,
            data = OrderStatus(orderNo = "", snCode = "SN-1", isOwner = false)
        )
        assertTrue(bleServerContradictsResume("SN-1", "order-1", foreign))
        assertTrue(bleServerContradictsResume("SN-1", "", foreign))
    }

    @Test
    fun `a different owned order on the server contradicts a local resume`() {
        val replaced = BaseResponse(
            success = true,
            data = OrderStatus(orderNo = "order-2", snCode = "SN-1", isOwner = true)
        )
        assertTrue(bleServerContradictsResume("SN-1", "order-1", replaced))
        // 本地订单号还没下发时，服务端确认的订单号是补全而不是反证。
        assertFalse(bleServerContradictsResume("SN-1", "", replaced))
        assertFalse(bleServerContradictsResume("SN-1", "order-2", replaced))
    }

    @Test
    fun `no server evidence does not block resuming a bluetooth order`() {
        // 部分项目对蓝牙表 queryUsing 永远回 data=null，要求服务端确认会让自己的
        // 订单也恢复不了；查询失败、响应属于别的设备同样不算反证。
        assertFalse(bleServerContradictsResume("SN-1", "order-1", null))
        assertFalse(
            bleServerContradictsResume(
                "SN-1", "order-1", BaseResponse<OrderStatus>(success = true, data = null)
            )
        )
        assertFalse(
            bleServerContradictsResume(
                "SN-1", "order-1", BaseResponse<OrderStatus>(success = false, data = null)
            )
        )
        val otherDevice = BaseResponse(
            success = false, errorCode = 307,
            data = OrderStatus(orderNo = "", snCode = "SN-2", isOwner = false)
        )
        assertFalse(bleServerContradictsResume("SN-1", "order-1", otherDevice))
    }
}
