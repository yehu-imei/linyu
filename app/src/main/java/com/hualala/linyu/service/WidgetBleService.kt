package com.hualala.linyu.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.data.BleArbiter
import com.hualala.linyu.data.BleShowerController
import com.hualala.linyu.data.RoomBindingPlugin
import com.hualala.linyu.data.ShowerController
import com.hualala.linyu.data.ShowerEvents
import com.hualala.linyu.data.ShowerOrderTarget
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.MoneyFormat
import com.hualala.linyu.utils.Notifier
import com.hualala.linyu.utils.PrefsHelper
import com.hualala.linyu.widget.LinYuWidget
import com.hualala.linyu.widget.WidgetBridge
import com.hualala.linyu.widget.WidgetBusyGate
import com.hualala.linyu.widget.WidgetRenderer
import com.hualala.linyu.widget.WidgetStartTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.hualala.linyu.data.DeviceInfoCache

/**
 * 小组件的**蓝牙表**开阀/关阀（前台服务）。
 *
 * ## 为什么必须有它
 *
 * 小组件是 RemoteViews，自己做不了 BLE——连接要 Context、要长连接、要权限，
 * 而且连接状态根本塞不进 RemoteViews。所以小组件上点「开始/停止」时，把活交给这个服务，
 * 它调用的是与 App 内**完全相同**的 [BleShowerController] 流程（开阀 / 关阀 + 结算）。
 *
 * ## 会话怎么传
 *
 * 蓝牙关阀要靠会话里的 `mac / protocolType / randomNumber`。App 内存里的 session
 * 服务读不到，所以开阀成功后写进 [PrefsHelper.bleSessionJson]，关阀时再读出来——
 * 这也是「App 已退出，小组件仍能关阀」的关键。
 *
 * ## 没有会话时
 *
 * 退回 [ShowerWatchService.finishShower]（沿用原有路径，它会把蓝牙表请求转发给 App）。
 */
class WidgetBleService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 冷启动进来的话 PrefsHelper / NetworkModule / AppLogger 都还没初始化
        ensureInit()
        val action = intent?.action
        val start = if (intent != null && action == ACTION_OPEN) WidgetStartTarget.fromIntent(intent) else null
        val stop = if (intent != null && action == ACTION_CLOSE) ShowerOrderTarget.fromIntent(intent) else null
        val busyToken = intent?.getLongExtra(EXTRA_BUSY_TOKEN, 0L) ?: 0L
        val sn = start?.takeIf { it.canStart() }?.snCode ?: stop?.currentOrder()?.snCode
        if (sn == null) {
            // 系统已按前台服务启动，即使动作失效也要先完成前台服务交接。
            startForeground(ID_IGNORED_REQUEST, Notifier.minimal(this))
            WidgetBridge.finishControlAction(this, busyToken, WidgetBusyGate.Owner.SERVICE)
            LinYuWidget.refreshAll(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // ⚠️ startForegroundService 起的服务，5 秒内必须挂前台通知；否则被系统直接杀。
        // 挂完再按用户的通知开关决定要不要摘掉（同 ShowerWatchService 的做法）。
        startForeground(Notifier.ID_IN_USE, Notifier.showStopping(this, deviceName(sn)))

        scope.launch {
            var handedOffToWatch = false
            try {
                when {
                    start != null -> doOpen(start, intent?.getStringExtra(EXTRA_MAC).orEmpty(), busyToken)
                    stop != null -> handedOffToWatch = doClose(stop, busyToken)
                }
            } catch (t: Throwable) {
                AppLogger.e("小组件蓝牙操作异常（$action）", t)
            } finally {
                // ⚠️ 桌面上的「正在开启…/正在关闭…」由**服务**负责收尾。
                //
                // busy 所有权在委托成功时已转给服务（token 认领），
                // 所以所有出口都必须在这里收尾。少了这一句，关阀其实已经成功了，
                // 卡片却会**一直转圈**停在「正在关闭…」。
                //
                // 例外一：这次操作**转交给了 ShowerWatchService**（缺少会话退回云端/监控关阀）；
                // 例外二：这次操作**转交给了 App**（App 接手用它的连接关阀）。
                // 两种转交都由接手方收尾，避免这里提前清掉 busyToken。
                //
                // 收尾要在 refreshAll **之前**：自己关的路径 doClose 里已经 `markFinished()` 过，
                // 此时重绘会直接落到「空闲」，不会先闪一下「使用中」。
                // 留了失败提示时 finishControlAction 只负责展示与过期清理，不会立刻清掉。
                if (!handedOffToWatch) {
                    WidgetBridge.finishControlAction(this@WidgetBleService, busyToken, WidgetBusyGate.Owner.SERVICE)
                }
                LinYuWidget.refreshAll(this@WidgetBleService)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ── 开阀 ──
    private suspend fun doOpen(target: WidgetStartTarget, mac: String, busyToken: Long) {
        val snCode = target.snCode
        val auth = NetworkModule.session()
        if (auth.owner != target.owner || !target.canStart()) return
        val name = deviceName(snCode)
        if (mac.isEmpty()) {
            Notifier.showOpenFailed(this, name, "缺少设备信息，请先在 App 里连接一次该设备")
            return
        }
        val device = runCatching { DeviceInfoCache.load(mac).data }.getOrNull()
        if (NetworkModule.session().loginCode != auth.loginCode || !target.canStart()) return
        if (device == null) {
            Notifier.showOpenFailed(this, name, "获取设备信息失败，请检查网络")
            return
        }
        if (device.snCode != snCode || !RoomBindingPlugin.allows(device.deviceName.orEmpty())) {
            AppLogger.w("小组件蓝牙开阀：设备已变化，已刷新小组件")
            return
        }

        val preCheck = try {
            com.hualala.linyu.data.AutoDeductCoordinator.runBeforeOpen(device, snCode)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            com.hualala.linyu.data.AutoDeductCoordinator.PreOpenCheck.Proceed()
        }
        if (NetworkModule.session().loginCode != auth.loginCode || !target.canStart()) return
        if (preCheck is com.hualala.linyu.data.AutoDeductCoordinator.PreOpenCheck.Blocked) {
            AppLogger.w("小组件蓝牙开阀前自动代扣未通过 ($snCode)：${preCheck.message}")
            WidgetBridge.markNotice(this, busyToken, WidgetRenderer.DisabledReason.FAILED)
            Notifier.showOpenFailed(this, name, preCheck.message)
            return
        }

        // 蓝牙通道互斥：App 可能正在操作同一台设备（两边同时 connectGatt 会互抢连接）
        val arbiterToken = BleArbiter.begin(snCode, "widget") ?: run {
            Notifier.showOpenFailed(this, name, "该设备正在处理其他蓝牙操作，请稍候再试")
            return
        }
        val outcome = try {
            BleShowerController.openValve(
                ble = BleController(this),
                device = device,
                loginCode = auth.loginCode,
                telephone = auth.telephone,
                canStartNewOrder = { target.canStart() && RoomBindingPlugin.allows(device.deviceName.orEmpty()) }
            )
        } finally {
            BleArbiter.end(arbiterToken)
        }
        if (NetworkModule.session().loginCode != auth.loginCode || PrefsHelper.loginCode != auth.loginCode) return
        when (outcome) {
            is BleShowerController.OpenOutcome.Opened -> {
                PrefsHelper.clearOccupied()
                PrefsHelper.bleSessionJson = gson.toJson(outcome.session)
                PrefsHelper.markBleDevice(snCode)
                if (PrefsHelper.lastDeviceSnCode == snCode) PrefsHelper.lastDeviceMac = mac
                AppLogger.i("小组件蓝牙开阀成功 $snCode")
                Notifier.showInUse(this, snCode, device.displayName, System.currentTimeMillis())
                ShowerWatchService.start(this, snCode)
            }
            is BleShowerController.OpenOutcome.Resumed -> {
                PrefsHelper.clearOccupied()
                PrefsHelper.bleSessionJson = gson.toJson(outcome.session)
                PrefsHelper.markBleDevice(snCode)
                AppLogger.i("小组件蓝牙恢复用水 $snCode")
                Notifier.showInUse(this, snCode, device.displayName, PrefsHelper.getStartedAt(snCode))
                ShowerWatchService.start(this, snCode)
            }
            // 已补结算上一笔遗留账单——提示用户重新点一次开阀
            is BleShowerController.OpenOutcome.Recovered ->
                Notifier.showOpenFailed(this, name, outcome.message)
            is BleShowerController.OpenOutcome.NotBleDevice -> {
                PrefsHelper.unmarkBleDevice(snCode)
                Notifier.showOpenFailed(this, name, "这台设备不支持蓝牙控制")
            }
            is BleShowerController.OpenOutcome.Occupied -> {
                val alreadyOccupied = PrefsHelper.occupiedSnCode == snCode
                PrefsHelper.occupiedSnCode = snCode
                WidgetBridge.markNotice(this, busyToken, WidgetRenderer.DisabledReason.IN_USE_BY_OTHERS)
                Notifier.showOccupied(this, name, alert = !alreadyOccupied)
            }
            is BleShowerController.OpenOutcome.Failed ->
                Notifier.showOpenFailed(this, name, outcome.message)
            is BleShowerController.OpenOutcome.Unconfirmed ->
                Notifier.showOpenFailed(this, name, outcome.message)
            null -> Notifier.showOpenFailed(this, name, "蓝牙开阀失败，请重试")
        }
    }

    // ── 关阀（不依赖 App 进程）──
    // 返回 true 表示 busyToken 已转交给 ShowerWatchService 收尾，本服务 finally 不应再清理。
    private suspend fun doClose(target: ShowerOrderTarget, busyToken: Long): Boolean {
        val snCode = target.snCode
        val auth = NetworkModule.session()
        if (auth.owner != target.owner) return false
        val order = target.currentOrder() ?: return false
        val name = order.deviceName.ifEmpty { deviceName(snCode) }
        val sessionJson = PrefsHelper.bleSessionJson
        val session = runCatching {
            gson.fromJson(sessionJson, BleShowerController.Session::class.java)
        }.getOrNull()

        if (session == null || session.snCode != snCode) {
            // 没有会话（App 还没连过 / 会话已清理）→ 退回原有路径
            AppLogger.w("小组件蓝牙关阀缺少会话，退回 ShowerWatchService $snCode")
            val handedOff = ShowerWatchService.finishShower(this, snCode, target, busyToken)
            if (!handedOff) {
                WidgetBridge.markNotice(this, busyToken, WidgetRenderer.DisabledReason.OPERATION_FAILED)
            }
            return handedOff
        }
        if ((session.authOwner != null && session.authOwner != target.owner) ||
            (order.orderNo.isNotBlank() && session.orderNo.isNotBlank() && session.orderNo != order.orderNo)
        ) return false

        // ⚠️ App 还活着（MainViewModel 存活）时，它握着内存里那条 BLE 连接；
        // 小组件再 connectGatt 会和它抢。转交 App 用它的连接关阀更稳
        // （App 若没有这条连接，它会自己重连设备重建会话再关，见 reconnectAndStopBle）。
        if (BleArbiter.appAlive) {
            AppLogger.i("小组件蓝牙关阀：App 存活，转交 App 处理 $snCode")
            // ⚠️ 转交不等于结束：busy 所有权转给 App，下面 finally 的服务收尾自动跳过，
            // 卡片会一直显示「正在关闭…」直到 App 把阀关掉。否则这里一返回 busy 就被清掉，
            // 卡片弹回「使用中」继续计时、过一两秒才变空闲——看着就像关闭被取消了。
            // App 那边在停止尝试结束时收尾（见 MainViewModel.endStopAttempt）。
            WidgetBridge.transferBusy(busyToken, WidgetBusyGate.Owner.APP)
            ShowerEvents.notifyStopBleRequest(snCode, target)
            return false
        }

        // 蓝牙通道互斥（App 不在，但可能仍有别的蓝牙操作在跑）
        val arbiterToken = BleArbiter.begin(snCode, "widget") ?: run {
            Notifier.showCloseFailed(this, name, "该设备正在处理其他蓝牙操作，请稍候再试")
            return false
        }

        val elapsed = ShowerController.elapsedSeconds(snCode)
        val ble = BleController(this)
        val outcome = try {
            val conn = try {
                BleShowerController.connectDevice(
                    ble = ble,
                    snCode = snCode,
                    ledgerMac = session.mac,
                    preferredMac = session.mac,
                    diagTag = "小组件蓝牙关阀"
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLogger.e("小组件蓝牙连接异常", t)
                null
            }
            if (conn !is BleShowerController.CandidateConnectResult.Ready) {
                AppLogger.w("小组件蓝牙连接失败：$conn")
                Notifier.showCloseFailed(this, name, "蓝牙连接失败，请靠近设备后重试")
                return false
            }
            if (target.currentOrder() == null || PrefsHelper.bleSessionJson != sessionJson ||
                NetworkModule.session().loginCode != auth.loginCode || PrefsHelper.loginCode != auth.loginCode
            ) return false
            BleShowerController.closeAndSettle(
                ble = ble,
                session = session,
                loginCode = auth.loginCode,
                telephone = auth.telephone
            )
        } finally {
            ble.disconnect()
            BleArbiter.end(arbiterToken)
        }
        if (target.currentOrder() == null || NetworkModule.session().loginCode != auth.loginCode ||
            PrefsHelper.loginCode != auth.loginCode
        ) return false
        when (outcome) {
            is BleShowerController.SettleOutcome.Uploaded -> {
                if (PrefsHelper.bleSessionJson == sessionJson) PrefsHelper.bleSessionJson = ""
                ShowerController.markFinished(snCode)
                // 服务端金额单位是**厘**，换算成元再交给通知（显示 3 位小数的准确值）
                val money = MoneyFormat.milliToYuan(outcome.rawUpMoney)
                // 立即记一笔「上次消费」，否则桌面卡片要等下次拉账单才更新
                if (money != null && money > 0) PrefsHelper.recordConsume(snCode, money)
                AppLogger.i("小组件蓝牙关阀+结算完成 $snCode 金额=$money")
                ShowerEvents.notifyFinished(ShowerEvents.Finished(snCode, name, elapsed, money, autoClosed = false, target = target))
                Notifier.showFinished(this, name, elapsed, money)
            }
            is BleShowerController.SettleOutcome.PartialSettlement -> {
                // 阀已关、上传未确认：保留活跃订单与落盘 session，
                // 交监控探活重试 upload；清掉就再没人能补这笔账。
                AppLogger.w("小组件蓝牙关阀已完成，结算待补，保留订单与会话等监控重试 $snCode")
                ShowerWatchService.start(this, snCode)
                Notifier.showSettling(this, Notifier.ID_FINISHED, "使用结束 · $name", elapsed)
            }
            is BleShowerController.SettleOutcome.CloseFailed -> {
                AppLogger.w("小组件蓝牙关阀未完成：$outcome")
                Notifier.showCloseFailed(this, name, "关闭设备未确认，请打开 App 重试")
            }
        }
        return false
    }

    private fun deviceName(snCode: String): String =
        (if (PrefsHelper.lastDeviceSnCode == snCode) PrefsHelper.lastDeviceName else "")
            .ifEmpty { "热水器" }

    private fun ensureInit() {
        if (!PrefsHelper.isInitialized) PrefsHelper.init(applicationContext)
        AppLogger.init(applicationContext)
        NetworkModule.restoreFromPrefs()
    }

    companion object {
        private const val EXTRA_MAC = "mac"
        private const val EXTRA_BUSY_TOKEN = "busyToken"
        private const val ID_IGNORED_REQUEST = 1007
        private const val ACTION_OPEN = "com.hualala.linyu.service.WIDGET_BLE_OPEN"
        private const val ACTION_CLOSE = "com.hualala.linyu.service.WIDGET_BLE_CLOSE"

        /**
         * 小组件请求开阀（蓝牙表）。返回是否成功起服务：
         * 失败时调用方保留 busy 所有权并当场提示，不留永久转圈。
         */
        internal fun open(context: Context, target: WidgetStartTarget, mac: String, busyToken: Long): Boolean {
            val i = Intent(context, WidgetBleService::class.java).apply {
                action = ACTION_OPEN
                target.putInto(this)
                putExtra(EXTRA_MAC, mac)
                putExtra(EXTRA_BUSY_TOKEN, busyToken)
            }
            return launch(context, i, "ble open")
        }

        /** 小组件请求关阀（蓝牙表）。返回是否成功起服务，语义同 [open]。 */
        internal fun close(context: Context, target: ShowerOrderTarget, busyToken: Long): Boolean {
            val i = Intent(context, WidgetBleService::class.java).apply {
                action = ACTION_CLOSE
                target.putInto(this)
                putExtra(EXTRA_BUSY_TOKEN, busyToken)
            }
            return launch(context, i, "ble close")
        }

        private fun launch(context: Context, intent: Intent, tag: String): Boolean {
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                AppLogger.w("蓝牙前台服务启动被拒（$tag）：${e.javaClass.simpleName} ${e.message}，降级为普通服务")
                runCatching { context.startService(intent) }
                    .onFailure { AppLogger.e("普通服务也起不来（$tag）", it) }
                    .isSuccess
            }
        }
    }
}
