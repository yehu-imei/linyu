package com.hualala.linyu.data

import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.model.ActiveOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveOrderContextPolicyTest {
    private val login = ProjectAuthContext("token", "user-1", "home-account", "home", "phone")
    // 跨项目设备：项目/账户与登录默认不同，但 userId 一致。
    private val deviceContext = login.copy(projectId = "linked", accountId = "linked-account")

    @Test
    fun `resolved device context is persisted instead of being re-derived as null`() {
        // knownContext 推导失败（null）时，以前落盘的 project/account/owner 全是
        // null，换账号后这条订单谁都能看、能操作。
        val stamp = resolveActiveOrderStamp(deviceContext, login.owner, null, login.owner)
        assertEquals(ActiveOrderStamp("linked", "linked-account", login.owner), stamp)
    }

    @Test
    fun `falls back to the locally known context when the caller resolved none`() {
        val stamp = resolveActiveOrderStamp(null, null, deviceContext, login.owner)
        assertEquals(ActiveOrderStamp("linked", "linked-account", login.owner), stamp)
    }

    @Test
    fun `order is still bound to the current account when no project is known`() {
        val stamp = resolveActiveOrderStamp(null, null, null, login.owner)
        assertEquals(ActiveOrderStamp(null, null, login.owner), stamp)
        assertNull(resolveActiveOrderStamp(null, null, null, null).authOwner)
    }

    @Test
    fun `a context and owner from different logins are not persisted as a pair`() {
        val otherLogin = ProjectAuthContext("token-2", "user-2", "a2", "home", "phone-2")
        val stamp = resolveActiveOrderStamp(deviceContext, otherLogin.owner, null, login.owner)
        assertEquals(ActiveOrderStamp(null, null, login.owner), stamp)
    }

    @Test
    fun `merging never transfers another account's order to the current account`() {
        val others = ActiveOrder(
            snCode = "SN-1", orderNo = "order-1", deviceName = "热水器",
            deviceMac = "00:00:00:00:00:AA", deviceEmoji = "🚿", preDeduct = 5.0,
            projectId = "linked", accountId = "linked-account", authOwner = "user-2:home:a2"
        )
        val stamp = ActiveOrderStamp("linked", "linked-account", login.owner)
        assertNull(mergeActiveOrderStamp(others, "order-1", stamp))

        // 自己账号的老订单（上下文曾被写成 null）合并时补齐，不丢订单号。
        val legacy = others.copy(authOwner = null, projectId = null, accountId = null)
        assertEquals(
            legacy.copy(projectId = "linked", accountId = "linked-account", authOwner = login.owner),
            mergeActiveOrderStamp(legacy, "", stamp)
        )
    }
}
