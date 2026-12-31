package com.hualala.linyu.data

import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/**
 * A local estimate baseline. Amount and timestamp are written as a single value.
 *
 * 估算的前提是「填写时刻之后的消费都在账单列表里」，但调用方只加载
 * 当月 + 前两个月的账单（见 MainViewModel.loadBills）。基线一旦早于这个
 * 覆盖窗口，窗口之前、基线之后的消费就永远减不掉，估算值只会虚高，
 * 而且越放越离谱。所以超窗直接失效（返回 null，界面显示「—」并提示重填），
 * 不拿一个明知偏大的数字糊弄人。
 */
internal data class ManualBalance(val amount: String, val enteredAt: Long) {
    fun encode(): String = "$enteredAt|$amount"

    /** 基线是否已落在账单覆盖窗口之外（此时估算必然虚高）。 */
    fun isOutsideCoverage(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean = enteredAt < coverageStartMs(nowMs, zoneId)

    /**
     * 初始余额 − 填写时刻之后的消费；基线超窗时返回 null 表示已失效，
     * 需要用户按当前余额重新填写。
     */
    fun estimate(
        entries: List<Pair<Long, Double>>,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Double? {
        if (isOutsideCoverage(nowMs, zoneId)) return null
        return amount.toDouble() - entries.filter { it.first > enteredAt }.sumOf { it.second }
    }

    companion object {
        /** 调用方加载账单的月份数：当月 + 前两个月。改加载范围时这里要同步。 */
        const val COVERAGE_MONTHS = 3L

        /** 覆盖窗口起点：[COVERAGE_MONTHS] 个月窗口里最早那个月的 1 号 0 点。 */
        fun coverageStartMs(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long =
            YearMonth.from(Instant.ofEpochMilli(nowMs).atZone(zoneId))
                .minusMonths(COVERAGE_MONTHS - 1)
                .atDay(1)
                .atStartOfDay(zoneId)
                .toInstant()
                .toEpochMilli()

        fun key(owner: String): String? = owner.takeIf { value ->
            val parts = value.split(':')
            parts.size == 3 && parts.all { it.isNotBlank() && it != "0" }
        }?.let { "manualBalance.v2.$it" }

        fun create(amount: String, enteredAt: Long): ManualBalance? {
            val text = amount.trim()
            return if (enteredAt > 0 && text.toDoubleOrNull()?.isFinite() == true) ManualBalance(text, enteredAt)
            else null
        }

        fun decode(value: String): ManualBalance? {
            val parts = value.split('|', limit = 2)
            val time = parts.first().toLongOrNull() ?: return null
            return create(parts.getOrNull(1) ?: return null, time)
        }
    }
}
