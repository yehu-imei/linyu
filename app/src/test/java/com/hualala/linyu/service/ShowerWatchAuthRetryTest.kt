package com.hualala.linyu.service

import org.junit.Assert.assertEquals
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
    fun `transient failures retry with backoff up to the cap then give up`() {
        assertEquals(
            WatchAuthRetryDecision.RETRY,
            watchAuthRetryDecision(true, true, consecutiveFailures = 1, permanent = false)
        )
        assertEquals(
            WatchAuthRetryDecision.RETRY,
            watchAuthRetryDecision(
                true, true,
                consecutiveFailures = WATCH_AUTH_MAX_RETRIES - 1, permanent = false
            )
        )
        assertEquals(
            WatchAuthRetryDecision.GIVE_UP,
            watchAuthRetryDecision(
                true, true,
                consecutiveFailures = WATCH_AUTH_MAX_RETRIES, permanent = false
            )
        )
        assertEquals(15_000L, watchAuthBackoffMs(1))
        assertEquals(30_000L, watchAuthBackoffMs(2))
        assertEquals(60_000L, watchAuthBackoffMs(3))
        assertEquals(60_000L, watchAuthBackoffMs(20))
    }

    @Test
    fun `permanent auth failures stop immediately`() {
        assertEquals(
            WatchAuthRetryDecision.STOP,
            watchAuthRetryDecision(true, true, consecutiveFailures = 1, permanent = true)
        )
        assertTrue(isPermanentWatchAuthFailure("此订单属于其他账户，请切回原账户"))
        assertTrue(isPermanentWatchAuthFailure("未找到该设备的项目账户，请先在官方 App 确认"))
        assertFalse(isPermanentWatchAuthFailure("登录状态已变化，请重试"))
        assertFalse(isPermanentWatchAuthFailure(null))
    }

    @Test
    fun `watch stops when order already cleaned up elsewhere`() {
        assertTrue(watchFinishAuthFailureShouldStop(isLoggedIn = true, isRunning = false))
        assertTrue(watchFinishAuthFailureShouldStop(isLoggedIn = false, isRunning = false))
    }
}
