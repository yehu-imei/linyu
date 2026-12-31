package com.hualala.linyu.widget

/**
 * 小组件 / 磁贴「进行中」状态的所有权门闩（纯逻辑，可单测）。
 *
 * 以前 busy 是一个裸的 `DisabledReason?`、delegated 是一个裸 Boolean，
 * 没有所有者：先 markDelegated 再起服务、服务启动被拒时没人清，
 * 卡片永久停在「正在开启…」；旧操作的收尾也会把新操作的 busy 一并清掉。
 *
 * 现在每次操作领一个递增 token，状态只认 token：
 * - 收尾 / 看护超时 / 提示过期都只清**自己那枚 token**，动不了后来者；
 * - [Owner] 记录当前由谁负责收尾（发起方 / 前台服务 / App），
 *   委托成功才转移所有权，启动失败则所有权留在发起方手里正常收尾。
 */
internal class WidgetBusyGate {

    /** 谁负责把这条 busy 收尾。 */
    enum class Owner { CALLER, SERVICE, APP }

    data class Entry(
        val token: Long,
        val reason: WidgetRenderer.DisabledReason,
        val owner: Owner,
        /** true 表示这是一条短暂提示（失败原因），不是进行中过程。 */
        val notice: Boolean
    )

    private var nextToken = 0L
    private var entry: Entry? = null

    /** 开始一次操作，返回它的 token。后来的操作会顶掉前一条（前一条的收尾随之失效）。 */
    @Synchronized
    fun begin(reason: WidgetRenderer.DisabledReason): Long {
        val token = ++nextToken
        entry = Entry(token, reason, Owner.CALLER, notice = false)
        return token
    }

    /**
     * 互斥地开始一次操作：已有非提示（进行中）的 busy 时拒绝，返回 null，
     * 不顶掉正在跑的操作的 token。短暂提示可以被新操作顶掉。
     * 开 / 关 / 刷新 / 选用都走这里：刷新虽是只读，顶掉 token 会让
     * 正在跑的开阀收尾失效、卡片状态对不上，同样拒绝。
     */
    @Synchronized
    fun tryBegin(reason: WidgetRenderer.DisabledReason): Long? {
        val current = entry
        if (current != null && !current.notice) return null
        return begin(reason)
    }

    /**
     * 把收尾责任委托给 [owner] 并启动受托方，顺序不能反：
     * 先 transfer 再 launch——服务可能在 launch 返回前就跑完并收尾，
     * 那时所有权必须已经是它的，否则它的收尾是空操作、随后 transfer
     * 又把 busy 交给一个已经结束的服务，卡片转圈到看护超时。
     * launch 返回 false 或抛异常时把所有权转回 CALLER，
     * 调用方随即 markNotice 由自己收尾。
     */
    fun delegate(token: Long, owner: Owner, launch: () -> Boolean): Boolean {
        if (!transfer(token, owner)) return false
        val started = try {
            launch()
        } catch (_: Exception) {
            false
        }
        if (!started) transfer(token, Owner.CALLER)
        return started
    }

    @Synchronized
    fun current(): Entry? = entry

    /** 委托成功后把收尾责任转给 [owner]；token 已被顶掉时返回 false。 */
    @Synchronized
    fun transfer(token: Long, owner: Owner): Boolean {
        val e = entry ?: return false
        if (e.token != token) return false
        entry = e.copy(owner = owner)
        return true
    }

    /** 把进行中状态换成一条短暂提示（仍归同一枚 token、同一所有者收尾）。 */
    @Synchronized
    fun markNotice(token: Long, reason: WidgetRenderer.DisabledReason): Boolean {
        val e = entry ?: return false
        if (e.token != token) return false
        entry = e.copy(reason = reason, notice = true)
        return true
    }

    /**
     * [owner] 是否有权收尾这枚 token。
     * token 不存在、已被顶掉、或已委托给别人时都返回 false——
     * 调用方此时什么都不要清。
     */
    @Synchronized
    fun owns(token: Long, owner: Owner): Boolean {
        val e = entry ?: return false
        return e.token == token && e.owner == owner
    }

    /** 只清这枚 token；已被顶掉时不动当前状态，返回 false。看护超时也走这里。 */
    @Synchronized
    fun clear(token: Long): Boolean {
        if (entry?.token != token) return false
        entry = null
        return true
    }

    /**
     * 无条件清（兼容旧终局路径：App 内停止尝试结束、通知栏停止等没有 token 的收尾）。
     * 新代码应优先用 [clear] 带 token。
     */
    @Synchronized
    fun clearAny() {
        entry = null
    }
}
