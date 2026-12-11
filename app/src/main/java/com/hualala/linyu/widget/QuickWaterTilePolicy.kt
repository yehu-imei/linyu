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
    )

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
     * 防止磁贴陈旧显示引起的反向误触：
     * - 用户看到高亮（使用中）去点击，本意是关水或查看多单；若后台刚自动结单变回空闲，绝不能反手新开一单。
     * - 用户看到灰暗（空闲）去点击，本意是开水或选设备；若其他入口刚开起水来，绝不能反手把刚开的水关掉。
     */
    fun resolveClick(observedActive: Boolean?, liveModel: Model): Action {
        val action = liveModel.defaultAction
        if (observedActive == null) return action
        return if (observedActive) {
            when (action) {
                is Action.Start, is Action.Reconcile -> Action.NoOp
                else -> action
            }
        } else {
            when (action) {
                is Action.Stop -> Action.NoOp
                else -> action
            }
        }
    }

    /** API 26–28 无 subtitle 字段，合并为单行主标题 */
    fun combinedLabel(title: String, subtitle: String): String =
        if (subtitle.isBlank()) title else "$title · $subtitle"
}
