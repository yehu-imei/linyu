package com.hualala.linyu.widget

import com.hualala.linyu.data.InstalledPlugins

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.data.OpenOutcome
import com.hualala.linyu.data.PickResult
import com.hualala.linyu.data.ShowerController
import com.hualala.linyu.data.ShowerOrderTarget
import com.hualala.linyu.service.QuickWaterTileService
import com.hualala.linyu.service.ShowerWatchService
import com.hualala.linyu.service.WidgetBleService
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.Notifier
import com.hualala.linyu.utils.PrefsHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 桌面小组件。
 *
 * 只做三件事：渲染、承接按钮点击、调 [ShowerController]。
 * 所有业务逻辑都在 ShowerController 里，和 App 内是同一份。
 *
 * ## 为什么开阀要委托前台服务
 * 广播 `goAsync()` 只有约 10 秒预算，而单次网络请求的最长时限
 * （OkHttp callTimeout 30 秒）就已经超过它：慢网下广播超时、进程被回收，
 * `downRate` 可能已经成功、本地却没有任何记录，用户再点一次就是重复下单。
 * 所以云端开阀 / 状态对账委托给 [ShowerWatchService] 前台服务执行，
 * 广播只负责领 busy token、起服务、立刻收尾；蓝牙开阀 / 关阀同理
 * （[WidgetBleService] / [ShowerWatchService]）。「选用设备」不开阀、
 * 不扣费，仍在广播里完成。
 *
 * ## 已知取舍
 * - 不连 MQTT，所以使用中看不到实时消费金额，只显示预扣
 * - 开阀有点击时刻定死的绝对截止（见 [WidgetBridge.OPEN_DEADLINE_MS]），
 *   截止前没发出的 `downRate` 直接失败可重试；已发出却没确认到的，
 *   落盘一条「结果未知」记录，显示「点此刷新」对账而不是假装成功或失败
 */
open class LinYuWidgetProvider : AppWidgetProvider() {

    /** 子类指定自己的尺寸 */
    open val size: WidgetSize get() = WidgetSize.SMALL

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        WidgetBridge.ensureInit(context)
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, render(context, id))
        }
    }

    /**
     * 用户拖动改变了小组件尺寸。
     *
     * 布局本身不再随尺寸切换了（2x2 只有一套，靠 weight 自适应），
     * 留着这个回调是为了顺手重新渲染一次，让拉伸后的内容跟当前状态对齐。
     */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle
    ) {
        WidgetBridge.ensureInit(context)
        WidgetBridge.render(context, appWidgetId, size)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        // 清掉这个 widget 的过渡态，免得反复增删后残留一堆无用条目
        appWidgetIds.forEach {
            WidgetBridge.forget(it)
            PrefsHelper.clearWidgetTab(it)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // 先让父类处理 APPWIDGET_UPDATE / ENABLED / DISABLED / DELETED 这些系统广播
        super.onReceive(context, intent)

        val action = intent.action ?: return
        if (action != ACTION_START && action != ACTION_STOP &&
            action != ACTION_REFRESH && action != ACTION_SET_TAB &&
            action != ACTION_PICK_DEVICE
        ) return

        val id = intent.getIntExtra(EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return

        // 切换 2x4 页面：存下选中项再重绘，不需要走网络，同步处理即可
        if (action == ACTION_SET_TAB) {
            WidgetBridge.ensureInit(context)
            PrefsHelper.setWidgetTab(id, intent.getIntExtra(EXTRA_TAB, 0))
            WidgetBridge.renderId(context, id)
            return
        }

        val pickMac = intent.getStringExtra(EXTRA_PICK_MAC) ?: ""
        val pickOwner = intent.getStringExtra(EXTRA_PICK_OWNER) ?: ""
        val startTarget = if (action == ACTION_START || action == ACTION_REFRESH) {
            WidgetStartTarget.fromIntent(intent)
        } else null
        val stopTarget = if (action == ACTION_STOP) ShowerOrderTarget.fromIntent(intent) else null

        // goAsync：告诉系统"这个广播还没处理完，别回收进程"，最多约 10 秒。
        // 开阀 / 对账 / 关阀都委托前台服务，广播本身只做校验、领 token、起服务，
        // 很快就能 finish，不再拿这 10 秒去赌网络往返。
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var busyToken = 0L
            try {
                WidgetBridge.ensureInit(context)
                val canHandle = when (action) {
                    ACTION_START -> startTarget?.canStart() == true && WidgetBridge.recoveryFor(startTarget) == null
                    ACTION_REFRESH -> startTarget?.canStart() == true && WidgetBridge.recoveryFor(startTarget) != null
                    ACTION_STOP -> stopTarget?.currentOrder() != null
                    ACTION_PICK_DEVICE -> InstalledPlugins.isInstalled(InstalledPlugins.NEARBY) &&
                        pickOwner.isNotBlank() && pickOwner == NetworkModule.session().owner
                    else -> true
                }
                if (!canHandle) {
                    // 旧按钮只刷新当前组件，避免干扰另一条正在处理的操作。
                    WidgetBridge.renderId(context, id)
                    return@launch
                }
                busyToken = WidgetBridge.beginControlAction(context, action)
                if (busyToken == 0L) {
                    // 已有操作进行中：互斥拒绝，只重绘让卡片保持进行中状态
                    WidgetBridge.renderId(context, id)
                    return@launch
                }
                handleAction(context, id, action, pickMac, pickOwner, startTarget, stopTarget, busyToken)
            } catch (e: Exception) {
                // 小组件里没有地方弹错误，只能落日志；界面靠重新渲染回落到真实状态
                AppLogger.e("Widget action failed: $action", e)
            } finally {
                if (busyToken != 0L) finishAction(context, pending, busyToken) else pending.finish()
            }
        }
    }

    /**
     * 广播收尾。
     *
     * 正常路径：清掉「进行中」再重绘——必须刷新桌面上的**所有**小组件，不能只刷被点的那个。
     * 2x2 和 2x4 可能同时摆在桌面上，它们读的是同一份 Prefs，只刷一个的话另一个会一直停在旧状态
     * （点了 2x2 开阀，2x4 还显示「空闲」）。
     *
     * 例外：本次操作留了一条要短暂展示的提示（「选用」失败）。小组件没有 toast 可弹，
     * 所以先把提示画出来，几秒后再清掉重绘。
     */
    private fun finishAction(
        context: Context,
        pending: BroadcastReceiver.PendingResult,
        busyToken: Long
    ) {
        // 已委托给前台服务的操作在这里是空操作：busy 归服务收尾。
        WidgetBridge.finishControlAction(context, busyToken)
        pending.finish()
    }

    private suspend fun handleAction(
        context: Context,
        appWidgetId: Int,
        action: String,
        pickMac: String,
        pickOwner: String,
        startTarget: WidgetStartTarget?,
        stopTarget: ShowerOrderTarget?,
        busyToken: Long
    ) {
        // 「选用」只换设备、不开阀，所以放在下面的 snCode 校验之前——
        // 这个动作本来就是要把「还没有设备」变成「有设备」
        if (action == ACTION_PICK_DEVICE) {
            // 先切回设备控制页再重绘：用户点完"选用"最想看的就是那一页，
            // 而切换又需要一次网络往返，正好利用这段时间显示「正在切换设备…」
            PrefsHelper.setWidgetTab(appWidgetId, 0)
            WidgetBridge.renderAll(context)

            // 新设备没查出来就保持原样，只报个错，别把用户原来那台也弄丢。
            // 失败原因分开报：设备不存在和网络不通，用户能做的事完全不一样
            when (val result = ShowerController.pickDevice(pickMac, pickOwner)) {
                PickResult.Ok -> AppLogger.i("Widget 选用设备成功 ($pickMac)")
                PickResult.StaleSelection -> AppLogger.i("小组件选用已取消：账户或设备筛选已变化")
                PickResult.DeviceNotFound -> {
                    AppLogger.w("Widget 选用失败：服务端没有这台设备 ($pickMac)")
                    WidgetBridge.markNotice(context, busyToken, WidgetRenderer.DisabledReason.DEVICE_NOT_FOUND)
                }
                PickResult.Network -> {
                    AppLogger.w("Widget 选用失败：网络异常 ($pickMac)")
                    WidgetBridge.markNotice(context, busyToken, WidgetRenderer.DisabledReason.NETWORK)
                }
            }
            return
        }

        WidgetBridge.executeControlAction(context, action, startTarget, stopTarget, busyToken)
    }

    /** 渲染单个 widget（不含"进行中"覆盖） */
    private fun render(context: Context, id: Int): android.widget.RemoteViews {
        val state = WidgetRenderer.readState()
        val disabled = WidgetBridge.busyReason(state)
        return WidgetRenderer.build(context, size, WidgetRenderer.readState(), id, disabled)
    }

    companion object {
        const val EXTRA_APPWIDGET_ID = "appWidgetId"
        const val ACTION_START = "com.hualala.linyu.widget.ACTION_START"
        const val ACTION_STOP = "com.hualala.linyu.widget.ACTION_STOP"
        const val ACTION_REFRESH = "com.hualala.linyu.widget.ACTION_REFRESH"
        const val ACTION_SET_TAB = "com.hualala.linyu.widget.ACTION_SET_TAB"
        const val ACTION_PICK_DEVICE = "com.hualala.linyu.widget.ACTION_PICK_DEVICE"
        const val EXTRA_TAB = "tab"
        const val EXTRA_PICK_MAC = "pickMac"
        const val EXTRA_PICK_OWNER = "pickOwner"

        /** 「选用」失败这类提示在桌面上停留多久 */
        internal const val NOTICE_DURATION_MS = 3_000L
    }
}

/** 1x1 小组件入口：一个按钮开关热水 */
class LinYuWidget1x1 : LinYuWidgetProvider() {
    override val size = WidgetSize.TILE
}

/** 2x2 小组件入口 */
class LinYuWidget2x2 : LinYuWidgetProvider() {
    override val size = WidgetSize.SMALL
}

/** 2x4 小组件入口 */
class LinYuWidget2x4 : LinYuWidgetProvider() {
    override val size = WidgetSize.WIDE
}

/**
 * 供外部（Provider、App 内部）复用的工具方法。
 *
 * 拆出来是为了让 App 侧不用持有 Provider 实例也能刷新桌面——
 * AppWidgetProvider 由系统实例化，自己 new 一个语义上是错的。
 */
object LinYuWidget {

    /** App 内状态变化时调用，把桌面上的小组件与控制中心磁贴全部刷新一遍 */
    fun refreshAll(context: Context) {
        WidgetBridge.ensureInit(context)
        WidgetBridge.forEachWidget(context) { id, size ->
            WidgetBridge.render(context, id, size)
        }
        QuickWaterTileService.requestSync(context)
    }

    internal fun refreshDeviceFilter(context: Context) {
        WidgetBridge.ensureInit(context)
        WidgetBridge.renderAll(context)
    }
}

/** Provider 与 App 共用的内部实现 */
internal object WidgetBridge {

    private var initialized = false

    /**
     * 小组件可能在一个全新的进程里被唤起（App 完全没运行过），
     * 那时 PrefsHelper / NetworkModule 都还没初始化，必须先补上。
     */
    fun ensureInit(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        if (!PrefsHelper.isInitialized) PrefsHelper.init(app)
        AppLogger.init(app)
        NetworkModule.restoreFromPrefs()
        initialized = true
    }

    // ── 进行中状态 ──
    // 全局一份，不按 widget id 分：一次操作本来就只可能有一个，按 id 分会造成
    // "只有被点的那个显示正在关闭，另一个要等结束才同步"。
    //
    // 所有权在 [WidgetBusyGate]：每次操作领一枚 token，委托 / 收尾 / 看护超时
    // 都只认自己的 token。以前 busy 是裸状态、delegated 是裸 Boolean，
    // 先标记委托再起服务、服务启动被拒时没人清，卡片永久转圈；
    // 旧操作的收尾也会误清新操作的 busy。
    private val busyGate = WidgetBusyGate()
    private val recoveries = mutableMapOf<WidgetStartTarget, WidgetOpenRecovery>()
    // 懒初始化：对象创建时就 new Handler 会让纯 JVM 单测（android stub）直接崩，
    // 且小组件进程没用到看护时也不必提前绑主线程 Looper。
    private val watchdogHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 云端开阀从点击到确认完的绝对预算。委托前台服务后不再受广播 10 秒限制，
     * 但仍要有界：截止定死在点击时刻并传全链，前置检查慢就少确认几轮，
     * 而不是每一步重新续时间。单次在途请求另有 OkHttp callTimeout 兜底。
     */
    internal const val OPEN_DEADLINE_MS = 20_000L

    /**
     * busy 看护超时：所有者丢失（服务没起来、进程内状态对不上）时的最后兜底。
     * 刻意给得很宽——蓝牙连接重试、关阀确认都可能跑很久，宁可多转一会儿，
     * 也不能把还在正常进行的操作提前清掉。正常收尾不靠它。
     */
    private fun watchdogMs(reason: WidgetRenderer.DisabledReason): Long = when (reason) {
        WidgetRenderer.DisabledReason.STARTING -> 120_000L
        WidgetRenderer.DisabledReason.STOPPING -> 180_000L
        WidgetRenderer.DisabledReason.REFRESHING,
        WidgetRenderer.DisabledReason.SWITCHING -> 90_000L
        else -> 30_000L
    }

    /** 提示的看护超时：正常由收尾流程 3 秒后清，这里只防收尾丢失时提示永久挂着。 */
    private const val NOTICE_WATCHDOG_MS = 15_000L

    private fun scheduleWatchdog(context: Context, token: Long, delayMs: Long) {
        val app = context.applicationContext
        watchdogHandler.postDelayed({
            // 只清自己那枚 token：期间用户又点了别的按钮，当前 busy 是新操作的，不动它。
            if (busyGate.clear(token)) {
                AppLogger.w("Widget busy 看护超时，已清理 token=$token")
                renderAll(app)
            }
        }, delayMs)
    }

    /**
     * 开始一次控制操作：互斥领 token 并挂看护，返回 0 表示已有操作
     * 进行中、本次被拒绝（调用方什么都不要执行）。调用方负责在
     * finally 里收尾同一枚 token。
     */
    fun beginControlAction(context: Context, action: String): Long {
        val reason = when (action) {
            LinYuWidgetProvider.ACTION_STOP -> WidgetRenderer.DisabledReason.STOPPING
            LinYuWidgetProvider.ACTION_REFRESH -> WidgetRenderer.DisabledReason.REFRESHING
            LinYuWidgetProvider.ACTION_PICK_DEVICE -> WidgetRenderer.DisabledReason.SWITCHING
            else -> WidgetRenderer.DisabledReason.STARTING
        }
        val token = busyGate.tryBegin(reason) ?: return 0L
        scheduleWatchdog(context, token, watchdogMs(reason))
        return token
    }

    /**
     * 委托前台服务执行：先把 busy 所有权转给 SERVICE 再起服务，
     * 起不来转回 CALLER 并当场换成失败提示。顺序见 WidgetBusyGate.delegate。
     */
    fun delegateToService(context: Context, token: Long, launch: () -> Boolean): Boolean {
        val started = busyGate.delegate(token, WidgetBusyGate.Owner.SERVICE, launch)
        if (!started) {
            markNotice(context, token, WidgetRenderer.DisabledReason.OPERATION_FAILED)
        }
        return started
    }

    /**
     * 把收尾责任转给 [owner]。只应在委托**成功**后调用：
     * 服务启动失败时所有权留在发起方，收尾流程会把 busy 换成失败提示并清掉，
     * 不会永久转圈。
     */
    fun transferBusy(token: Long, owner: WidgetBusyGate.Owner): Boolean =
        busyGate.transfer(token, owner)

    /**
     * 记一条「过几秒自己消失」的提示（小组件弹不了 toast，失败信息借 busy 位显示）。
     * 显示时长由收尾流程控制；这里另挂一条看护，防收尾丢失时提示永久挂着。
     */
    fun markNotice(context: Context, token: Long, reason: WidgetRenderer.DisabledReason) {
        if (busyGate.markNotice(token, reason)) {
            scheduleWatchdog(context, token, NOTICE_WATCHDOG_MS)
        }
    }

    /**
     * 记录一次开阀尝试：内存 + 同步落盘，返回是否落盘成功。
     * 在 downRate 发出**之前**调用（write-ahead），进程在请求飞行途中被杀，
     * 重启后仍能读到这条记录并走对账，而不是回到空闲诱导重复下单。
     * write-ahead 的意义全在落盘：存不下就必须让调用方在 dispatch
     * 之前失败，绝不能硬发 downRate 后进程被杀、无记录可对账。
     */
    fun recordOpenAttempt(target: WidgetStartTarget, attemptedAt: Long): Boolean {
        synchronized(recoveries) { recoveries[target] = WidgetOpenRecovery(target, attemptedAt) }
        if (!PrefsHelper.isInitialized) return false
        val saved = PrefsHelper.saveWidgetOpenRecovery(target.snCode, target.owner, attemptedAt)
        if (!saved) AppLogger.w("开阀尝试记录落盘失败 sn=${target.snCode}")
        return saved
    }

    /** 开阀结果未知：尝试记录保留（已在发出前落盘），busy 由收尾流程清，之后显示「点此刷新」。 */
    fun markUnknown(target: WidgetStartTarget, attemptedAt: Long) {
        recordOpenAttempt(target, attemptedAt)
    }

    fun recoveryFor(target: WidgetStartTarget): WidgetOpenRecovery? {
        synchronized(recoveries) { recoveries[target]?.let { return it } }
        if (!PrefsHelper.isInitialized) return null
        val attemptedAt = PrefsHelper.widgetOpenRecoveryAt(target.snCode, target.owner)
        if (attemptedAt <= 0L) return null
        val recovery = WidgetOpenRecovery(target, attemptedAt)
        synchronized(recoveries) { recoveries[target] = recovery }
        return recovery
    }

    fun clearRecovery(recovery: WidgetOpenRecovery) {
        val removed = synchronized(recoveries) {
            if (recoveries[recovery.target] === recovery) {
                recoveries.remove(recovery.target)
                true
            } else false
        }
        // 落盘那份只清 attemptedAt 一致的：期间若有更新的尝试记录，
        // 那是另一笔未对账的开阀，不能被这次收尾顺手抹掉。
        if (removed && PrefsHelper.isInitialized &&
            PrefsHelper.widgetOpenRecoveryAt(recovery.target.snCode, recovery.target.owner) ==
            recovery.attemptedAt
        ) {
            PrefsHelper.clearWidgetOpenRecovery(recovery.target.snCode, recovery.target.owner)
        }
    }

    /**
     * 明确结果回来后清掉**本调用**的尝试记录：只有 attemptedAt 与
     * 当前记录一致才清。本调用没 dispatch 过 downRate、或记录已被
     * 更新的尝试顶掉时，什么都不清。
     */
    fun clearRecoveryForAttempt(target: WidgetStartTarget, attemptedAt: Long) {
        val recovery = recoveryFor(target) ?: return
        if (recovery.attemptedAt == attemptedAt) clearRecovery(recovery)
    }

    /** 只清这枚 token 的 busy；已被新操作顶掉时不动当前状态。 */
    fun clearBusy(token: Long) {
        busyGate.clear(token)
        // unknown 不清：它表示"上一次操作结果未知"，要等用户手动刷新或 App 对齐后才消
    }

    /**
     * 无条件清 busy（兼容没有 token 的旧终局路径，如 App 内停止尝试结束）。
     * 新代码应优先用 [clearBusy] 带 token。
     */
    fun clearBusy() {
        busyGate.clearAny()
    }

    /** widget 被从桌面删除时调用 */
    fun forget(id: Int) {
        // 状态是全局的，单个 widget 被删不影响它
    }

    fun busyReason(state: WidgetState): WidgetRenderer.DisabledReason? {
        if (state is WidgetState.Running) {
            state.target?.let { target ->
                recoveryFor(WidgetStartTarget(target.snCode, target.owner))?.let(::clearRecovery)
            }
        }
        return busyGate.current()?.reason
            ?: if (state is WidgetState.Idle && recoveryFor(state.target) != null) {
                WidgetRenderer.DisabledReason.UNKNOWN
            } else null
    }

    /** 遍历桌面上所有「淋浴」小组件 */
    fun forEachWidget(context: Context, block: (id: Int, size: WidgetSize) -> Unit) {
        val manager = AppWidgetManager.getInstance(context)
        // ⚠️ 每加一个尺寸都要在这里登记，否则那个尺寸的组件收不到重绘
        val entries = listOf(
            LinYuWidget1x1::class.java to WidgetSize.TILE,
            LinYuWidget2x2::class.java to WidgetSize.SMALL,
            LinYuWidget2x4::class.java to WidgetSize.WIDE
        )
        entries.forEach { (cls, size) ->
            manager.getAppWidgetIds(ComponentName(context, cls)).forEach { block(it, size) }
        }
    }

    fun render(context: Context, id: Int, size: WidgetSize) {
        val state = WidgetRenderer.readState()
        val views = WidgetRenderer.build(
            context, size, state, id, busyReason(state),
            tab = PrefsHelper.widgetTab(id)
        )
        AppWidgetManager.getInstance(context).updateAppWidget(id, views)
    }

    /** 重绘桌面上所有「淋浴」小组件（1x1 / 2x2 / 2x4）并同步控制中心磁贴 */
    fun renderAll(context: Context) {
        forEachWidget(context) { id, size -> render(context, id, size) }
        QuickWaterTileService.requestSync(context)
    }

    /** 只重绘指定 id 的那个；没匹配到说明已被用户删除，什么都不做（busy 归它的所有者收尾） */
    fun renderId(context: Context, id: Int) {
        forEachWidget(context) { wid, size ->
            if (wid == id) render(context, id, size)
        }
    }

    /**
     * 进程级协程作用域：供控制中心磁贴触发开阀/对账时使用。
     * 不绑定在 TileService.onDestroy 上，避免用户点完磁贴立刻收起下拉面板时中断确认轮询。
     */
    private val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun launchControlAction(
        context: Context,
        action: String,
        startTarget: WidgetStartTarget? = null,
        stopTarget: ShowerOrderTarget? = null
    ) {
        val app = context.applicationContext
        controlScope.launch {
            var token = 0L
            try {
                ensureInit(app)
                token = beginControlAction(app, action)
                if (token == 0L) return@launch
                executeControlAction(app, action, startTarget, stopTarget, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("Control action failed: $action", e)
            } finally {
                if (token != 0L) finishControlAction(app, token)
            }
        }
    }

    /**
     * 收尾一次控制操作。只认 [token] + [owner]：
     * - 已委托给前台服务 / App 的，发起方收尾是空操作，busy 归受托方；
     * - token 已被新操作顶掉的，什么都不清，免得误杀新操作的进行中状态；
     * - 留了失败提示的，先把提示画出来，几秒后只清这枚 token 再重绘。
     */
    fun finishControlAction(
        context: Context,
        token: Long,
        owner: WidgetBusyGate.Owner = WidgetBusyGate.Owner.CALLER
    ) {
        if (!busyGate.owns(token, owner)) return
        val entry = busyGate.current() ?: return
        if (!entry.notice) {
            busyGate.clear(token)
            renderAll(context)
            return
        }
        renderAll(context)
        val app = context.applicationContext
        watchdogHandler.postDelayed({
            if (busyGate.clear(token)) renderAll(app)
        }, LinYuWidgetProvider.NOTICE_DURATION_MS)
    }

    /**
     * 桌面小组件与控制中心磁贴共用的开关水/刷新核心执行链。
     *
     * busy token 由调用方在 [beginControlAction] 领好并负责收尾；
     * 这里只负责执行与委托：
     * - 云端开阀 / 对账不在广播里跑（单次请求时限就超过 goAsync 预算），
     *   委托 [ShowerWatchService] 前台服务，服务以 [inForegroundService]=true
     *   回到这里执行全链，绝对截止 [deadlineMs] 从点击时刻一路传进来；
     * - 蓝牙开阀 / 关阀委托对应前台服务；
     * - 委托只在服务**启动成功**后才转移 busy 所有权，启动被拒则当场
     *   换成失败提示由发起方收尾，绝不留下永久转圈。
     */
    suspend fun executeControlAction(
        context: Context,
        action: String,
        startTarget: WidgetStartTarget?,
        stopTarget: ShowerOrderTarget?,
        token: Long,
        inForegroundService: Boolean = false,
        attemptedAtMs: Long = 0L,
        deadlineMs: Long = 0L
    ) {
        // 先画一次"进行中"，让用户点下去立刻有反馈。
        // 必须是 renderAll：操作状态是全局的，桌面上每个淋浴小组件与控制中心磁贴都该同时进入
        // 「正在开启…/正在关闭…」，只重绘被点的那个会让另一个看起来没反应
        renderAll(context)

        when (action) {
            LinYuWidgetProvider.ACTION_START -> {
                val target = startTarget ?: return
                val snCode = target.snCode
                val session = NetworkModule.session()
                val mac = PrefsHelper.lastDeviceMac
                val name = PrefsHelper.lastDeviceName.ifEmpty { "热水器" }
                if (target.owner != session.owner || !target.canStart() || recoveryFor(target) != null) return
                // 蓝牙表：RemoteViews / 磁贴自己开不了长流程 BLE，转交 WidgetBleService
                // （它走的是与 App 内完全相同的 BleShowerController 流程）
                if (PrefsHelper.isBleDevice(snCode)) {
                    AppLogger.i("Widget/Tile 检测到蓝牙表，转交 WidgetBleService 开阀 $snCode")
                    delegateToService(context, token) {
                        WidgetBleService.open(context, target, mac, token)
                    }
                    return
                }
                // 云端开阀委托前台服务：广播 / 磁贴进程随时可能被回收，
                // 不能拿 goAsync 的约 10 秒去赌最长 30 秒的单次请求。
                if (!inForegroundService) {
                    val attemptedAt = System.currentTimeMillis()
                    delegateToService(context, token) {
                        ShowerWatchService.startWidgetControl(
                            context, action, target, token, attemptedAt, attemptedAt + OPEN_DEADLINE_MS
                        )
                    }
                    return
                }
                val attemptedAt = attemptedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                val deadline = deadlineMs.takeIf { it > 0L } ?: (attemptedAt + OPEN_DEADLINE_MS)
                // 截止已过且 downRate 还没发：明确失败，用户重试不会重复下单。
                if (System.currentTimeMillis() >= deadline) {
                    AppLogger.w("Widget/Tile 开阀截止已过且未发 downRate ($snCode)")
                    markNotice(context, token, WidgetRenderer.DisabledReason.NETWORK)
                    Notifier.showOpenFailed(context, name, "网络较慢，未能及时开阀，请重试")
                    return
                }
                val preCheck = try {
                    com.hualala.linyu.data.AutoDeductCoordinator.runBeforeOpen(null, snCode)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    com.hualala.linyu.data.AutoDeductCoordinator.PreOpenCheck.Proceed()
                }
                if (NetworkModule.session().loginCode != session.loginCode) return
                if (preCheck is com.hualala.linyu.data.AutoDeductCoordinator.PreOpenCheck.Blocked) {
                    AppLogger.w("Widget/Tile 开阀前自动代扣未通过 ($snCode)：${preCheck.message}")
                    markNotice(context, token, WidgetRenderer.DisabledReason.FAILED)
                    Notifier.showOpenFailed(context, name, preCheck.message)
                    return
                }
                // 区分未发 / 已发 downRate：
                // - 未发时异常 = 普通网络失败，可以提示重试；
                // - 已发时异常 = 结果未知（请求可能已到达服务端），必须保留
                //   落盘的尝试记录走对账，绝不能提示重试造成重复下单。
                var downRateDispatched = false
                val outcome = try {
                    ShowerController.openValve(
                        snCode,
                        budgetMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L),
                        expectedOwner = target.owner,
                        canStartNewOrder = { target.canStart() && recoveryFor(target) == null },
                        deadlineMs = deadline,
                        onDownRateDispatch = {
                            // 落盘失败返回 false，ShowerController 在
                            // dispatch 前就失败，不硬发 downRate。
                            val saved = recordOpenAttempt(target, attemptedAt)
                            if (saved) downRateDispatched = true
                            saved
                        }
                    )
                } catch (e: CancellationException) {
                    if (downRateDispatched) markUnknown(target, attemptedAt)
                    throw e
                } catch (e: Exception) {
                    if (downRateDispatched) {
                        AppLogger.w("Widget/Tile 开阀已发 downRate 后异常，按结果未知处理 ($snCode)：${e.message}")
                        markUnknown(target, attemptedAt)
                        return
                    }
                    if (NetworkModule.session().loginCode != session.loginCode) return
                    AppLogger.w("Widget/Tile 开阀网络异常 ($snCode)：${e.message}")
                    markNotice(context, token, WidgetRenderer.DisabledReason.NETWORK)
                    Notifier.showOpenFailed(
                        context,
                        name,
                        "网络异常，请检查网络后重试"
                    )
                    return
                }
                // 明确结果回来后本调用的尝试记录作废（Unknown 除外，
                // 它正是要靠记录对账）。没 dispatch 过就不清别人的记录。
                if (outcome !is OpenOutcome.Unknown && downRateDispatched) {
                    clearRecoveryForAttempt(target, attemptedAt)
                }
                if (NetworkModule.session().loginCode != session.loginCode) return
                when (outcome) {
                    // Opened / Resumed：状态已落盘，重新渲染就会变成「使用中」
                    is OpenOutcome.Opened, is OpenOutcome.Resumed -> {
                        AppLogger.i("Widget/Tile 开阀成功 ($snCode)")
                        PrefsHelper.clearOccupied()
                        // 先把「使用中」通知发出去，**再**去起服务，确保用户立刻看到反馈
                        Notifier.showInUse(
                            context,
                            snCode,
                            name,
                            PrefsHelper.getStartedAt(snCode)
                        )
                        ShowerWatchService.start(context, snCode)
                    }

                    /**
                     * 设备正被别人用着。绝不能当成 Resumed 处理，否则会把别人的订单记成自己的。
                     */
                    is OpenOutcome.InUseByOthers -> {
                        AppLogger.w("Widget/Tile 开阀被拒（他人使用中）$snCode")
                        val alreadyOccupied = PrefsHelper.occupiedSnCode == snCode
                        PrefsHelper.occupiedSnCode = snCode
                        markNotice(context, token, WidgetRenderer.DisabledReason.IN_USE_BY_OTHERS)
                        Notifier.showOccupied(
                            context,
                            name,
                            alert = !alreadyOccupied
                        )
                    }

                    /**
                     * 开阀失败：卡片/磁贴闪 3 秒短提示，完整原因交给横幅通知。
                     */
                    is OpenOutcome.Failed -> {
                        AppLogger.w("Widget/Tile 开阀失败: ${outcome.message}")
                        markNotice(context, token, WidgetRenderer.DisabledReason.FAILED)
                        Notifier.showOpenFailed(
                            context,
                            name,
                            outcome.message
                        )
                    }

                    // 截止或轮询次数耗尽：尝试记录已落盘，显示「点此刷新」
                    // 由用户手动核对，避免重复下单。
                    OpenOutcome.Unknown -> {
                        AppLogger.w("Widget/Tile 开阀结果未知（查询未确认）")
                        markUnknown(target, attemptedAt)
                    }
                }
            }

            /**
             * 停止交给前台服务做（关阀确认 + 账单结算 + 通知），不受广播预算或下拉面板收起影响。
             * 启动失败当场提示，不留永久「正在关闭…」。
             */
            LinYuWidgetProvider.ACTION_STOP -> {
                val target = stopTarget?.takeIf { it.currentOrder() != null } ?: return
                val snCode = target.snCode
                AppLogger.i("Widget/Tile 请求停止 $snCode")
                delegateToService(context, token) {
                    if (PrefsHelper.isBleDevice(snCode)) {
                        WidgetBleService.close(context, target, token)
                    } else {
                        ShowerWatchService.finishShower(context, snCode, target, token)
                    }
                }
            }

            // 「状态未知」状态下用户点按钮：查一次服务端真实状态，把本地对齐。
            // 对账同样是网络请求，委托前台服务，不在广播里跑。
            LinYuWidgetProvider.ACTION_REFRESH -> {
                val target = startTarget ?: return
                val recovery = recoveryFor(target) ?: return
                if (!inForegroundService) {
                    val attemptedAt = System.currentTimeMillis()
                    delegateToService(context, token) {
                        ShowerWatchService.startWidgetControl(
                            context, action, target, token, attemptedAt, attemptedAt + OPEN_DEADLINE_MS
                        )
                    }
                    return
                }
                // 截止已过就别查了：尝试记录保留，用户再点一次即可，不会误清。
                if (deadlineMs > 0L && System.currentTimeMillis() >= deadlineMs) return
                when (val result = ShowerController.reconcile(target.snCode, target.owner, recovery.attemptedAt) {
                    target.matchesSelection() && recoveryFor(target) === recovery
                }) {
                    is com.hualala.linyu.data.WidgetReconcileResult.Running -> {
                        clearRecovery(recovery)
                        ShowerWatchService.refreshNotification(context, result.target)
                    }
                    com.hualala.linyu.data.WidgetReconcileResult.Resolved -> clearRecovery(recovery)
                    com.hualala.linyu.data.WidgetReconcileResult.Unknown,
                    com.hualala.linyu.data.WidgetReconcileResult.Stale -> Unit
                }
            }
        }
    }
}
