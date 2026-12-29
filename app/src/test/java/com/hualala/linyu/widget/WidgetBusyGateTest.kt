package com.hualala.linyu.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetBusyGateTest {

    @Test
    fun finishAndWatchdogOnlyClearOwnToken() {
        val gate = WidgetBusyGate()
        val first = gate.begin(WidgetRenderer.DisabledReason.STARTING)
        val second = gate.begin(WidgetRenderer.DisabledReason.STOPPING)

        // 旧操作的收尾 / 看护超时不能清掉新操作的 busy
        assertFalse(gate.clear(first))
        assertEquals(second, gate.current()?.token)
        assertEquals(WidgetRenderer.DisabledReason.STOPPING, gate.current()?.reason)

        assertTrue(gate.clear(second))
        assertNull(gate.current())
    }

    @Test
    fun delegatedBusyIsFinishedByServiceNotCaller() {
        val gate = WidgetBusyGate()
        val token = gate.begin(WidgetRenderer.DisabledReason.STARTING)

        assertTrue(gate.owns(token, WidgetBusyGate.Owner.CALLER))
        assertTrue(gate.transfer(token, WidgetBusyGate.Owner.SERVICE))

        // 发起方（广播 / 磁贴）收尾是空操作，服务才是所有者
        assertFalse(gate.owns(token, WidgetBusyGate.Owner.CALLER))
        assertTrue(gate.owns(token, WidgetBusyGate.Owner.SERVICE))

        // 转交 App 后服务收尾同样是空操作
        assertTrue(gate.transfer(token, WidgetBusyGate.Owner.APP))
        assertFalse(gate.owns(token, WidgetBusyGate.Owner.SERVICE))
        assertTrue(gate.owns(token, WidgetBusyGate.Owner.APP))
    }

    @Test
    fun failedServiceStartKeepsCallerOwnershipForNotice() {
        val gate = WidgetBusyGate()
        val token = gate.begin(WidgetRenderer.DisabledReason.STARTING)

        // 服务启动被拒：不转移所有权，发起方把 busy 换成失败提示并收尾，
        // 不会留下永久「正在开启…」
        assertTrue(gate.markNotice(token, WidgetRenderer.DisabledReason.OPERATION_FAILED))
        val entry = gate.current()
        assertEquals(WidgetRenderer.DisabledReason.OPERATION_FAILED, entry?.reason)
        assertTrue(entry?.notice == true)
        assertTrue(gate.owns(token, WidgetBusyGate.Owner.CALLER))
        assertTrue(gate.clear(token))
        assertNull(gate.current())
    }

    @Test
    fun tryBeginRejectsWhileAnotherActionIsRunning() {
        val gate = WidgetBusyGate()
        val first = gate.tryBegin(WidgetRenderer.DisabledReason.STARTING)
        assertTrue(first != null)

        // Start/stop/refresh/pick all share the gate: none may replace
        // the running action's token.
        assertNull(gate.tryBegin(WidgetRenderer.DisabledReason.STOPPING))
        assertNull(gate.tryBegin(WidgetRenderer.DisabledReason.REFRESHING))
        assertNull(gate.tryBegin(WidgetRenderer.DisabledReason.SWITCHING))
        assertEquals(first, gate.current()?.token)

        // A short-lived notice may be replaced by a fresh action.
        assertTrue(gate.markNotice(first!!, WidgetRenderer.DisabledReason.FAILED))
        val second = gate.tryBegin(WidgetRenderer.DisabledReason.STARTING)
        assertTrue(second != null && second != first)
        assertEquals(second, gate.current()?.token)
    }

    @Test
    fun delegateTransfersOwnershipBeforeLaunchAndRollsBackOnFailure() {
        val gate = WidgetBusyGate()
        val token = gate.begin(WidgetRenderer.DisabledReason.STARTING)

        // The service may finish before launch returns, so ownership
        // must already be SERVICE while launch runs.
        var ownerDuringLaunch: WidgetBusyGate.Owner? = null
        assertTrue(gate.delegate(token, WidgetBusyGate.Owner.SERVICE) {
            ownerDuringLaunch = gate.current()?.owner
            true
        })
        assertEquals(WidgetBusyGate.Owner.SERVICE, ownerDuringLaunch)
        assertTrue(gate.owns(token, WidgetBusyGate.Owner.SERVICE))

        val gate2 = WidgetBusyGate()
        val token2 = gate2.begin(WidgetRenderer.DisabledReason.STARTING)
        assertFalse(gate2.delegate(token2, WidgetBusyGate.Owner.SERVICE) { false })
        // Rolled back to the caller, who can now mark a notice and finish.
        assertTrue(gate2.owns(token2, WidgetBusyGate.Owner.CALLER))
        assertTrue(gate2.markNotice(token2, WidgetRenderer.DisabledReason.OPERATION_FAILED))

        val gate3 = WidgetBusyGate()
        val token3 = gate3.begin(WidgetRenderer.DisabledReason.STOPPING)
        assertFalse(gate3.delegate(token3, WidgetBusyGate.Owner.SERVICE) {
            throw IllegalStateException("launch blew up")
        })
        assertTrue(gate3.owns(token3, WidgetBusyGate.Owner.CALLER))
    }

    @Test
    fun staleTokenCannotTransferOrMarkNotice() {
        val gate = WidgetBusyGate()
        val first = gate.begin(WidgetRenderer.DisabledReason.STARTING)
        val second = gate.begin(WidgetRenderer.DisabledReason.STARTING)

        assertFalse(gate.transfer(first, WidgetBusyGate.Owner.SERVICE))
        assertFalse(gate.markNotice(first, WidgetRenderer.DisabledReason.FAILED))
        assertEquals(second, gate.current()?.token)
        assertEquals(WidgetBusyGate.Owner.CALLER, gate.current()?.owner)
        assertFalse(gate.current()?.notice == true)
    }
}
