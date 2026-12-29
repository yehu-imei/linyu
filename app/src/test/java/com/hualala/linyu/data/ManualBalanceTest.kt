package com.hualala.linyu.data

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualBalanceTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ms(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test fun `stored baselines are isolated by user project and account`() {
        val a = ManualBalance.key("1:2:3")!!
        val b = ManualBalance.key("9:2:3")!!
        val baseline = ManualBalance.create("20.10", 10)!!
        val stored = mutableMapOf("manualBalance" to "99", a to baseline.encode())
        assertNull(stored[b])
        stored[b] = ManualBalance.create("0", 20)!!.encode()
        assertEquals(baseline, ManualBalance.decode(stored.getValue(a)))
        assertNotEquals(a, ManualBalance.key("1:4:3"))
        assertNotEquals(a, ManualBalance.key("1:2:4"))
        assertNull(ManualBalance.key("1::3"))
        assertNull(ManualBalance.key("1:0:3"))
    }

    @Test fun `invalid values are unknown and only later entries are charged`() {
        for (value in listOf("9|NaN", "9|Infinity", "bad|20", "0|20", "9|")) {
            assertNull(ManualBalance.decode(value))
        }
        val enteredAt = ms(2026, 11, 1, 12)
        val balance = ManualBalance.decode("$enteredAt|20.10")!!
        val entries = listOf(
            (enteredAt - 1) to 1.0,
            enteredAt to 2.0,
            (enteredAt + 1) to 1.9
        )
        assertEquals(18.20, balance.estimate(entries, ms(2026, 11, 15), zone)!!, 0.00001)
    }

    @Test fun `baseline older than the loaded bill window expires instead of overestimating`() {
        // 调用方只加载当月 + 前两个月：2026-11 时覆盖起点是 2026-09-01。
        val now = ms(2026, 11, 15, 12)
        assertEquals(ms(2026, 9, 1), ManualBalance.coverageStartMs(now, zone))

        val atWindowStart = ManualBalance.create("20.00", ms(2026, 9, 1))!!
        assertFalse(atWindowStart.isOutsideCoverage(now, zone))
        assertEquals(20.00, atWindowStart.estimate(emptyList(), now, zone)!!, 0.00001)

        // 基线在窗口之前：窗口外的消费永远减不掉，估算必然虚高，必须失效。
        val stale = ManualBalance.create("20.00", ms(2026, 8, 31, 23, 59))!!
        assertTrue(stale.isOutsideCoverage(now, zone))
        assertNull(stale.estimate(listOf(ms(2026, 11, 1) to 1.0), now, zone))
    }
}
