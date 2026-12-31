package com.hualala.linyu.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.hualala.linyu.MainActivity
import com.hualala.linyu.R
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.widget.LinYuWidgetProvider
import com.hualala.linyu.widget.QuickWaterTilePolicy
import com.hualala.linyu.widget.WidgetBridge
import com.hualala.linyu.widget.WidgetRenderer

/**
 * 控制中心（Android 快捷设置）一键开关水磁贴。
 *
 * 与桌面 1x1 小组件共用 [WidgetBridge] / [com.hualala.linyu.data.ShowerController] /
 * [WidgetBleService] 执行链，不在磁贴里维护第二套开阀或结算逻辑。
 */
class QuickWaterTileService : TileService() {

    /**
     * 最近一次渲染给用户看的动作快照。点击时与实时状态比对，
     * 不一致只同步刷新——防止看到「选择设备 / 请先登录」点下去、
     * 后台刚变空闲就直接开阀扣费。进程重启后为空，点击先同步再说。
     */
    @Volatile
    private var renderedSnapshot: QuickWaterTilePolicy.RenderedSnapshot? = null

    override fun onStartListening() {
        super.onStartListening()
        WidgetBridge.ensureInit(this)
        activeInstance = this
        syncTile()
    }

    override fun onStopListening() {
        if (activeInstance === this) activeInstance = null
        super.onStopListening()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        WidgetBridge.ensureInit(this)
        val rendered = renderedSnapshot
        val live = QuickWaterTilePolicy.readCurrent()
        val action = QuickWaterTilePolicy.resolveClick(rendered, live)

        if (action == QuickWaterTilePolicy.Action.NoOp) {
            syncTile()
            return
        }

        // 锁屏防误触：开阀涉及扣费与出水，锁屏状态下必须先解锁再执行；
        // 关阀与通知栏「结束使用」一致，允许湿手时直接关停本机进行中的订单。
        if (action is QuickWaterTilePolicy.Action.Start && isLocked) {
            unlockAndRun {
                // 解锁期间状态可能又变了：仍按点击时看到的快照校验，
                // 对不上就只同步，绝不顺手开阀。
                val refreshed = QuickWaterTilePolicy.readCurrent()
                val verified = QuickWaterTilePolicy.resolveClick(rendered, refreshed)
                if (verified is QuickWaterTilePolicy.Action.Start) {
                    dispatchAction(verified)
                } else {
                    syncTile()
                }
            }
            return
        }

        dispatchAction(action)
    }

    private fun dispatchAction(action: QuickWaterTilePolicy.Action) {
        when (action) {
            is QuickWaterTilePolicy.Action.Start -> {
                val target = action.target
                if (!target.canStart() || WidgetBridge.recoveryFor(target) != null) {
                    syncTile()
                    return
                }
                WidgetBridge.launchControlAction(
                    context = applicationContext,
                    action = LinYuWidgetProvider.ACTION_START,
                    startTarget = target
                )
            }
            is QuickWaterTilePolicy.Action.Stop -> {
                val target = action.target
                if (target.currentOrder() == null) {
                    syncTile()
                    return
                }
                WidgetBridge.launchControlAction(
                    context = applicationContext,
                    action = LinYuWidgetProvider.ACTION_STOP,
                    stopTarget = target
                )
            }
            is QuickWaterTilePolicy.Action.Reconcile -> {
                val target = action.target
                if (!target.canStart() || WidgetBridge.recoveryFor(target) == null) {
                    syncTile()
                    return
                }
                WidgetBridge.launchControlAction(
                    context = applicationContext,
                    action = LinYuWidgetProvider.ACTION_REFRESH,
                    startTarget = target
                )
            }
            QuickWaterTilePolicy.Action.OpenApp -> openMainActivityAndCollapse()
            QuickWaterTilePolicy.Action.NoOp -> syncTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainActivityAndCollapse() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_TAB, WidgetRenderer.TAB_HOME)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+（targetSdk >= 34）调用 Intent 重载会直接抛 UnsupportedOperationException
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_OPEN_APP,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            AppLogger.w("控制中心磁贴打开主界面失败：${e.message}")
        }
    }

    internal fun syncTile() {
        val tile = qsTile ?: return
        val model = QuickWaterTilePolicy.readCurrent()
        tile.state = when (model.visualState) {
            QuickWaterTilePolicy.VisualState.ACTIVE -> Tile.STATE_ACTIVE
            QuickWaterTilePolicy.VisualState.INACTIVE -> Tile.STATE_INACTIVE
            QuickWaterTilePolicy.VisualState.UNAVAILABLE -> Tile.STATE_UNAVAILABLE
        }
        val iconRes = if (model.visualState == QuickWaterTilePolicy.VisualState.ACTIVE) {
            R.drawable.ic_qs_water_active
        } else {
            R.drawable.ic_qs_water
        }
        tile.icon = Icon.createWithResource(this, iconRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.label = model.title
            tile.subtitle = model.subtitle
        } else {
            tile.label = QuickWaterTilePolicy.combinedLabel(model.title, model.subtitle)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = model.subtitle
        }
        runCatching { tile.updateTile() }
        // 快照在渲染之后更新：它代表用户接下来看到并可能点击的动作。
        renderedSnapshot = model.snapshot
    }

    companion object {
        private const val REQUEST_CODE_OPEN_APP = 9101

        @Volatile
        private var activeInstance: QuickWaterTileService? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * App、小组件或后台服务状态变化时通知控制中心磁贴同步刷新。
         * - 若用户正展开着控制中心（[activeInstance] 非空），主线程立即更新 `qsTile`，零延迟；
         * - 同时调用系统 `requestListeningState`，覆盖未绑定但缓存了磁贴状态的系统面板。
         */
        fun requestSync(context: Context) {
            val app = context.applicationContext
            val live = activeInstance
            if (live != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    live.syncTile()
                } else {
                    mainHandler.post { activeInstance?.syncTile() }
                }
            }
            runCatching {
                requestListeningState(app, ComponentName(app, QuickWaterTileService::class.java))
            }
        }

        /** Android 13+ 可选的一键请求添加磁贴入口 */
        fun requestAddTile(context: Context, onResult: (Int) -> Unit = {}) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            val sbm = context.getSystemService(StatusBarManager::class.java) ?: return
            sbm.requestAddTileService(
                ComponentName(context, QuickWaterTileService::class.java),
                context.getString(R.string.app_name),
                Icon.createWithResource(context, R.drawable.ic_qs_water),
                context.mainExecutor,
                onResult
            )
        }
    }
}
