package com.hualala.linyu.ui

/** Owns pending sends and resend deadlines per recipient for one login screen session. */
internal class LoginSmsRequests {
    class Request(val phone: String, private val formRevision: Long) {
        fun matches(phone: String, formRevision: Long): Boolean =
            this.phone == phone && this.formRevision == formRevision
    }

    data class Status(val pending: Boolean = false, val secondsLeft: Int = 0)

    private data class Entry(val request: Request, val deadlineMs: Long, val pending: Boolean = true)

    private val entries = mutableMapOf<String, Entry>()

    fun begin(phone: String, formRevision: Long, nowMs: Long): Request? {
        entries.values.removeAll { !it.pending && it.deadlineMs <= nowMs }
        if (entries.containsKey(phone)) return null
        val request = Request(phone, formRevision)
        entries[phone] = Entry(request, nowMs + 60_000)
        return request
    }

    fun complete(request: Request, succeeded: Boolean): Boolean {
        val entry = entries[request.phone] ?: return false
        if (entry.request !== request || !entry.pending) return false
        if (succeeded) entries[request.phone] = entry.copy(pending = false)
        else entries.remove(request.phone)
        return true
    }

    fun status(phone: String, nowMs: Long): Status {
        val entry = entries[phone] ?: return Status()
        return Status(entry.pending, CountdownDeadline.secondsLeft(entry.deadlineMs, nowMs))
    }

    /** [phone] 当前冷却的截止时刻（与 begin 的 nowMs 同一时钟），没有冷却时为 null。 */
    fun deadlineMs(phone: String): Long? = entries[phone]?.deadlineMs

    fun reset() = entries.clear()
}

/**
 * 倒计时一律按**截止时刻**算，不做 `delay(1000); count--` 的递减计数。
 *
 * 递减计数有两个毛病：一是每轮 delay 的调度误差会累积，显示的秒数
 * 越走越慢于真实时间（「显示还有时间、其实已过期」）；二是起算点容易
 * 写成「响应回来之后」，网络慢几秒，冷却/有效期就整体晚报几秒。
 * 按 deadline + 向上取整后，显示值永远是真实剩余时间的上取整，
 * 到期那一刻立刻归零。
 */
internal object CountdownDeadline {
    /** 剩余秒数（向上取整）：还剩 0.2 秒显示 1，已到期显示 0。 */
    fun secondsLeft(deadlineMs: Long, nowMs: Long): Int {
        val remainingMs = deadlineMs - nowMs
        if (remainingMs <= 0) return 0
        return ((remainingMs + 999) / 1_000).toInt()
    }

    /** 距下一次显示值变化（或到期）还有多久，tick 时睡这么久即可，不必固定睡 1 秒。 */
    fun millisUntilNextSecond(deadlineMs: Long, nowMs: Long): Long {
        val remainingMs = deadlineMs - nowMs
        if (remainingMs <= 0) return 0
        return (remainingMs - 1) % 1_000 + 1
    }
}
