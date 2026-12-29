package com.hualala.linyu.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowerWatchAuthRetryTest {

    @Test
    fun `transient auth failure keeps watching while logged in and order still running`() {
        // 自动关停后结算鉴权瞬时失败（网络抖动 / 项目账户未同步）：
        // 监控不能永久退出，否则订单卡「使用中」、结算通知不发。
        assertFalse(watchFinishAuthFailureShouldStop(isLoggedIn = true, isRunning = true))
    }

    @Test
    fun `watch stops when logged out`() {
        assertTrue(watchFinishAuthFailureShouldStop(isLoggedIn = false, isRunning = true))
    }

    @Test
    fun `watch stops when order already cleaned up elsewhere`() {
        assertTrue(watchFinishAuthFailureShouldStop(isLoggedIn = true, isRunning = false))
        assertTrue(watchFinishAuthFailureShouldStop(isLoggedIn = false, isRunning = false))
    }
}
