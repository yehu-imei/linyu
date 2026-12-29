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
 * ## 为什么不用 WorkManager / Service
 * 小组件的点击是用户主动触发的广播，`goAsync()` 就能撑住几秒的网络往返，
 * 没必要为这点事引入后台任务框架。真正需要长时间跑的场景（实时消费推送）
 * 小组件也不做，见下方「已知取舍」。
 *
 * ## 已知取舍
 * - 不连 MQTT，所以使用中看不到实时消费金额，只显示预扣
 * - 停止后不做账单结算（要轮询最多 7 秒，超出广播预算），打开 App 会正常结算
 * - 开阀/关阀的确认轮询有 6 秒预算，超时显示「状态未知」而不是假装成功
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

        // goAsync：告诉系统"这个广播还没处理完，别回收进程"，最多约 10 秒
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var busyStarted = false
            // busy 只是显示状态，拦不住已经发出的广播：双击、多个小组件
            // 或磁贴并发点击时，必须先抢到互斥门闩才能执行控制动作，
            // 否则两条协程都能通过下面的 canHandle 检查、重复下单/关阀。
            if (!WidgetBridge.tryAcquireGate()) {
                // 不重绘：正在跑的那个动作收尾时会 renderAll。
                // 这里若走 renderId，组件已被删除时它会 clearBusy，
                // 反而把持有者的门闩误放掉。
                AppLogger.i("Widget action ignored, another control action is in flight: $action")
                pending.finish()
                return@launch
            }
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
                busyStarted = true
                handleAction(context, id, action, pickMac, pickOwner, startTarget, stopTarget)
            } catch (e: Exception) {
                // 小组件里没有地方弹错误，只能落日志；界面靠重新渲染回落到真实状态
                AppLogger.e("Widget action failed: $action", e)
            } finally {
                // busyStarted 时由 finishControlAction 释放门闩（委托给
                // 前台服务时则由服务收尾的 clearBusy 释放）；没真正开始
                // 执行的动作（旧按钮等）在这里直接释放。
                if (busyStarted) {
                    finishAction(context, pending)
                } else {
                    WidgetBridge.releaseGate()
                    pending.finish()
                }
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
    private fun finishAction(context: Context, pending: BroadcastReceiver.PendingResult) {
        WidgetBridge.finishControlAction(context)
        pending.finish()
    }

    private suspend fun handleAction(
        context: Context,
        appWidgetId: Int,
        action: String,
        pickMac: String,
        pickOwner: String,
        startTarget: WidgetStartTarget?,
        stopTarget: ShowerOrderTarget?
    ) {
        // 「选用」只换设备、不开阀，所以放在下面的 snCode 校验之前——
        // 这个动作本来就是要把「还没有设备」变成「有设备」
        if (action == ACTION_PICK_DEVICE) {
            WidgetBridge.markBusy(WidgetRenderer.DisabledReason.SWITCHING)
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
                    WidgetBridge.markNotice(WidgetRenderer.DisabledReason.DEVICE_NOT_FOUND)
                }
                PickResult.Network -> {
                    AppLogger.w("Widget 选用失败：网络异常 ($pickMac)")
                    WidgetBridge.markNotice(WidgetRenderer.DisabledReason.NETWORK)
                }
            }
            return
        }

        WidgetBridge.executeControlAction(context, action, startTarget, stopTarget)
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
    // 只存在内存里：进程被杀就丢，丢了也只是少一次"正在开启…"的过渡动画，不影响正确性
    // 全局一份，不按 widget id 分：
    // 一次操作本来就只可能有一个，按 id 分会造成"只有被点的那个显示正在关闭，
    // 另一个要等结束才同步"——用户明确反馈过这个问题
    private var busy: WidgetRenderer.DisabledReason? = null
    private val recoveries = mutableMapOf<WidgetStartTarget, WidgetOpenRecovery>()

    /** 需要短暂停留在桌面上的提示（「选用」失败、开阀失败），由 [takeNotice] 取走 */
    private var notice: WidgetRenderer.DisabledReason? = null

    fun markBusy(reason: WidgetRenderer.DisabledReason) {
        notice = null            // 新操作开始，上一次留下的提示作废
        busy = reason
    }

    /**
     * 记一条「过几秒自己消失」的提示。
     *
     * 小组件弹不了 toast，失败信息只能借「进行中」这个位置显示一会儿。
     * 显示时长由调用方（Provider 的 `postDelayed`）控制。
     */
    fun markNotice(reason: WidgetRenderer.DisabledReason) {
        notice = reason
        busy = reason
    }

    /**
     * 这次操作交给了前台服务，busy 由服务完成后清。
     *
     * 用于「停止用水」：广播立刻返回，而关阀要 5 秒。若收尾时按常规清 busy，
     * 卡片会先弹回「使用中」（订单还在）、等关阀完再变空闲，中间闪一下。
     */
    private var delegated = false

    /** 本入口持有的门闩 token；委托后转到 [delegatedToken]，由受托方收尾释放。 */
    private var gateToken: Long? = null
    private var delegatedToken: Long? = null

    fun tryAcquireGate(): Boolean {
        val token = WidgetActionGate.tryAcquire() ?: return false
        gateToken = token
        return true
    }

    /** 只释放本入口那枚 token，动不了后来者/受托方的门闩。 */
    fun releaseGate() {
        WidgetActionGate.release(gateToken)
        gateToken = null
    }

    fun markDelegated() {
        delegated = true
        if (delegatedToken == null) {
            delegatedToken = gateToken
            gateToken = null
        }
    }

    /** 服务启动失败时撤销委托：token 回到本入口，由 finishControlAction 收尾释放。 */
    fun unmarkDelegated() {
        delegated = false
        if (gateToken == null) gateToken = delegatedToken
        delegatedToken = null
    }

    /**
     * 委托启动：先 markDelegated 再起服务（服务可能在启动返回前就收尾），
     * 启动抛异常/返回 false 时清掉 delegated 并把 token 还给本入口，
     * 否则 finishControlAction 会以为已委托而跳过收尾，门闩永久泄漏。
     */
    fun delegateOrRollback(launch: () -> Boolean): Boolean {
        markDelegated()
        val started = try {
            launch()
        } catch (e: Exception) {
            AppLogger.e("Widget delegate launch failed", e)
            false
        }
        if (!started) unmarkDelegated()
        return started
    }

    /** 取走「已交给服务」标记。服务自己那条路径不走广播，所以取过即清 */
    fun consumeDelegated(): Boolean {
        val v = delegated
        delegated = false
        return v
    }

    /** 取走待展示的提示，取过即失效（提示只该展示一次） */
    fun takeNotice(): WidgetRenderer.DisabledReason? {
        val n = notice
        notice = null
        return n
    }

    /** 只在这个提示还挂在屏幕上时清掉它；期间用户又点了别的按钮就交给那次操作收尾 */
    fun clearNotice(reason: WidgetRenderer.DisabledReason) {
        if (busy == reason) busy = null
    }

    fun markUnknown(target: WidgetStartTarget, attemptedAt: Long) {
        busy = null
        synchronized(recoveries) { recoveries[target] = WidgetOpenRecovery(target, attemptedAt) }
    }

    fun recoveryFor(target: WidgetStartTarget): WidgetOpenRecovery? =
        synchronized(recoveries) { recoveries[target] }

    fun clearRecovery(recovery: WidgetOpenRecovery) {
        synchronized(recoveries) {
            if (recoveries[recovery.target] === recovery) recoveries.remove(recovery.target)
        }
    }

    fun clearBusy() {
        busy = null
        // 只释放委托出去的那枚 token：委托给前台服务或转交 App 的动作
        // 由受托方在这里收尾。无关路径（旧通知、App 内停止、组件删除）
        // 调到这里时 delegatedToken 为空，不会误放正在跑的动作的门闩；
        // 转交 App 后若 App 没收尾，门闩靠持有超时兜底接管。
        WidgetActionGate.release(delegatedToken)
        delegatedToken = null
        delegated = false
        // unknown 不清：它表示"上一次操作结果未知"，要等用户手动刷新或 App 对齐后才消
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
        return busy ?: if (state is WidgetState.Idle && recoveryFor(state.target) != null) {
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

    /** 只重绘指定 id 的那个；没匹配到说明已被用户删除，什么都不做（busy 是全局的，归持有者收尾） */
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
        // 与小组件广播共用同一把门闩：磁贴和桌面小组件并发点击时
        // 也只能有一个控制动作在跑。
        if (!tryAcquireGate()) {
            AppLogger.i("Control action ignored, another control action is in flight: $action")
            ensureInit(app)
            renderAll(app)
            return
        }
        controlScope.launch {
            try {
                ensureInit(app)
                executeControlAction(app, action, startTarget, stopTarget)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("Control action failed: $action", e)
            } finally {
                finishControlAction(app)
            }
        }
    }

    fun finishControlAction(context: Context) {
        // 这次操作已经交给前台服务了（停止用水 / 蓝牙开阀），busy 归服务管，这里什么都不做；
        // 互斥门闩也继续由服务持有，直到它收尾时 clearBusy 才释放，
        // 否则关阀还在跑时第二次点击又能重复委托一遍。
        if (consumeDelegated()) return
        val notice = takeNotice()
        if (notice == null) {
            clearBusy()
            releaseGate()
            renderAll(context)
            return
        }
        // 提示展示期间按钮本来就可点（用户多半想重试），门闩现在就释放，
        // 不等提示消失；延迟清提示只动 busy 显示，不再碰门闩。
        releaseGate()
        renderAll(context)
        Handler(Looper.getMainLooper()).postDelayed({
            // 只在提示还挂着时清它。这几秒里用户又点了别的按钮的话，
            // busy 已经是那次操作的状态了，别去动它
            clearNotice(notice)
            renderAll(context)
        }, LinYuWidgetProvider.NOTICE_DURATION_MS)
    }

    /**
     * 桌面小组件与控制中心磁贴共用的开关水/刷新核心执行链。
     */
    suspend fun executeControlAction(
        context: Context,
        action: String,
        startTarget: WidgetStartTarget?,
        stopTarget: ShowerOrderTarget?
    ) {
        markBusy(
            when (action) {
                LinYuWidgetProvider.ACTION_STOP -> WidgetRenderer.DisabledReason.STOPPING
                LinYuWidgetProvider.ACTION_REFRESH -> WidgetRenderer.DisabledReason.REFRESHING
                else -> WidgetRenderer.DisabledReason.STARTING
            }
        )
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
                    // 委托服务开阀；启动失败清 delegated、由本入口收尾，
                    // 不能把 busy 和门闩留给一个没起来的服务。
                    if (!delegateOrRollback { WidgetBleService.open(context, target, mac) }) {
                        markNotice(WidgetRenderer.DisabledReason.FAILED)
                    }
                    return
                }
                // ⚠️ `openValve` 的**第一步**就是网络请求（`queryUsing`），而它自己没有
                // try/catch——断网时异常会一路冒到外层 catch 里，若不接住就没有失败反馈。
                // 这里统一转成卡片/磁贴提示 + 横幅通知。
                val attemptedAt = System.currentTimeMillis()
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
                    markNotice(WidgetRenderer.DisabledReason.FAILED)
                    Notifier.showOpenFailed(context, name, preCheck.message)
                    return
                }
                val remainBudgetMs = (7_500L - (System.currentTimeMillis() - attemptedAt)).coerceAtLeast(2_500L)
                val outcome = try {
                    ShowerController.openValve(
                        snCode,
                        budgetMs = remainBudgetMs,
                        expectedOwner = target.owner,
                        canStartNewOrder = { target.canStart() && recoveryFor(target) == null }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (NetworkModule.session().loginCode != session.loginCode) return
                    AppLogger.w("Widget/Tile 开阀网络异常 ($snCode)：${e.message}")
                    markNotice(WidgetRenderer.DisabledReason.NETWORK)
                    Notifier.showOpenFailed(
                        context,
                        name,
                        "网络异常，请检查网络后重试"
                    )
                    return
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
                        markNotice(WidgetRenderer.DisabledReason.IN_USE_BY_OTHERS)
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
                        markNotice(WidgetRenderer.DisabledReason.FAILED)
                        Notifier.showOpenFailed(
                            context,
                            name,
                            outcome.message
                        )
                    }

                    // 预算或轮询次数耗尽：显示「点此刷新」由用户手动核对，避免重复下单。
                    OpenOutcome.Unknown -> {
                        AppLogger.w("Widget/Tile 开阀结果未知（查询未确认）")
                        markUnknown(target, attemptedAt)
                    }
                }
            }

            /**
             * 停止交给前台服务做（关阀确认 + 账单结算 + 通知），不受广播预算或下拉面板收起影响。
             */
            LinYuWidgetProvider.ACTION_STOP -> {
                val target = stopTarget?.takeIf { it.currentOrder() != null } ?: return
                val snCode = target.snCode
                AppLogger.i("Widget/Tile 请求停止 $snCode")
                val started = delegateOrRollback {
                    if (PrefsHelper.isBleDevice(snCode)) {
                        WidgetBleService.close(context, target)
                    } else {
                        ShowerWatchService.finishShower(context, snCode, target)
                    }
                }
                if (!started) {
                    // 服务没起来：busy 交回本入口收尾清掉，别永久转圈/占门闩
                    AppLogger.w("Widget/Tile 停止委托启动失败 $snCode")
                }
            }

            // 「状态未知」状态下用户点按钮：查一次服务端真实状态，把本地对齐
            LinYuWidgetProvider.ACTION_REFRESH -> {
                val target = startTarget ?: return
                val recovery = recoveryFor(target) ?: return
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

