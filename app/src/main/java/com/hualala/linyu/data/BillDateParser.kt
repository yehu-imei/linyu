package com.hualala.linyu.data

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * 账单日期的**唯一**解析入口。
 *
 * 以前有两套实现：这里认 3 种格式且毫秒必须恰好 3 位，
 * [BalanceEstimator.billTimeMs] 则是把空格换成 `T` 后走 ISO 解析（毫秒任意位）。
 * 同一条账单在两个地方一个解析得了、一个解析不了（返回 0 被当成「很久以前」），
 * 排序、余额估算、结算对账就会互相打架。服务端的小数位本来就不保证是 3 位
 * （`.1`、`.12`、`.123456` 都可能），所以这里统一成：
 *
 * `uuuu-MM-dd[ T]HH:mm[:ss][.小数秒 1~9 位]`
 *
 * 秒可省是因为 ISO 那套本来就认 `HH:mm`，统一时不能把已有可解析的格式弄丢。
 * 日期本身仍走 STRICT 校验，`2026-02-30` 这种不存在的日期照样解析失败。
 */
object BillDateParser {
    fun defaultZoneId(): ZoneId = ZoneId.systemDefault()

    private val baseFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT)

    private val pattern = Regex(
        """^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})(?::(\d{2}))?(?:\.(\d{1,9}))?$"""
    )

    fun parseLocalDateTime(value: String): LocalDateTime? {
        val match = pattern.matchEntire(value.trim()) ?: return null
        val (date, hourMinute, second, fraction) = match.destructured
        val base = runCatching {
            LocalDateTime.parse(
                "${date}T$hourMinute:${second.ifEmpty { "00" }}",
                baseFormatter
            )
        }.getOrNull() ?: return null
        if (fraction.isEmpty()) return base
        // 小数秒按十进制位对齐到纳秒：".1" 是 100ms，不是 1ms。
        val nanos = fraction.padEnd(9, '0').toInt()
        return base.withNano(nanos)
    }

    fun toEpochMillis(value: String, zoneId: ZoneId = ZoneId.systemDefault()): Long =
        parseLocalDateTime(value)?.atZone(zoneId)?.toInstant()?.toEpochMilli() ?: 0L
}
