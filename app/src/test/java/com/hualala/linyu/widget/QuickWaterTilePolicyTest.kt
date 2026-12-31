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
        // 看到使用中（Stop）去点，后台已结单变空闲：不能反手新开一单
        val runningRendered = QuickWaterTilePolicy.resolve(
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
            QuickWaterTilePolicy.resolveClick(runningRendered.snapshot, idleLive)
        )
        // 看到空闲（Start）去点，后台刚开起水来：不能反手把水关掉
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(idleLive.snapshot, runningRendered)
        )
        // 快照与实时一致时正常执行
        assertEquals(
            idleLive.defaultAction,
            QuickWaterTilePolicy.resolveClick(idleLive.snapshot, idleLive)
        )
    }

    @Test
    fun staleRenderedSnapshotNeverStartsValve() {
        fun idleStart(sn: String = "SN320", sessionOwner: String = owner) =
            QuickWaterTilePolicy.resolve(
                isLoggedIn = true,
                sessionOwner = sessionOwner,
                activeOrders = emptyList(),
                lastDeviceSnCode = sn,
                lastDeviceName = "320房",
                roomAllowed = true,
                occupied = false,
                busyReason = null,
                hasRecovery = false
            )

        val liveStart = idleStart()

        // 看到「请先登录 / 选择设备」（OpenApp）去点，后台刚变空闲：
        // 旧判定只比高亮，两边都不高亮会直接开阀扣费；快照判定必须 NoOp。
        val loggedOut = QuickWaterTilePolicy.resolve(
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
        assertEquals("请先登录", loggedOut.subtitle)
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(loggedOut.snapshot, liveStart)
        )

        val noDevice = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = emptyList(),
            lastDeviceSnCode = null,
            lastDeviceName = "",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false
        )
        assertEquals("选择设备", noDevice.subtitle)
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(noDevice.snapshot, liveStart)
        )

        // 看到「点此刷新」（Reconcile）去点，后台已对齐变空闲：不能顺手开阀
        val reconcile = QuickWaterTilePolicy.resolve(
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
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(reconcile.snapshot, liveStart)
        )

        // 目标设备或账户在渲染后变了：不能对新目标执行旧点击
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(idleStart(sn = "SN321").snapshot, liveStart)
        )
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(
                idleStart(sessionOwner = "2002:8002").snapshot, liveStart
            )
        )

        // 进行中（NoOp）渲染后后台变空闲：不能把忙碌期的点击变成开阀
        val busy = QuickWaterTilePolicy.resolve(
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
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(busy.snapshot, liveStart)
        )

        // 同设备同 orderNo 但开阀时刻不同（新一单）：旧 Stop 点击不能关新单
        val renderedStop = QuickWaterTilePolicy.resolve(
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
        val restarted = QuickWaterTilePolicy.resolve(
            isLoggedIn = true,
            sessionOwner = owner,
            activeOrders = listOf(sampleOrder()),
            lastDeviceSnCode = "SN321",
            lastDeviceName = "321房",
            roomAllowed = true,
            occupied = false,
            busyReason = null,
            hasRecovery = false,
            startedAtFor = { 200L }
        )
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(renderedStop.snapshot, restarted)
        )

        // 没有渲染快照（进程刚起来还没同步）：先同步，不执行
        assertEquals(
            QuickWaterTilePolicy.Action.NoOp,
            QuickWaterTilePolicy.resolveClick(null, liveStart)
        )

        // OpenApp 与 OpenApp 一致时仍打开 App（登录态变化不影响这个意图）
        assertEquals(
            QuickWaterTilePolicy.Action.OpenApp,
            QuickWaterTilePolicy.resolveClick(loggedOut.snapshot, noDevice)
        )
    }
}
