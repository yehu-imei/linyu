package com.hualala.linyu.data

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BillDateParserTest {
    @Test
    fun `parses every known server bill date format`() {
        val expected = LocalDateTime.of(2026, 9, 22, 13, 14, 15, 123_000_000)

        assertEquals(expected.withNano(0), BillDateParser.parseLocalDateTime("2026-09-22 13:14:15"))
        assertEquals(expected.withNano(0), BillDateParser.parseLocalDateTime("2026-09-22T13:14:15"))
        assertEquals(expected, BillDateParser.parseLocalDateTime("2026-09-22 13:14:15.123"))
    }

    @Test
    fun `fractional seconds may have any number of digits`() {
        // 服务端小数位不保证恰好 3 位；".1" 是 100ms，不是 1ms。
        assertEquals(
            LocalDateTime.of(2026, 9, 22, 13, 14, 15, 100_000_000),
            BillDateParser.parseLocalDateTime("2026-09-22 13:14:15.1")
        )
        assertEquals(
            LocalDateTime.of(2026, 9, 22, 13, 14, 15, 120_000_000),
            BillDateParser.parseLocalDateTime("2026-09-22T13:14:15.12")
        )
        assertEquals(
            LocalDateTime.of(2026, 9, 22, 13, 14, 15, 123_456_000),
            BillDateParser.parseLocalDateTime("2026-09-22 13:14:15.123456")
        )
        // BalanceEstimator 以前是另一套 ISO 解析，认 HH:mm；统一后不能丢。
        assertEquals(
            LocalDateTime.of(2026, 9, 22, 13, 14),
            BillDateParser.parseLocalDateTime("2026-09-22T13:14")
        )
        assertEquals(
            BillDateParser.toEpochMillis("2026-09-22 13:14:15.1"),
            BalanceEstimator.billTimeMs("2026-09-22 13:14:15.1")
        )
        assertEquals(0L, BalanceEstimator.billTimeMs(null))
    }

    @Test
    fun `invalid bill date returns null and zero epoch`() {
        assertNull(BillDateParser.parseLocalDateTime("not-a-date"))
        assertNull(BillDateParser.parseLocalDateTime("2026-09-22 13:14:15."))
        assertNull(BillDateParser.parseLocalDateTime("2026-09-22"))
        assertEquals(0L, BillDateParser.toEpochMillis("2026-02-30 12:00:00"))
    }

    @Test
    fun `epoch conversion uses the supplied device zone`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val expected = LocalDateTime.of(2026, 9, 22, 13, 14, 15)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        assertEquals(expected, BillDateParser.toEpochMillis("2026-09-22 13:14:15", zone))
    }
}
