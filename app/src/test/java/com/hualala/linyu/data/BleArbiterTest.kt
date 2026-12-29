package com.hualala.linyu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BleArbiterTest {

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
