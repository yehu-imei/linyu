package com.hualala.linyu.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.ble.BleConnectResult
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.data.BleArbiter
import com.hualala.linyu.data.BleShowerController
import com.hualala.linyu.data.CloseDisposition
import com.hualala.linyu.data.CloseOutcome
import com.hualala.linyu.data.MacFormat
import com.hualala.linyu.data.KeyedTaskRegistry
import com.hualala.linyu.data.OrderPresence
import com.hualala.linyu.data.ShowerController
import com.hualala.linyu.data.ShowerEvents
import com.hualala.linyu.data.ShowerOrderTarget
import com.hualala.linyu.data.closeDisposition
import com.hualala.linyu.data.monitorSerials
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.MoneyFormat
import com.hualala.linyu.utils.Notifier
import com.hualala.linyu.utils.PrefsHelper
import com.hualala.linyu.widget.LinYuWidget
import com.hualala.linyu.widget.LinYuWidgetProvider
import com.hualala.linyu.widget.WidgetBridge
import com.hualala.linyu.widget.WidgetBusyGate
import com.hualala.linyu.widget.WidgetStartTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicInteger
import com.hualala.linyu.data.SettlementEngine

/**
 * 自动关停结算时鉴权解析失败，监控该不该停。
 *
 * 只有真失效才停：已登出（下一轮 watch 循环本来也会 break），
 * 或订单已被别处清理（没什么可结算的了）。
 * 仍登录且订单还在时失败只可能是瞬时的（网络抖动、项目账户还没同步上），
 * 返回 false 让 watch 下一轮重新查订单、重试结算，
 * 而不是永久退出把订单卡在「使用中」。
 */
internal fun watchFinishAuthFailureShouldStop(isLoggedIn: Boolean, isRunning: Boolean): Boolean =
    !isLoggedIn || !isRunning

/** 鉴权失败重试上限：15 秒一轮加退避，20 次约覆盖十几分钟的瞬时故障。 */
internal const val WATCH_AUTH_MAX_RETRIES = 20

internal enum class WatchAuthRetryDecision { STOP, RETRY, GIVE_UP }

/**
 * 鉴权失败后监控的去向（纯函数）。
 * 永久类失败（订单属于其他账户、要去官方 App 核对等，重试多少次都一样）
 * 和真失效直接停；瞬时失败重试，但连续失败满 [WATCH_AUTH_MAX_RETRIES]
 * 次就放弃并通知用户，不能无上限地每 15 秒重试到天荒地老。
 * [consecutiveFailures] 含本次失败。
 */
internal fun watchAuthRetryDecision(
    isLoggedIn: Boolean,
    isRunning: Boolean,
    consecutiveFailures: Int,
    permanent: Boolean
): WatchAuthRetryDecision = when {
    permanent || watchFinishAuthFailureShouldStop(isLoggedIn, isRunning) ->
        WatchAuthRetryDecision.STOP
    consecutiveFailures >= WATCH_AUTH_MAX_RETRIES -> WatchAuthRetryDecision.GIVE_UP
    else -> WatchAuthRetryDecision.RETRY
}

/** 永久类鉴权失败：账户归属/项目变更问题，靠重试解决不了。 */
internal fun isPermanentWatchAuthFailure(message: String?): Boolean {
    val text = message.orEmpty()
    return listOf("属于其他账户", "切回原账户", "官方 App", "设备信息不一致", "项目已变化")
        .any { text.contains(it) }
}

/** 鉴权重试退避：15s 起翻倍，封顶 60s（循环本身还有一轮 15s 等待）。 */
internal fun watchAuthBackoffMs(consecutiveFailures: Int): Long =
    minOf(15_000L shl minOf((consecutiveFailures - 1).coerceAtLeast(0), 2), 60_000L)

/**
 * 用水监控（前台服务）。
 *
 * ## 为什么必须有它
 *
 * 原来「倒计时 + 每 15 秒轮询订单」这两件事写在 `MainViewModel.timerJob` 里，
 * 而那个 Job：
 * - 在 [com.hualala.linyu.ui.MainViewModel.minimizeShower] 里被 cancel —— 退出洗澡页就停摆
 * - 只在 `startShower` 里启动 —— **从小组件开阀时压根不会启动**
 *
 * 结果就是：退出使用页、或者从桌面小组件开的水，超时了也没人管，
 * 小组件会一直卡在「使用中」。
 *
 * 搬到服务里之后，监控跟界面彻底解耦：App 在不在前台、有没有被划掉，都不影响。
 *
 * ## 判定逻辑
 *
 * **唯一判据是「服务端还有没有这个订单」**，倒计时只决定什么时候醒过来查：
 * - 每 15 秒一轮；快关停时（剩余 ≤ 14 秒）改成精确等到那一刻
 * - 查到订单没了 → 结束流程
 * - 请求失败（不确定）→ 什么都不做，下一轮再说，**绝不因为一次网络抖动就误判结束**
 */
class ShowerWatchService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchJobs = KeyedTaskRegistry<Job>()
    private val finishingCount = AtomicInteger(0)
    private val widgetControlCount = AtomicInteger(0)
    @Volatile private var attachedInUse = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 这个进程可能是被 startForegroundService 冷启动的，
        // PrefsHelper / NetworkModule / AppLogger 都还没初始化
        ensureInit()

        if (intent?.action == ACTION_MONITOR_EXISTING_ORDER) {
            val target = ShowerOrderTarget.fromIntent(intent)
            val order = target?.currentOrder()
            if (target == null || order == null) {
                // 指令可能在启动前台服务后才失效。已有监控不应被这条旧指令覆盖。
                if (watchJobs.isEmpty() && finishingCount.get() == 0 && widgetControlCount.get() == 0) {
                    startForeground(ID_STALE_STOP, Notifier.minimal(this))
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            if (finishingCount.get() == 0) {
                val orders = PrefsHelper.getActiveOrders()
                if (orders.size > 1) {
                    attachForeground(inUseNotification(orders))
                } else {
                    attachForeground(Notifier.showInUse(
                        this, target.snCode, order.deviceName.ifEmpty { "热水器" }, target.startedAtMs, target
                    ))
                }
            }
            startWatching(target.snCode)
            return START_STICKY
        }

        // 小组件 / 磁贴云端开阀与状态对账：委托到前台服务执行，
        // 不受广播 goAsync 约 10 秒预算限制（单次请求时限就超过它）。
        // busy token 与点击时刻定死的绝对截止随 intent 一起传进来，
        // 收尾只清这枚 token。
        if (intent?.action == ACTION_WIDGET_CONTROL) {
            val widgetAction = intent.getStringExtra(EXTRA_WIDGET_ACTION).orEmpty()
            val target = WidgetStartTarget.fromIntent(intent)
            val token = intent.getLongExtra(EXTRA_BUSY_TOKEN, 0L)
            val attemptedAt = intent.getLongExtra(EXTRA_ATTEMPTED_AT, 0L)
            val deadline = intent.getLongExtra(EXTRA_DEADLINE, 0L)
            // startForegroundService 起的服务 5 秒内必须挂前台通知，
            // 即使指令已经失效也要先完成交接。
            // REFRESH 只是只读对账，不能挂「正在开启」：有活跃订单就挂
            // 使用中通知，没有就挂最简通知，别让用户以为又开了一单。
            if (widgetAction == LinYuWidgetProvider.ACTION_REFRESH) {
                val orders = PrefsHelper.getActiveOrders()
                attachForeground(
                    if (orders.isNotEmpty()) inUseNotification(orders)
                    else Notifier.minimal(this)
                )
            } else {
                attachForeground(Notifier.showStarting(this, deviceNameFor(target?.snCode.orEmpty())))
            }
            if (target == null ||
                (widgetAction != LinYuWidgetProvider.ACTION_START &&
                    widgetAction != LinYuWidgetProvider.ACTION_REFRESH)
            ) {
                WidgetBridge.finishControlAction(this, token, WidgetBusyGate.Owner.SERVICE)
                updateForegroundOrStop()
                return START_NOT_STICKY
            }
            widgetControlCount.incrementAndGet()
            scope.launch {
                try {
                    WidgetBridge.executeControlAction(
                        context = this@ShowerWatchService,
                        action = widgetAction,
                        startTarget = target,
                        stopTarget = null,
                        token = token,
                        inForegroundService = true,
                        attemptedAtMs = attemptedAt,
                        deadlineMs = deadline
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("Widget control failed: $widgetAction", e)
                } finally {
                    WidgetBridge.finishControlAction(
                        this@ShowerWatchService, token, WidgetBusyGate.Owner.SERVICE
                    )
                    widgetControlCount.decrementAndGet()
                    updateForegroundOrStop()
                }
            }
            return START_NOT_STICKY
        }

        // 关水进行中保留现有的前台状态，等关水流程结束时再刷新。
        if (intent?.action == ACTION_REFRESH_NOTIFICATION && finishingCount.get() > 0) {
            return START_STICKY
        }

        // 两种「结束用水」请求，流程完全一样：
        //   ACTION_FINISH      —— 用户在小组件上点了停止
        //   ACTION_STOP_SHOWER —— 通知栏那条上的「结束使用」按钮
        if (intent?.action == ACTION_FINISH || intent?.action == Notifier.ACTION_STOP_SHOWER) {
            val sn = intent.getStringExtra(EXTRA_SNCODE).orEmpty()
            val target = ShowerOrderTarget.fromIntent(intent)
            val busyToken = intent.getLongExtra(EXTRA_BUSY_TOKEN, 0L)
            if (target == null || target.snCode != sn || target.currentOrder() == null) {
                clearBusyFor(busyToken)
                LinYuWidget.refreshAll(this)
                val orders = PrefsHelper.getActiveOrders()
                if (orders.isEmpty()) {
                    if (finishingCount.get() == 0 && widgetControlCount.get() == 0 && watchJobs.isEmpty()) {
                        startForeground(ID_STALE_STOP, Notifier.minimal(this))
                        stopSelf(startId)
                    }
                } else {
                    attachForeground(inUseNotification(orders))
                    monitorSerials(orders).forEach(::startWatching)
                }
                return START_NOT_STICKY
            }
            finishingCount.incrementAndGet()
            watchJobs.remove(sn)?.cancel()
            // 先挂前台通知：用 startForegroundService 起的服务，5 秒内不挂就会被系统崩掉
            attachForeground(Notifier.showStopping(this, deviceNameFor(sn)))
            scope.launch {
                try {
                    doFinish(target, busyToken)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("ShowerWatch 关阀异常 $sn：${e.message}")
                    clearBusyFor(busyToken)
                    LinYuWidget.refreshAll(this@ShowerWatchService)
                } finally {
                    finishingCount.decrementAndGet()
                    if (PrefsHelper.isLoggedIn && ShowerController.isRunning(sn)) {
                        startWatching(sn)
                    }
                    updateForegroundOrStop()
                }
            }
            return START_NOT_STICKY
        }

        if (!PrefsHelper.isLoggedIn) {
            stopSelf()
            return START_NOT_STICKY
        }

        val activeOrders = PrefsHelper.getActiveOrders()
        val requestedSn = intent?.getStringExtra(EXTRA_SNCODE)?.takeIf { it.isNotEmpty() }
        val serials = requestedSn?.let(::listOf) ?: monitorSerials(activeOrders)
        if (serials.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        attachForeground(inUseNotification(activeOrders))
        serials.forEach(::startWatching)
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (attachedInUse) Notifier.cancelInUse(this)
        super.onDestroy()
    }

    // ════════════════════════════════════════════

    private suspend fun watch(snCode: String) {
        AppLogger.i("ShowerWatch 开始监控 $snCode")
        var consecutiveFailures = 0
        var authFailures = 0
        // 首次探活也等一个间隔：刚开阀时连接可能还没释放，别立刻去抢
        var nextBleProbeAtMs = System.currentTimeMillis() + BLE_PROBE_INTERVAL_MS
        var bleProbeFailures = 0
        while (scope.isActive) {
            try {
                // 快关停了就精确等到那一刻，否则 15 秒一轮
                val remain = PrefsHelper.getAutoDisconRemain(snCode)
                delay(if (remain in 1..14) remain * 1000L else 15_000L)

                if (!PrefsHelper.isLoggedIn) break
                if (ShowerController.isClosing(snCode)) continue
                if (!ShowerController.isRunning(snCode)) break
                val target = ShowerOrderTarget.capture(snCode) ?: continue

                // ⚠️ 蓝牙表**不能**用云端订单判断：它没有 4G，服务端 tcpDevice 通道
                // 里根本没有它的订单，queryUsing 永远回 data=null → 会被当成
                // 「订单没了」误触发自动结算（水其实还在流）。
                // 以前蓝牙分支只按本地 isRunning 合成 Original，Ended 永远不可达，
                // 设备自己超时关停（state=3/6/0）没人发现，本地会一直卡「使用中」。
                // 现在低频连 BLE 查真实 state，见 probeBleDevice 的控频说明。
                if (PrefsHelper.isBleDevice(snCode)) {
                    val now = System.currentTimeMillis()
                    if (now < nextBleProbeAtMs) continue
                    when (probeBleDevice(target)) {
                        BleProbeResult.Finished -> return
                        BleProbeResult.StillRunning -> {
                            bleProbeFailures = 0
                            nextBleProbeAtMs = now + BLE_PROBE_INTERVAL_MS
                        }
                        BleProbeResult.RetryLater -> {
                            // 连不上/查不到/补结算没确认都不判结束，退避后重试，
                            // 活跃订单保留，补结算凭据不会丢。
                            bleProbeFailures++
                            val backoff = BLE_PROBE_INTERVAL_MS shl minOf(bleProbeFailures - 1, 2)
                            nextBleProbeAtMs = now + minOf(backoff, BLE_PROBE_MAX_BACKOFF_MS)
                        }
                    }
                    consecutiveFailures = 0
                    continue
                }

                val status = ShowerController.orderPresence(snCode, target.orderNo)
                if (ShowerController.isClosing(snCode)) continue
                if (target.currentOrder() == null) continue

                if (status is OrderPresence.Ended) {
                    if (status.replacingOrderOwner == null && target.orderNo.isNotBlank()) {
                        val deviceCtx = try {
                            com.hualala.linyu.data.ProjectAuthRepository.forDevice(snCode)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (deviceCtx != null &&
                            SettlementEngine.isOrderStillUnsettledPreDeduct(target.orderNo, snCode, deviceCtx)
                        ) {
                            AppLogger.w("ShowerWatch：$snCode 查询空闲但订单仍处于未结算预扣态，暂不判自动关闭")
                            continue
                        }
                    }
                    when (finish(target, status.replacingOrderOwner, authFailures + 1)) {
                        FinishResult.Done -> return
                        FinishResult.RetryAuth -> {
                            authFailures++
                            delay(watchAuthBackoffMs(authFailures))
                        }
                    }
                } else {
                    authFailures = 0
                }
                consecutiveFailures = 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 一轮监控抛异常（云端查询/结算/通知等）不能让整个监控任务
                // 就此退出：退避后下一轮重试，订单还在就继续盯。
                consecutiveFailures++
                val backoffMs = minOf(15_000L shl minOf(consecutiveFailures - 1, 2), 60_000L)
                AppLogger.w("ShowerWatch 监控异常 $snCode（第 $consecutiveFailures 次），${backoffMs}ms 后重试：${e.message}")
                delay(backoffMs)
            }
        }
        AppLogger.i("ShowerWatch 退出监控 $snCode")
    }

    private enum class BleProbeResult { StillRunning, Finished, RetryLater }

    /**
     * 低频 BLE 探活：查设备真实 state，识别自动关停并补结算。
     *
     * 控频/防抢连接三道闸：
     * 1. 调用方保证至少间隔 [BLE_PROBE_INTERVAL_MS] 才探一次，失败退避；
     * 2. App 正握着这台设备的 ready 连接时跳过，不另起 GATT 抢连接
     *    （只认 BleArbiter 登记的 ready 连接，不认 ViewModel 存活——
     *    App 切后台时 ViewModel 还活着但没握连接，探活必须能跑）；
     * 3. 走 [BleArbiter] 令牌，与 App/小组件的开阀关阀互斥。
     *
     * state 判定：1=还在出水；3/6=已关阀有遗留记录，走 closeAndSettle
     * 补结算（upload，不报 fail）；0=已空闲无记录，按自动关停收尾，
     * 不报 fail（记录可能已在别处结清，报 fail 有作废已结账单的风险）；
     * 其它/查不到=未知，保留订单退避重试，绝不误判结束。
     */
    private suspend fun probeBleDevice(target: ShowerOrderTarget): BleProbeResult {
        val snCode = target.snCode
        if (BleArbiter.appHoldsReadyConnection(snCode)) return BleProbeResult.StillRunning
        val order = target.currentOrder() ?: return BleProbeResult.RetryLater
        val auth = NetworkModule.session()
        if (auth.owner != target.owner || auth.loginCode.isBlank() || auth.telephone.isBlank()) {
            return BleProbeResult.RetryLater
        }
        val sessionJson = PrefsHelper.bleSessionJson
        val stored = runCatching {
            Gson().fromJson(sessionJson, BleShowerController.Session::class.java)
        }.getOrNull()?.takeIf {
            it.snCode == snCode &&
                (it.authOwner == null || it.authOwner == target.owner) &&
                (it.orderNo.isBlank() || target.orderNo.isBlank() || it.orderNo == target.orderNo)
        }
        val token = BleArbiter.begin(snCode, "watch") ?: return BleProbeResult.RetryLater
        val ble = BleController(this)
        try {
            val conn = BleShowerController.connectDevice(
                ble = ble,
                snCode = snCode,
                ledgerMac = order.deviceMac,
                preferredMac = stored?.mac,
                diagTag = "ShowerWatch 蓝牙探活"
            )
            val address = (conn as? BleShowerController.CandidateConnectResult.Ready)?.mac ?: run {
                AppLogger.w("ShowerWatch 蓝牙探活连接失败 $snCode，稍后重试")
                return BleProbeResult.RetryLater
            }
            val st = ble.query(timeoutMs = 4_000L) ?: return BleProbeResult.RetryLater
            if (ShowerController.isClosing(snCode) || target.currentOrder() == null) {
                return BleProbeResult.StillRunning
            }
            return when (st.state) {
                1 -> BleProbeResult.StillRunning
                3, 6 -> {
                    AppLogger.i("ShowerWatch 检测到蓝牙表自动关停待结算 $snCode state=${st.state}")
                    val session = stored?.copy(mac = address) ?: BleShowerController.Session(
                        snCode = snCode, mac = address,
                        protocolType = st.protocolType, randomNumber = st.randomNumber,
                        consumeDate = "", orderNo = target.orderNo,
                        projectId = order.projectId, accountId = order.accountId,
                        authOwner = target.owner
                    )
                    when (val outcome = BleShowerController.closeAndSettle(
                        ble, session, auth.loginCode, auth.telephone
                    )) {
                        is BleShowerController.SettleOutcome.Uploaded ->
                            if (finishBleAutoClosed(target, MoneyFormat.milliToYuan(outcome.rawUpMoney))) {
                                BleProbeResult.Finished
                            } else BleProbeResult.StillRunning
                        // 补结算没确认：保留活跃订单与会话，退避后重试 upload
                        else -> {
                            AppLogger.w("ShowerWatch 蓝牙补结算未确认 $snCode：$outcome，稍后重试")
                            BleProbeResult.RetryLater
                        }
                    }
                }
                0 -> {
                    AppLogger.i("ShowerWatch 检测到蓝牙表已空闲 $snCode，按自动关停收尾")
                    if (finishBleAutoClosed(target, null)) BleProbeResult.Finished
                    else BleProbeResult.StillRunning
                }
                else -> {
                    AppLogger.w("ShowerWatch 蓝牙探活未知状态 $snCode state=${st.state}，暂不判结束")
                    BleProbeResult.RetryLater
                }
            }
        } finally {
            ble.disconnect()
            BleArbiter.end(token)
        }
    }

    /** 蓝牙自动关停收尾：清本地状态（只清目标订单）、发通知与结束事件。 */
    private fun finishBleAutoClosed(
        target: ShowerOrderTarget,
        money: Double?
    ): Boolean {
        // 设备名要在清活跃订单之前取，清完就只剩「上次设备」兜底了
        val elapsed = elapsedSec(target.startedAtMs)
        val deviceName = deviceNameFor(target.snCode)
        if (!ShowerController.markFinishedFromWatch(target)) return false
        finishingCount.incrementAndGet()
        try {
            // 只清本订单的会话，别清掉后来新订单刚落盘的
            val current = runCatching {
                Gson().fromJson(PrefsHelper.bleSessionJson, BleShowerController.Session::class.java)
            }.getOrNull()
            if (current != null && current.snCode == target.snCode &&
                (current.orderNo.isBlank() || target.orderNo.isBlank() ||
                    current.orderNo == target.orderNo)
            ) {
                PrefsHelper.bleSessionJson = ""
            }
            LinYuWidget.refreshAll(this)
            Notifier.showAutoClosed(this, deviceName, elapsed, money)
            ShowerEvents.notifyFinished(
                ShowerEvents.Finished(
                    target.snCode, deviceName, elapsed, money,
                    autoClosed = true, target = target
                )
            )
            AppLogger.i("ShowerWatch 蓝牙自动关停完成 ${target.snCode} 用时 ${elapsed}s 消费 $money")
        } finally {
            finishingCount.decrementAndGet()
        }
        return true
    }

    private enum class FinishResult { Done, RetryAuth }

    /** 检测到用水结束。手动关阀正在等待确认时，继续监控，不抢先结算。 */
    private suspend fun finish(
        target: ShowerOrderTarget,
        replacingOrderOwner: Boolean?,
        authFailureCount: Int = 1
    ): FinishResult {
        val snCode = target.snCode
        // 已经被别处清理过了（比如用户在 App 里手动停的）——不重复处理
        if (!ShowerController.isRunning(snCode)) {
            return FinishResult.Done
        }

        val startedAt = target.startedAtMs
        val elapsed = elapsedSec(startedAt)
        val deviceName = deviceNameFor(snCode)
        val orderNo = target.currentOrder()?.orderNo
            ?: return if (ShowerController.isRunning(snCode)) FinishResult.RetryAuth else FinishResult.Done
        val settlementContext = try { com.hualala.linyu.data.ProjectAuthRepository.forDevice(snCode) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            val decision = watchAuthRetryDecision(
                isLoggedIn = PrefsHelper.isLoggedIn,
                isRunning = ShowerController.isRunning(snCode),
                consecutiveFailures = authFailureCount,
                permanent = isPermanentWatchAuthFailure(e.message)
            )
            AppLogger.w(
                "ShowerWatch 结算鉴权失败 $snCode（第 $authFailureCount 次）: ${e.message}，" +
                    when (decision) {
                        WatchAuthRetryDecision.STOP -> "永久失败或登录/订单已失效，退出监控"
                        WatchAuthRetryDecision.GIVE_UP -> "重试已达上限，退出监控并通知用户"
                        WatchAuthRetryDecision.RETRY -> "保留监控，退避后重试"
                    }
            )
            if (decision == WatchAuthRetryDecision.GIVE_UP) {
                Notifier.showCloseUnconfirmed(this, deviceName)
            }
            return if (decision == WatchAuthRetryDecision.RETRY) {
                FinishResult.RetryAuth
            } else {
                FinishResult.Done
            }
        }

        // ⚠️ 顺序要紧：先清本地状态，小组件的 isRunning() 才会变 false。
        // 以前没有这一步，所以自动关停后小组件永远停在「使用中」。
        if (!ShowerController.markFinishedFromWatch(target)) {
            return if (ShowerController.isRunning(snCode)) FinishResult.RetryAuth else FinishResult.Done
        }
        finishingCount.incrementAndGet()
        // 旧账单结算期间，同一设备的新订单也能注册自己的监控。
        currentCoroutineContext()[Job]?.let { watchJobs.remove(snCode, it) }
        try {
            LinYuWidget.refreshAll(this)

            // 状态先更新，金额到达后更新原通知。
            val automatic = replacingOrderOwner == null
            val noticeID = if (automatic) Notifier.ID_AUTO_CLOSED else Notifier.ID_FINISHED
            val title = if (automatic) "设备已自动关停" else "使用结束"
            Notifier.showSettling(this, noticeID, "$title · $deviceName", elapsed)
            val finished = ShowerEvents.Finished(
                snCode, deviceName, elapsed, null, autoClosed = automatic, target = target,
                replacingOrderOwner = replacingOrderOwner
            )
            if (!automatic) ShowerEvents.notifyFinished(finished)

            val money = try {
                SettlementEngine.settleAmount(orderNo, startedAt, snCode, deviceName, settlementContext)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            LinYuWidget.refreshAll(this)

            if (automatic) Notifier.showAutoClosed(this, deviceName, elapsed, money)
            else Notifier.showFinished(this, deviceName, elapsed, money)
            AppLogger.i("ShowerWatch 检测到结束 $snCode 用时 ${elapsed}s 消费 $money")

            if (automatic) ShowerEvents.notifyFinished(finished.copy(money = money))
        } finally {
            finishingCount.decrementAndGet()
        }
        return FinishResult.Done
    }

    /**
     * 用户主动结束用水。
     *
     * 关阀确认和账单结算合起来可能超过小组件广播
     * `goAsync()` 约 10 秒的预算——在广播里做的话，最后那条带金额的通知发不出去。
     * 服务没有这个时限，所以整条流程都在这儿。
     */
    private suspend fun doFinish(target: ShowerOrderTarget, busyToken: Long = 0L) {
        val snCode = target.snCode
        // 压根没在用水就别走这套。
        // 少了这道检查，点一下通知栏的「结束用水」（那时已经没有活跃订单了）
        // 会跑完整个流程：closeValve 失败、settleAmount 因为 startedAt=0
        // 拿回上一次的账单金额，最后弹一条「用时 0 秒 · 消费 ¥上次的金额」的假通知。
        if (target.currentOrder() == null || ShowerController.isClosing(snCode)) {
            // 小组件的 busy 归服务管（token 所有权已转移，见 WidgetBusyGate），
            // 这条提前返回也必须清掉，否则卡片会永远卡在「正在关闭…」
            clearBusyFor(busyToken)
            LinYuWidget.refreshAll(this)
            return
        }

        val startedAt = target.startedAtMs
        val elapsed = elapsedSec(startedAt)
        val deviceName = deviceNameFor(snCode)

        // 蓝牙表：云端 `closeOrder` 对它不适用（orderNo 为空会报「订单号不能为空」），
        // 关阀要靠 App 内存里的 BLE 连接。服务没有这条连接，只能发事件让 App 走
        // stopBleShower。App 进程不在（连接已丢）时，App 也关不了，如实提示用户。
        if (PrefsHelper.isBleDevice(snCode)) {
            AppLogger.i("ShowerWatch 检测到蓝牙表 $snCode，转发给 App 走 BLE 关阀")
            clearBusyFor(busyToken)
            LinYuWidget.refreshAll(this)
            ShowerEvents.notifyStopBleRequest(snCode, target)
            return
        }

        // ⚠️ orderNo 必须在**关阀之前**敲定，所以它在 `markFinished` 之前读——
        // 本地清理会把活跃订单删掉，之后就再也读不到（`queryUsing` 也问不出来了，
        // 因为订单已经没了）。而开阀后 orderNo 是异步轮询补上的，
        // 「开完水马上停」时本地存的还是空串，那就白丢了结算用的那个直答接口。
        val orderNo = ShowerController.resolveOrderNo(snCode, target)
        val settlementContext = try { com.hualala.linyu.data.ProjectAuthRepository.forDevice(snCode) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            clearBusyFor(busyToken)
            LinYuWidget.refreshAll(this)
            Notifier.showCloseFailed(this, deviceName, e.message ?: "设备账户不可用")
            return
        }

        // 保留原订单、项目账户和开始时间直到关阀确认；小组件 busy 提供“正在关闭”反馈。
        // ⚠️ 这里**故意不清 busy**：清了小组件会立刻变成「空闲」，
        // 用户在等待关阀确认时看不到操作进度。
        // 留着它，卡片会一直显示「正在关闭…」，等关阀完再一起清（见下）。
        LinYuWidget.refreshAll(this)

        // 关阀结果决定后续分支；失败和未确认都不能进入结算或完成通知。
        val closeResult = ShowerController.closeValve(snCode, orderNo, target)

        when (closeDisposition(closeResult)) {
            CloseDisposition.RESTORE_FAILED -> {
                val message = (closeResult as CloseOutcome.Failed).message
                AppLogger.w("ShowerWatch 关阀失败 $snCode: $message")
                clearBusyFor(busyToken)
                LinYuWidget.refreshAll(this)
                Notifier.showCloseFailed(this, deviceName, message)
                ShowerEvents.notifyOrdersRestored()
                return
            }

            CloseDisposition.RESTORE_UNCONFIRMED -> {
                val message = (closeResult as CloseOutcome.Unconfirmed).message
                AppLogger.w("ShowerWatch 停止未确认 $snCode: $message")
                clearBusyFor(busyToken)
                LinYuWidget.refreshAll(this)
                Notifier.showCloseUnconfirmed(this, deviceName)
                ShowerEvents.notifyOrdersRestored()
                return
            }

            CloseDisposition.COMPLETE -> Unit
        }

        // 关阀走完了才收掉「正在关闭…」，卡片从它直接跳到「空闲」，
        // 中间不会再闪一下「使用中」
        clearBusyFor(busyToken)
        LinYuWidget.refreshAll(this)

        // 只有关阀确认成功后，App 才能退出使用页并展示完成状态。
        ShowerEvents.notifyFinished(
            ShowerEvents.Finished(snCode, deviceName, elapsed, null, autoClosed = false, target = target,
                replacingOrderOwner = (closeResult as CloseOutcome.Closed).replacingOrderOwner)
        )

        // 关阀已经确认，账单还在路上——先挂一条「结算中」。
        // 它和结束通知**用的是同一个 id**，所以下面 showFinished 是**原地更新**，
        // 用户看到的是同一条通知从「结算中」变成「消费 ¥x.xx」，不会蹦出两条。
        Notifier.showSettling(this, Notifier.ID_FINISHED, "使用结束 · $deviceName", elapsed)

        val money = try {
            SettlementEngine.settleAmount(orderNo, startedAt, snCode, deviceName, settlementContext)
        } catch (_: Exception) { null }
        LinYuWidget.refreshAll(this)

        Notifier.showFinished(this, deviceName, elapsed, money)
        AppLogger.i("ShowerWatch 用户结束 $snCode 用时 ${elapsed}s 消费 $money")
    }

    /** 关闭常规提醒时也保留前台运行，由 Notifier 提供低优先级的后台提示。 */
    private fun attachForeground(n: android.app.Notification) {
        startForeground(Notifier.ID_IN_USE, n)
        attachedInUse = true
    }

    private fun elapsedSec(startedAt: Long): Int =
        if (startedAt > 0) ((System.currentTimeMillis() - startedAt) / 1000).toInt() else 0

    private fun startWatching(snCode: String) {
        val job = watchJobs.getOrStart(snCode) {
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job] ?: return@launch
                try {
                    watch(snCode)
                } finally {
                    watchJobs.remove(snCode, self)
                    updateForegroundOrStop()
                }
            }
        }
        job.start()
    }

    /** 有 token 只清那枚；通知栏停止没有 token，走旧的无条件清。 */
    private fun clearBusyFor(busyToken: Long) {
        if (busyToken != 0L) WidgetBridge.clearBusy(busyToken) else WidgetBridge.clearBusy()
    }

    private fun updateForegroundOrStop() {
        if (finishingCount.get() > 0 || widgetControlCount.get() > 0) return
        val activeOrders = if (PrefsHelper.isLoggedIn) PrefsHelper.getActiveOrders() else emptyList()
        if (activeOrders.isNotEmpty()) {
            // 开阀刚成功时监控可能还没被 start 意图拉起来，这里顺手确保，
            // 免得收尾把服务停掉、订单没人监控。
            attachForeground(inUseNotification(activeOrders))
            monitorSerials(activeOrders).forEach(::startWatching)
            return
        }
        if (watchJobs.isEmpty()) stopSelf()
    }

    private fun inUseNotification(orders: List<com.hualala.linyu.model.ActiveOrder>): android.app.Notification {
        if (orders.size > 1) return Notifier.showInUseSummary(this, orders.size)
        // ⚠️ 绝不能 `first()`：这里是前台服务的主线程，抛异常 = 整个进程死掉，
        // BLE 连接、计时、结算监控全部陪葬（09-29 实测过一次：蓝牙开阀成功后
        // 活跃订单没落盘，列表为空，进程当场崩掉，水关不了）。
        // 列表为空说明本地状态丢了，用「上次设备」兜底出一条通知，保住服务。
        val order = orders.firstOrNull()
            ?: return Notifier.showInUse(
                this,
                PrefsHelper.lastDeviceSnCode,
                PrefsHelper.lastDeviceName.ifEmpty { "热水器" },
                PrefsHelper.getStartedAt(PrefsHelper.lastDeviceSnCode)
            )
        return Notifier.showInUse(
            this,
            order.snCode,
            order.deviceName.ifEmpty { "热水器" },
            PrefsHelper.getStartedAt(order.snCode)
        )
    }

    private fun deviceNameFor(snCode: String): String =
        ShowerController.activeOrderFor(snCode)?.deviceName?.takeIf { it.isNotEmpty() }
            ?: PrefsHelper.lastDeviceName.ifEmpty { "热水器" }

    private fun ensureInit() {
        if (!PrefsHelper.isInitialized) PrefsHelper.init(applicationContext)
        AppLogger.init(applicationContext)
        NetworkModule.restoreFromPrefs()
    }

    companion object {
        private const val ID_STALE_STOP = 1006

        /** 蓝牙探活最小间隔：连接设备有成本，不能跟云端一样 15 秒一轮 */
        private const val BLE_PROBE_INTERVAL_MS = 60_000L

        /** 蓝牙探活失败退避上限 */
        private const val BLE_PROBE_MAX_BACKOFF_MS = 300_000L
        const val EXTRA_SNCODE = "snCode"
        const val ACTION_FINISH = "com.hualala.linyu.service.ACTION_FINISH"
        private const val ACTION_REFRESH_NOTIFICATION = "com.hualala.linyu.service.REFRESH_NOTIFICATION"
        private const val ACTION_MONITOR_EXISTING_ORDER = "com.hualala.linyu.service.MONITOR_EXISTING_ORDER"
        private const val ACTION_WIDGET_CONTROL = "com.hualala.linyu.service.WIDGET_CONTROL"
        private const val EXTRA_WIDGET_ACTION = "widgetAction"
        private const val EXTRA_BUSY_TOKEN = "busyToken"
        private const val EXTRA_ATTEMPTED_AT = "attemptedAtMs"
        private const val EXTRA_DEADLINE = "deadlineMs"

        /** 从设置页更新活跃订单的通知，已有监控任务由 watchJobs 去重。 */
        internal fun refreshNotification(context: Context) {
            if (PrefsHelper.getActiveOrders().isEmpty()) return
            val intent = Intent(context, ShowerWatchService::class.java).setAction(ACTION_REFRESH_NOTIFICATION)
            launch(context, intent, "refresh notification")
        }

        internal fun refreshNotification(context: Context, target: ShowerOrderTarget) {
            if (target.currentOrder() == null) return
            val intent = Intent(context, ShowerWatchService::class.java).setAction(ACTION_MONITOR_EXISTING_ORDER)
            target.putInto(intent)
            launch(context, intent, "monitor existing order")
        }

        /** 开始（或确保正在）监控某台设备 */
        fun start(context: Context, snCode: String) {
            if (snCode.isEmpty()) return
            val i = Intent(context, ShowerWatchService::class.java).apply {
                putExtra(EXTRA_SNCODE, snCode)
            }
            launch(context, i, "start")
        }

        /**
         * 小组件 / 磁贴云端开阀与状态对账委托到前台服务执行。
         *
         * [attemptedAtMs] / [deadlineMs] 是点击时刻定死的尝试时间与绝对截止，
         * 一路传进执行链，不在服务里重新起算。返回是否成功起服务：
         * 失败时调用方保留 busy 所有权并当场提示，不留永久转圈。
         */
        internal fun startWidgetControl(
            context: Context,
            action: String,
            target: WidgetStartTarget,
            busyToken: Long,
            attemptedAtMs: Long,
            deadlineMs: Long
        ): Boolean {
            val i = Intent(context, ShowerWatchService::class.java).apply {
                this.action = ACTION_WIDGET_CONTROL
                putExtra(EXTRA_WIDGET_ACTION, action)
                putExtra(EXTRA_BUSY_TOKEN, busyToken)
                putExtra(EXTRA_ATTEMPTED_AT, attemptedAtMs)
                putExtra(EXTRA_DEADLINE, deadlineMs)
                target.putInto(this)
            }
            return launch(context, i, "widget control")
        }

        /**
         * 请求结束用水（小组件点停止走这条）。
         *
         * 之所以不直接在小组件里做：关阀 + 结算要 12 秒以上，
         * 超过广播 `goAsync()` 约 10 秒的预算。
         *
         * 返回是否成功起服务，失败时调用方保留 busy 所有权并当场提示。
         */
        fun finishShower(
            context: Context,
            snCode: String,
            target: ShowerOrderTarget? = ShowerOrderTarget.capture(snCode),
            busyToken: Long = 0L
        ): Boolean {
            if (snCode.isEmpty()) return false
            val i = Intent(context, ShowerWatchService::class.java).apply {
                action = ACTION_FINISH
                putExtra(EXTRA_SNCODE, snCode)
                putExtra(EXTRA_BUSY_TOKEN, busyToken)
                target?.putInto(this)
            }
            return launch(context, i, "finish")
        }

        /**
         * 起服务，失败要**记日志**。
         *
         * 原来这里是 `runCatching {}` 一包了事——启动失败没有任何痕迹，
         * 表现就是「小组件开阀后没有使用中通知，也没有自动关停」，但日志里一片正常，
         * 完全查不出来。Android 12+ 在后台起前台服务本来就可能被拒
         * （`ForegroundServiceStartNotAllowedException`），这属于**预期内**的失败，
         * 降级成普通后台服务再试一次：拿不到前台待遇，但进程还活着就还能监控。
         */
        private fun launch(context: Context, intent: Intent, tag: String): Boolean {
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                AppLogger.w("前台服务启动被拒（$tag）：${e.javaClass.simpleName} ${e.message}，降级为普通服务")
                runCatching { context.startService(intent) }
                    .onFailure { AppLogger.e("普通服务也起不来（$tag）", it) }
                    .isSuccess
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ShowerWatchService::class.java)) }
        }
    }
}
