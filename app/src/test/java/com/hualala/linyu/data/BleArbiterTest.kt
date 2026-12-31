package com.hualala.linyu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleArbiterTest {

    @Test fun probeGateOnlyBlocksDeviceAppActuallyHolds() {
        // App merely being alive (e.g. backgrounded) must not block the
        // watchdog probe; only a ready connection for that device does.
        BleArbiter.appAlive = true
        BleArbiter.clearAppConnection()
        try {
            assertFalse(BleArbiter.appHoldsReadyConnection("SN-A"))
            BleArbiter.markAppConnectionReady("SN-A")
            assertTrue(BleArbiter.appHoldsReadyConnection("SN-A"))
            assertFalse(BleArbiter.appHoldsReadyConnection("SN-B"))
            // Releasing a different device must not clear this one.
            BleArbiter.clearAppConnection("SN-B")
            assertTrue(BleArbiter.appHoldsReadyConnection("SN-A"))
            BleArbiter.clearAppConnection("SN-A")
            assertFalse(BleArbiter.appHoldsReadyConnection("SN-A"))
            // Unscoped disconnect callback (e.g. BleController STATE_DISCONNECTED) must clear it too.
            BleArbiter.markAppConnectionReady("SN-A")
            assertTrue(BleArbiter.appHoldsReadyConnection("SN-A"))
            BleArbiter.clearAppConnection()
            assertFalse(BleArbiter.appHoldsReadyConnection("SN-A"))
        } finally {
            BleArbiter.appAlive = false
            BleArbiter.clearAppConnection()
        }
    }

    @Test fun staleTokenDoesNotReleaseLaterHolder() {
        val first = BleArbiter.begin("SN-A", "app")
        assertNotNull(first)
        try {
            // Held: a second request for the same device is refused.
            assertNull(BleArbiter.begin("SN-A", "widget"))
            assertEquals("SN-A", BleArbiter.busySnCode())
        } finally {
            BleArbiter.end(first)
        }
        assertNull(BleArbiter.busySnCode())

        // A later holder (e.g. after the first timed out and was taken over)
        // must not be released by the first holder's late end().
        val second = BleArbiter.begin("SN-A", "widget")
        assertNotNull(second)
        try {
            BleArbiter.end(first)
            assertEquals("SN-A", BleArbiter.busySnCode())
            assertNull(BleArbiter.begin("SN-A", "app"))
        } finally {
            BleArbiter.end(second)
        }
        assertNull(BleArbiter.busySnCode())
    }
}
