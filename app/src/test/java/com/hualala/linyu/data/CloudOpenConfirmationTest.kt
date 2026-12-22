package com.hualala.linyu.data

import com.hualala.linyu.api.ProjectAuthException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudOpenConfirmationTest {
    @Test
    fun `slow downRate still gets full confirmation budget after downRate returns`() = runBlocking {
        // 模拟进入 openValve 后前置请求（如 downRate）已经消耗了 5000ms
        var nowMs = 5_000L
        var pollCalls = 0
        var fallbackCalls = 0

        val result = CloudOpenConfirmation.confirm(
            budgetMs = 12_000L,
            overallDeadlineMs = null,
            maxAttempts = 12,
            clock = { nowMs },
            pause = { nowMs += 700L },
            pollDownRateResult = {
                pollCalls++
                if (pollCalls == 2) CloudOpenConfirmed(orderNo = "slow-order-1", autoDisconSec = 180)
                else null
            },
            fallbackQueryUsing = {
                fallbackCalls++
                null
            }
        )

        assertEquals(CloudOpenConfirmed(orderNo = "slow-order-1", autoDisconSec = 180), result)
        assertEquals(2, pollCalls)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun `widget overall deadline stops after attempt 1 and skips fallback`() = runBlocking {
        var nowMs = 5_500L
        var pollCalls = 0
        var fallbackCalls = 0

        val result = CloudOpenConfirmation.confirm(
            budgetMs = 6_000L,
            overallDeadlineMs = 6_000L,
            maxAttempts = 9,
            clock = { nowMs },
            pause = { nowMs += 700L },
            pollDownRateResult = {
                pollCalls++
                null
            },
            fallbackQueryUsing = {
                fallbackCalls++
                CloudOpenConfirmed(orderNo = "should-not-run", autoDisconSec = 0)
            }
        )

        assertNull(result)
        assertEquals(1, pollCalls)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun `fallback queryUsing confirms order when downRateResult never succeeds`() = runBlocking {
        var nowMs = 0L
        var pollCalls = 0
        var fallbackCalls = 0

        val result = CloudOpenConfirmation.confirm(
            budgetMs = 12_000L,
            overallDeadlineMs = null,
            maxAttempts = 3,
            clock = { nowMs },
            pause = { nowMs += 700L },
            pollDownRateResult = {
                pollCalls++
                null
            },
            fallbackQueryUsing = {
                fallbackCalls++
                CloudOpenConfirmed(orderNo = "fallback-order-1", autoDisconSec = 60)
            }
        )

        assertEquals(CloudOpenConfirmed(orderNo = "fallback-order-1", autoDisconSec = 60), result)
        assertEquals(3, pollCalls)
        assertEquals(1, fallbackCalls)
    }

    @Test
    fun `returns null when neither downRateResult nor queryUsing confirms`() = runBlocking {
        var nowMs = 0L
        var pollCalls = 0
        var fallbackCalls = 0

        val result = CloudOpenConfirmation.confirm(
            budgetMs = 2_000L,
            overallDeadlineMs = null,
            maxAttempts = 12,
            clock = { nowMs },
            pause = { nowMs += 1_000L },
            pollDownRateResult = {
                pollCalls++
                null
            },
            fallbackQueryUsing = {
                fallbackCalls++
                null
            }
        )

        assertNull(result)
        assertEquals(2, pollCalls)
        assertEquals(1, fallbackCalls)
    }

    @Test
    fun `cancellation propagates from pollDownRateResult`() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                CloudOpenConfirmation.confirm(
                    budgetMs = 12_000L,
                    pause = {},
                    pollDownRateResult = { throw CancellationException("cancelled poll") }
                )
            }
        }
    }

    @Test
    fun `cancellation propagates from fallbackQueryUsing`() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                CloudOpenConfirmation.confirm(
                    budgetMs = 12_000L,
                    maxAttempts = 1,
                    pause = {},
                    pollDownRateResult = { null },
                    fallbackQueryUsing = { throw CancellationException("cancelled fallback") }
                )
            }
        }
    }

    @Test
    fun `ProjectAuthException aborts polling immediately without retry or fallback`() {
        var pollCalls = 0
        var fallbackCalls = 0
        assertThrows(ProjectAuthException::class.java) {
            runBlocking {
                CloudOpenConfirmation.confirm(
                    budgetMs = 12_000L,
                    maxAttempts = 5,
                    pause = {},
                    pollDownRateResult = {
                        pollCalls++
                        throw ProjectAuthException("登录状态已变化")
                    },
                    fallbackQueryUsing = {
                        fallbackCalls++
                        null
                    }
                )
            }
        }
        assertEquals(1, pollCalls)
        assertEquals(0, fallbackCalls)
    }
}
