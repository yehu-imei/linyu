package com.hualala.linyu.widget

import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.data.ActiveOrderRepository
import com.hualala.linyu.data.RoomBindingPlugin
import com.hualala.linyu.data.ShowerController
import com.hualala.linyu.data.ShowerOrderTarget
import com.hualala.linyu.model.ActiveOrder
import com.hualala.linyu.utils.PrefsHelper

/**
 * 控制中心（快捷设置磁贴）的状态与点击判定策略。
 *
 * 与桌面 1x1 小组件保持同一套目标设备与安全边界：
 * - 单笔进行中订单：高亮显示「使用中」，点击直接关阀结算（不受寝室筛选遮蔽）
 * - 多笔进行中订单（>=2）：不猜测用户要关哪一台，高亮提示并点击进入 App 首页处理
 * - 无进行中订单且已登录、上次设备通过寝室筛选：显示设备短名，点击直接开阀（含自动代扣）
 * - 未登录 / 未选设备 / 被寝室筛选拦截：点击打开 App 首页
 */
internal object QuickWaterTilePolicy {

    enum class VisualState {
        ACTIVE,
        INACTIVE,
        UNAVAILABLE
    }

    sealed interface Action {
        data class Start(val target: WidgetStartTarget) : Action
        data class Stop(val target: ShowerOrderTarget) : Action
        data class Reconcile(val target: WidgetStartTarget) : Action
        data object OpenApp : Action
        data object NoOp : Action
    }

    data class Model(
        val visualState: VisualState,
        val title: String,
        val subtitle: String,
        val defaultAction: Action
    ) {
        /** 这次渲染给用户看的动作快照，点击时拿它和实时状态比对。 */
        val snapshot: RenderedSnapshot get() = snapshotOf(defaultAction)
    }

    /**
     * 渲染快照：用户点下去之前**看到**的动作与目标。
     *
     * 只比高亮（STATE_ACTIVE）不够：「请先登录 / 选择设备」和「空闲可开阀」
     * 都是不高亮，后台在这期间变空闲时，旧判定会把本意是打开 App 的点击
     * 直接变成开阀扣费。快照把动作种类 + snCode + owner（关阀再加 orderNo）
     * 一起钉住，点击时与实时模型不一致就只同步刷新、什么都不执行，
     * 不依赖读回 subtitle 文案。
     */
    data class RenderedSnapshot(
        val kind: Kind,
        val snCode: String? = null,
        val owner: String? = null,
        val orderNo: String? = null,
        /** 关阀再钉住开阀时刻：同设备同 orderNo 的新一单不能被旧点击关掉。 */
        val startedAtMs: Long? = null
    ) {
        enum class Kind { START, STOP, RECONCILE, OPEN_APP, NO_OP }
    }

    fun snapshotOf(action: Action): RenderedSnapshot = when (action) {
        is Action.Start -> RenderedSnapshot(
            RenderedSnapshot.Kind.START, action.target.snCode, action.target.owner
        )
        is Action.Stop -> RenderedSnapshot(
            RenderedSnapshot.Kind.STOP, action.target.snCode, action.target.owner,
            action.target.orderNo, action.target.startedAtMs
        )
        is Action.Reconcile -> RenderedSnapshot(
            RenderedSnapshot.Kind.RECONCILE, action.target.snCode, action.target.owner
        )
        Action.OpenApp -> RenderedSnapshot(RenderedSnapshot.Kind.OPEN_APP)
        Action.NoOp -> RenderedSnapshot(RenderedSnapshot.Kind.NO_OP)
    }

    fun readCurrent(): Model {
        val session = NetworkModule.session()
        val isLoggedIn = PrefsHelper.isLoggedIn && session.loginCode == PrefsHelper.loginCode
        val snCode = PrefsHelper.lastDeviceSnCode
        val startTarget = if (!snCode.isNullOrEmpty() && session.owner.isNotEmpty()) {
            WidgetStartTarget(snCode, session.owner)
        } else null
        val stateForBusy = WidgetRenderer.readState()
        val busyReason = WidgetBridge.busyReason(stateForBusy)
        val hasRecovery = startTarget != null && WidgetBridge.recoveryFor(startTarget) != null

        return resolve(
            isLoggedIn = isLoggedIn,
            sessionOwner = session.owner,
            activeOrders = ActiveOrderRepository.all(),
            lastDeviceSnCode = snCode,
            lastDeviceName = PrefsHelper.lastDeviceName,
            roomAllowed = RoomBindingPlugin.allows(ShowerController.roomFilterName()),
            occupied = !snCode.isNullOrEmpty() && PrefsHelper.occupiedFor(snCode),
            busyReason = busyReason,
            hasRecovery = hasRecovery,
            startedAtFor = PrefsHelper::getStartedAt
        )
    }

    fun resolve(
        isLoggedIn: Boolean,
        sessionOwner: String,
        activeOrders: List<ActiveOrder>,
        lastDeviceSnCode: String?,
        lastDeviceName: String,
        roomAllowed: Boolean,
        occupied: Boolean,
        busyReason: WidgetRenderer.DisabledReason?,
        hasRecovery: Boolean,
        startedAtFor: (String) -> Long = { 0L }
    ): Model {
        if (!isLoggedIn || sessionOwner.isBlank()) {
            return Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = "请先登录",
                defaultAction = Action.OpenApp
            )
        }

        if (activeOrders.size >= 2) {
            return Model(
                visualState = VisualState.ACTIVE,
                title = "多台用水中",
                subtitle = "点按查看",
                defaultAction = Action.OpenApp
            )
        }

        if (activeOrders.size == 1) {
            val order = activeOrders[0]
            val rawName = order.deviceName.ifEmpty { lastDeviceName.ifEmpty { "热水器" } }
            val shortDevice = WidgetRenderer.shortName(rawName)
            if (busyReason != null && !busyReason.isNotice && busyReason != WidgetRenderer.DisabledReason.UNKNOWN) {
                return Model(
                    visualState = VisualState.UNAVAILABLE,
                    title = "用水中",
                    subtitle = busyReason.shortText,
                    defaultAction = Action.NoOp
                )
            }
            val localStartedAt = startedAtFor(order.snCode)
            val stopTarget = ShowerOrderTarget(
                snCode = order.snCode,
                orderNo = order.orderNo,
                startedAtMs = localStartedAt,
                owner = sessionOwner
            ).takeIf { it.matches(order, localStartedAt, sessionOwner) }
            return Model(
                visualState = VisualState.ACTIVE,
                title = "用水中",
                subtitle = shortDevice,
                defaultAction = stopTarget?.let(Action::Stop) ?: Action.OpenApp
            )
        }

        val sn = lastDeviceSnCode?.takeIf { it.isNotEmpty() }
        if (sn == null || !roomAllowed) {
            return Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = "选择设备",
                defaultAction = Action.OpenApp
            )
        }

        val startTarget = WidgetStartTarget(sn, sessionOwner)
        val shortDevice = WidgetRenderer.shortName(lastDeviceName.ifEmpty { "热水器" })
        val effectiveBusy = busyReason ?: if (hasRecovery) WidgetRenderer.DisabledReason.UNKNOWN else null

        return when {
            effectiveBusy == WidgetRenderer.DisabledReason.UNKNOWN -> Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = effectiveBusy.shortText,
                defaultAction = Action.Reconcile(startTarget)
            )
            effectiveBusy != null && !effectiveBusy.isNotice -> Model(
                visualState = VisualState.UNAVAILABLE,
                title = "一键开水",
                subtitle = effectiveBusy.shortText,
                defaultAction = Action.NoOp
            )
            effectiveBusy != null && effectiveBusy.isNotice -> Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = effectiveBusy.shortText,
                defaultAction = Action.Start(startTarget)
            )
            occupied -> Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = "占用中",
                defaultAction = Action.Start(startTarget)
            )
            else -> Model(
                visualState = VisualState.INACTIVE,
                title = "一键开水",
                subtitle = shortDevice,
                defaultAction = Action.Start(startTarget)
            )
        }
    }

    /**
     * 防止磁贴陈旧显示引起的误触：点击执行的必须是用户**看到**的那个动作、
     * 那个目标。
     *
     * - 看到「请先登录 / 选择设备」（OpenApp）去点，后台刚变空闲可开阀：
     *   绝不能反手开阀扣费，只同步刷新，让用户看着新状态再点一次。
     * - 看到某台设备空闲去点，后台已切换设备 / 换账号 / 已开起水来：
     *   目标对不上，同样只同步。
     * - 看到「点此刷新」（Reconcile）去点，后台已对齐变空闲：
     *   本意只是核对，不能顺手变成开阀。
     * - 没有渲染快照（进程刚起来、还没同步过）：先同步，不执行任何动作。
     *
     * 同一动作同一目标的细微变化（失败提示消失、占用解除）不算不一致，
     * 快照只钉动作种类 + snCode + owner（关阀加 orderNo）。
     */
    fun resolveClick(rendered: RenderedSnapshot?, liveModel: Model): Action {
        if (rendered == null) return Action.NoOp
        return if (rendered == liveModel.snapshot) liveModel.defaultAction else Action.NoOp
    }

    /** API 26–28 无 subtitle 字段，合并为单行主标题 */
    fun combinedLabel(title: String, subtitle: String): String =
        if (subtitle.isBlank()) title else "$title · $subtitle"
}
