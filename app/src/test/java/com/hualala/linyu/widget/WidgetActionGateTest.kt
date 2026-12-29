package com.hualala.linyu.widget

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        WidgetActionGate.release()
    }

    @After
    fun tearDown() {
        WidgetActionGate.release()
    }

    @Test
    fun secondAcquireFailsUntilReleased() {
        assertTrue(WidgetActionGate.tryAcquire())
        assertTrue(WidgetActionGate.isHeld())
        // A double tap, a second widget, or the QS tile arriving while
        // the first action is still running must not start another one.
        assertFalse(WidgetActionGate.tryAcquire())
        assertFalse(WidgetActionGate.tryAcquire())

        WidgetActionGate.release()
        assertFalse(WidgetActionGate.isHeld())
        assertTrue(WidgetActionGate.tryAcquire())
    }

    @Test
    fun releaseIsIdempotent() {
        WidgetActionGate.release()
        WidgetActionGate.release()
        assertTrue(WidgetActionGate.tryAcquire())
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
                if (WidgetActionGate.tryAcquire()) winners.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, winners.get())
    }
}
