package com.hualala.linyu.widget

/**
 * 小组件 / 控制中心磁贴控制动作的进程内互斥门闩。
 *
 * `busy` 只是显示状态：它在渲染时摘掉按钮点击，但已经发出的广播、
 * 另一个小组件、以及控制中心磁贴都不会被它拦住。两个入口几乎同时
 * 点击时，两条协程可以都通过各自的 canStart / currentOrder 检查，
 * 然后重复下单或重复关阀结算。
 *
 * 每次占用发一枚递增 token，只有持有者能释放：旧动作迟到的收尾、
 * 无关路径的 clearBusy 都不能把后来者的门闩误放掉。持有超过
 * [HOLD_TIMEOUT_MS] 视为持有者已丢失（委托的服务没起来、转交 App
 * 后 App 没收尾等），允许后来者接管，避免门闩永久泄漏、所有
 * 小组件动作从此被拒。全局一份与 `busy` 的全局语义一致。
 */
internal object WidgetActionGate {

    /** 持有超时：正常开/关阀远用不了这么久，超了就是收尾丢了。 */
    const val HOLD_TIMEOUT_MS = 180_000L

    private var nextToken = 0L
    private var holderToken: Long? = null
    private var acquiredAtMs = 0L

    /**
     * 尝试占用，成功返回 token、已被占用返回 null。
     * 持有者超时未释放时接管（旧 token 随之失效）。
     */
    @Synchronized
    fun tryAcquire(nowMs: Long = System.currentTimeMillis()): Long? {
        val holder = holderToken
        if (holder != null && nowMs - acquiredAtMs < HOLD_TIMEOUT_MS) return null
        val token = ++nextToken
        holderToken = token
        acquiredAtMs = nowMs
        return token
    }

    /** 只释放自己那枚 token；已被接管/释放时返回 false，什么都不动。 */
    @Synchronized
    fun release(token: Long?): Boolean {
        if (token == null || holderToken != token) return false
        holderToken = null
        acquiredAtMs = 0L
        return true
    }

    @Synchronized
    internal fun isHeld(nowMs: Long = System.currentTimeMillis()): Boolean =
        holderToken != null && nowMs - acquiredAtMs < HOLD_TIMEOUT_MS

    @Synchronized
    internal fun forceReleaseForTest() {
        holderToken = null
        acquiredAtMs = 0L
    }
}
