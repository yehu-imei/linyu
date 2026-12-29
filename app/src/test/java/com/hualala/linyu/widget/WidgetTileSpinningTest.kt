package com.hualala.linyu.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetTileSpinningTest {

    @Test
    fun inProgressReasonsSpin() {
        assertTrue(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.STARTING))
        assertTrue(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.STOPPING))
        assertTrue(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.REFRESHING))
        assertTrue(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.SWITCHING))
    }

    @Test
    fun unknownDoesNotSpinSoTileStaysTappableForRefresh() {
        // Regression: UNKNOWN used to spin forever with every click
        // removed, so the 1x1 tile could never trigger the reconcile
        // refresh that actionIntent maps it to.
        assertFalse(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.UNKNOWN))
        assertEquals("点此刷新", WidgetRenderer.DisabledReason.UNKNOWN.shortText)
        // UNKNOWN must not become a notice: actionIntent checks
        // isNotice first and would turn the tap into a fresh start,
        // risking a duplicate order instead of a read-only refresh.
        assertFalse(WidgetRenderer.DisabledReason.UNKNOWN.isNotice)
    }

    @Test
    fun noticesAndNoDisabledDoNotSpin() {
        assertFalse(WidgetRenderer.tileSpinning(null))
        assertFalse(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.FAILED))
        assertFalse(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.NETWORK))
        assertFalse(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.DEVICE_NOT_FOUND))
        assertFalse(WidgetRenderer.tileSpinning(WidgetRenderer.DisabledReason.IN_USE_BY_OTHERS))
    }
}
