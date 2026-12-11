package com.hualala.linyu.widget

import com.hualala.linyu.model.ActiveOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickWaterTilePolicyTest {

    private val owner = "1001:9001"

    private fun sampleOrder(
        snCode: String = "SN321",
        orderNo: String = "ORD321",
        deviceName: String = "龙川北苑 3号楼南 321房",
        authOwner: String? = owner
    ) = ActiveOrder(
        snCode = snCode,
        orderNo = orderNo,
        deviceName = deviceName,
        deviceMac = "AA:BB:CC:DD:EE:FF",
        deviceEmoji = "🚿",
        preDeduct = 3.0,
        authOwner = authOwner
    )

    @Test
    fun loggedOutOpensApp() {
        val model = QuickWaterTilePolicy.resolve(
            isLoggedIn = false,
            sessionOwner = "",
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "320房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals(QuickWaterTilePolicy.VisualState.INACTIVE, model.visualState)
        assertEquals("一键开水", model.title)
        assertEquals("请先登录", model.subtitle)
        assertEquals(QuickWaterTilePolicy.Action.OpenApp, model.defaultAction)
    }

    @Test
    fun idleDeviceRespectsRoomFilterAndShortName() {
        val allowed = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "龙川北苑 3号楼南 320房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals(QuickWaterTilePolicy.VisualState.INACTIVE, allowed.visualState)
        assertEquals("一键开水", allowed.title)
        assertEquals("320房", allowed.subtitle)
        assertEquals(
            QuickWaterTilePolicy.Action.Start(WidgetStartTarget("SN320", owner)),
            allowed.defaultAction
        )

        val blocked = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "龙川北苑 3号楼南 320房",
            roomAllowed = false,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals("选择设备", blocked.subtitle)
        assertEquals(QuickWaterTilePolicy.Action.OpenApp, blocked.defaultAction)
    }

    @Test
    fun singleRunningOrderStopsEvenOutsideRoomFilterOrWithoutOrderNo() {
        val cloudOrder = sampleOrder()
        val cloudModel = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = listOf(cloudOrder),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "320房",
            roomAllowed = false,
            occupied = false,
            busyReason = null,
            hasRecovery = false,
            startedAtFor = { 170_000L }
        )
        assertEquals(QuickWaterTilePolicy.VisualState.ACTIVE, cloudModel.visualState)
        assertEquals("用水中", cloudModel.title)
        assertEquals("321房", cloudModel.subtitle)
        val stop = cloudModel.defaultAction as QuickWaterTilePolicy.Action.Stop
        assertEquals("SN321", stop.target.snCode)
        assertEquals("ORD321", stop.target.orderNo)

        val bleNoOrderNo = sampleOrder(snCode = "BLE01", orderNo = "", deviceName = "322房")
        val bleModel = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = listOf(bleNoOrderNo),
            lastDeviceSnCode = "BLE01",
            lastDeviceName = "322房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false,
            startedAtFor = { 180_000L }
        )
        assertTrue(bleModel.defaultAction is QuickWaterTilePolicy.Action.Stop)
    }

    @Test
    fun multipleRunningOrdersNeverGuessTarget() {
        val model = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = listOf(sampleOrder("SN1", "O1"), sampleOrder("SN2", "O2")),
            lastDeviceSnCode = "SN1",
            lastDeviceName = "321房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals(QuickWaterTilePolicy.VisualState.ACTIVE, model.visualState)
        assertEquals("多台用水中", model.title)
        assertEquals("点按查看", model.subtitle)
        assertEquals(QuickWaterTilePolicy.Action.OpenApp, model.defaultAction)
    }

    @Test
    fun busyRecoveryAndStaleClickProtectionWork() {
        val spinning = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "320房",
            roomAllowed = true,
            occupied = false,
            busyReason = WidgetRenderer.DisabledReason.STARTING,
            hasRecovery = false
        )
        assertEquals(QuickWaterTilePolicy.VisualState.UNAVAILABLE, spinning.visualState)
        assertEquals(QuickWaterTilePolicy.Action.NoOp, spinning.defaultAction)

        val recovery = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "320房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = true
        )
        assertEquals("点此刷新", recovery.subtitle)
        assertEquals(
            QuickWaterTilePolicy.Action.Reconcile(WidgetStartTarget("SN320", owner)),
            recovery.defaultAction
        )

        val idleLive = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = "SN320",
            lastDeviceName = "320房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(observedActive = true, liveModel = idleLive)
        )

        val runningLive = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = listOf(sampleOrder()),
            lastDeviceSnCode = "SN321",
            lastDeviceName = "321房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false,
            startedAtFor = { 100L }
        )
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(observedActive = false, liveModel = runningLive)
        )
    }
}
