package com.hualala.linyu.data

import com.hualala.linyu.utils.AppLogger

/**
 * 蓝牙操作的**仲裁器**（进程内单例）。
 *
 * ## 解决什么问题
 *
 * 同一个 App 进程里有两条入口都会操作蓝牙水表：
 * - App 界面（`MainViewModel.startBleShower` / `stopBleShower`）
 * - 桌面小组件的服务（`WidgetBleService`）
 *
 * 两者都会 `connectGatt` 到同一台设备。同一时刻两边一起连，会互相抢连接——
 * 表现为「一边操作成功、另一边超时失败」，甚至阀开了却连不上导致关不掉。
 *
 * ## 怎么用
 *
 * 任何要走 BLE 的流程，进入前 [begin]、退出时 [end]（放 `finally`）：
 *
 * ```kotlin
 * val token = BleArbiter.begin(snCode, "app") ?: run { 提示"正在处理中"; return }
 * try { ... } finally { BleArbiter.end(token) }
 * ```
 *
 * [begin] 返回的令牌带**代次**：占用超时被后来者接管后，先到者手里的旧令牌
 * 与当前持有代次不一致，它的 [end] 就不会误放后来者的锁。只比 snCode 是不够的——
 * 同一台设备上 A 超时、B 接管、A 迟到结束时，snCode 完全相同。
 *
 * ## App 是否活着
 *
 * [appAlive] 由 `MainViewModel` 维护。小组件服务据此判断「App 是不是正握着一条连接」：
 * 若 App 活着且会话还在，关阀就该转交 App 去做（用它的连接），而不是另起一条。
 *
 * ⚠️ 刻意用内存变量而不是 Prefs——服务和 Activity 本就在同一进程（见 `ShowerWatchService`
 * 的说明），没有跨进程需求；跨进程反而要处理文件锁，得不偿失。
 * 时间戳兜底是为了防止某条流程异常退出后永久占着不放。
 */
object BleArbiter {

    /** 占用超时（毫秒）。超过这个时间视为上一次操作已失效，允许后来者接管 */
    private const val TIMEOUT_MS = 120_000L

    /** App 的 MainViewModel 是否存活（只说明界面进程在，不代表握着连接） */
    @Volatile
    var appAlive: Boolean = false

    /**
     * App 当前正握着的、已就绪（ready）的 BLE 连接对应的 snCode；没有则为 null。
     *
     * 探活闸门只认这个：以前用 [appAlive] 拦探活，而 ViewModel 切后台也存活，
     * 于是 App 开阀后切后台、或小组件开阀时 App 恰好在后台，自动关停探活
     * 永远跑不起来。真正需要避开的只是「App 正握着这台设备的 ready 连接」
     * 这一种情况，其余时候探活照常走 [begin] 令牌互斥即可。
     */
    @Volatile
    private var appReadySnCode: String? = null

    /** App 的连接就绪时登记（开阀成功 / 恢复用水 / 未确认保留连接）。 */
    fun markAppConnectionReady(snCode: String) {
        if (snCode.isNotBlank()) appReadySnCode = snCode
    }

    /** App 释放连接时注销；传 snCode 时只注销自己那台，防误清后来者。 */
    fun clearAppConnection(snCode: String? = null) {
        if (snCode == null || appReadySnCode == snCode) appReadySnCode = null
    }

    /** App 是否正握着这台设备的 ready 连接（探活应跳过、别抢）。 */
    fun appHoldsReadyConnection(snCode: String): Boolean =
        snCode.isNotBlank() && appReadySnCode == snCode

    private var holder: String? = null
    private var holderTag: String = ""
    private var since: Long = 0L

    /** 持有代次：每次成功占用递增，令牌与它比对后才允许释放 */
    private var generation: Long = 0L

    /** 一次成功占用的凭证。只能由 [begin] 产生，[end] 时原样交回。 */
    class Token internal constructor(
        internal val generation: Long,
        val snCode: String
    )

    /**
     * 申请占用某台设备的蓝牙通道。
     *
     * @param snCode 设备标识
     * @param owner  占用方（`"app"` / `"widget"`），只用于日志
     * @return 占用令牌 = 拿到，可以继续；null = 已被别人占着，应放弃本次操作
     */
    @Synchronized
    fun begin(snCode: String, owner: String): Token? {
        val now = System.currentTimeMillis()
        val h = holder
        if (h != null && now - since < TIMEOUT_MS) {
            AppLogger.w("蓝牙操作被拒：$h 正被 $holderTag 占用，本次 $owner 请求 $snCode")
            return null
        }
        if (h != null) {
            AppLogger.w("蓝牙占用已超时（$h / $holderTag），由 $owner 接管 $snCode")
        }
        holder = snCode
        holderTag = owner
        since = now
        generation++
        return Token(generation, snCode)
    }

    /**
     * 释放占用。**只认令牌代次**：自己超时被接管后迟到调用这里，
     * 代次对不上就什么都不做，不会误放接管者的锁。
     */
    @Synchronized
    fun end(token: Token?) {
        if (token != null && token.generation == generation && holder == token.snCode) {
            holder = null
            holderTag = ""
            since = 0L
        }
    }

    /** 当前是否有人占着（未超时）；返回被占的设备 snCode */
    @Synchronized
    fun busySnCode(): String? =
        holder?.takeIf { System.currentTimeMillis() - since < TIMEOUT_MS }
}
