package com.hualala.linyu.widget

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WidgetActionGateTest {

    @Before
    fun setUp() {
        WidgetActionGate.forceReleaseForTest()
    }

    @After
    fun tearDown() {
        WidgetActionGate.forceReleaseForTest()
    }

    @Test
    fun secondAcquireFailsUntilHolderReleases() {
        val first = WidgetActionGate.tryAcquire(nowMs = 1_000L)
        assertNotNull(first)
        assertTrue(WidgetActionGate.isHeld(nowMs = 1_000L))
        assertNull(WidgetActionGate.tryAcquire(nowMs = 2_000L))
        assertNull(WidgetActionGate.tryAcquire(nowMs = 3_000L))

        assertTrue(WidgetActionGate.release(first))
        assertFalse(WidgetActionGate.isHeld(nowMs = 3_000L))
        assertNotNull(WidgetActionGate.tryAcquire(nowMs = 3_000L))
    }

    @Test
    fun onlyTheHolderTokenCanRelease() {
        val first = WidgetActionGate.tryAcquire(nowMs = 0L)
        assertNotNull(first)
        // A stale or unrelated clear must not free the holder's gate.
        assertFalse(WidgetActionGate.release(null))
        assertFalse(WidgetActionGate.release((first ?: 0L) + 999L))
        assertTrue(WidgetActionGate.isHeld(nowMs = 1_000L))
        assertNull(WidgetActionGate.tryAcquire(nowMs = 1_000L))
    }

    @Test
    fun abandonedHoldIsTakenOverAfterTimeout() {
        // Delegated service never started / app never finished: the
        // gate must not leak forever and reject every later action.
        val first = WidgetActionGate.tryAcquire(nowMs = 0L)
        assertNotNull(first)
        assertNull(
            WidgetActionGate.tryAcquire(nowMs = WidgetActionGate.HOLD_TIMEOUT_MS - 1)
        )
        val second = WidgetActionGate.tryAcquire(nowMs = WidgetActionGate.HOLD_TIMEOUT_MS)
        assertNotNull(second)
        // The abandoned holder's late release must not free the new holder.
        assertFalse(WidgetActionGate.release(first))
        assertTrue(WidgetActionGate.isHeld(nowMs = WidgetActionGate.HOLD_TIMEOUT_MS))
        assertTrue(WidgetActionGate.release(second))
    }

    @Test
    fun concurrentAcquireHasExactlyOneWinner() {
        val threads = 16
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val winners = AtomicInteger(0)
        repeat(threads) {
            pool.execute {
                start.await()
                if (WidgetActionGate.tryAcquire() != null) winners.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, winners.get())
    }
}
