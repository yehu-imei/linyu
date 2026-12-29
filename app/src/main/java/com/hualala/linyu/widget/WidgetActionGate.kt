package com.hualala.linyu.widget

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 小组件 / 控制中心磁贴控制动作的进程内互斥门闩。
 *
 * `busy` 只是显示状态：它在渲染时摘掉按钮点击，但已经发出的广播、
 * 另一个小组件、以及控制中心磁贴都不会被它拦住。两个入口几乎同时
 * 点击时，两条协程可以都通过各自的 canStart / currentOrder 检查，
 * 然后重复下单或重复关阀结算。
 *
 * 这里用一个全局 [AtomicBoolean] 做 try-acquire：第一个动作拿到门闩，
 * 后续动作直接放弃（只重绘到当前状态）；动作结束、或委托给前台服务
 * 的动作由服务收尾时释放。全局一份与 `busy` 的全局语义一致——
 * 一次只可能有一个控制动作在跑。
 */
internal object WidgetActionGate {

    private val inFlight = AtomicBoolean(false)

    /** 尝试占用；已被占用时返回 false，调用方应放弃本次动作。 */
    fun tryAcquire(): Boolean = inFlight.compareAndSet(false, true)

    /** 释放门闩。重复释放无副作用。 */
    fun release() {
        inFlight.set(false)
    }

    internal fun isHeld(): Boolean = inFlight.get()
}
