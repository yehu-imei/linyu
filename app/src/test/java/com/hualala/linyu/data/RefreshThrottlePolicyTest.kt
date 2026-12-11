package com.hualala.linyu.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshThrottlePolicyTest {

    @Test
    fun `first load is never skipped`() {
        assertFalse(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = false,
                ownerMatches = true,
                lastSuccessAtMs = 0L,
                nowMs = 10_000L,
                ttlMs = RefreshThrottlePolicy.BILLS_TTL_MS
            )
        )
    }

    @Test
    fun `in flight request is joined instead of cancelled on tab switch`() {
        assertTrue(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = true,
                ownerMatches = true,
                lastSuccessAtMs = 0L,
                nowMs = 10_000L,
                ttlMs = RefreshThrottlePolicy.BALANCE_TTL_MS
            )
        )
    }

    @Test
    fun `fresh cache within ttl skips duplicate tab switch fetch and expires at boundary`() {
        val loadedAt = 100_000L
        assertTrue(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = false,
                ownerMatches = true,
                lastSuccessAtMs = loadedAt,
                nowMs = loadedAt + RefreshThrottlePolicy.BILLS_TTL_MS - 1L,
                ttlMs = RefreshThrottlePolicy.BILLS_TTL_MS
            )
        )
        assertFalse(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = false,
                ownerMatches = true,
                lastSuccessAtMs = loadedAt,
                nowMs = loadedAt + RefreshThrottlePolicy.BILLS_TTL_MS,
                ttlMs = RefreshThrottlePolicy.BILLS_TTL_MS
            )
        )
    }

    @Test
    fun `force refresh and owner mismatch always bypass throttle`() {
        val loadedAt = 100_000L
        assertFalse(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = true,
                inFlight = true,
                ownerMatches = true,
                lastSuccessAtMs = loadedAt,
                nowMs = loadedAt + 100L,
                ttlMs = RefreshThrottlePolicy.BILLS_TTL_MS
            )
        )
        assertFalse(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = true,
                ownerMatches = false,
                lastSuccessAtMs = loadedAt,
                nowMs = loadedAt + 100L,
                ttlMs = RefreshThrottlePolicy.BILLS_TTL_MS
            )
        )
    }

    @Test
    fun `clock rollback does not trap stale cache`() {
        assertFalse(
            RefreshThrottlePolicy.shouldSkipFetch(
                force = false,
                inFlight = false,
                ownerMatches = true,
                lastSuccessAtMs = 500_000L,
                nowMs = 400_000L,
                ttlMs = RefreshThrottlePolicy.BALANCE_TTL_MS
            )
        )
    }

    @Test
    fun `session once fetch retries automatically when previous load had error`() {
        assertTrue(
            RefreshThrottlePolicy.shouldSkipSessionOnce(
                force = false,
                inFlight = false,
                ownerMatches = true,
                loadedInSession = true,
                hasError = false
            )
        )
        assertFalse(
            RefreshThrottlePolicy.shouldSkipSessionOnce(
                force = false,
                inFlight = false,
                ownerMatches = true,
                loadedInSession = true,
                hasError = true
            )
        )
    }

    @Test
    fun `auto scan runs once per session unless initial scan failed`() {
        assertTrue(
            RefreshThrottlePolicy.shouldAutoStartScan(
                canScan = true,
                isScanning = false,
                hasCompletedScanInSession = false
            )
        )
        assertFalse(
            RefreshThrottlePolicy.shouldAutoStartScan(
                canScan = true,
                isScanning = false,
                hasCompletedScanInSession = true
            )
        )
        assertFalse(
            RefreshThrottlePolicy.shouldAutoStartScan(
                canScan = true,
                isScanning = true,
                hasCompletedScanInSession = false
            )
        )
    }

    @Test
    fun `foreground refresh triggers after leaving app for recharge`() {
        assertFalse(RefreshThrottlePolicy.shouldRefreshOnForeground(0L, 10_000L))
        assertFalse(RefreshThrottlePolicy.shouldRefreshOnForeground(10_000L, 11_000L))
        assertTrue(RefreshThrottlePolicy.shouldRefreshOnForeground(10_000L, 12_500L))
    }
}
