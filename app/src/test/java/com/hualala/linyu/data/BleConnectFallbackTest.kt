package com.hualala.linyu.data

import com.hualala.linyu.ble.BleConnectResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BleConnectFallbackTest {

    @Test
    fun `single candidate uses full 15s timeout`() = runBlocking {
        val calls = mutableListOf<Pair<String, Long>>()
        val candidate = MacFormat.BleConnectCandidate("C47F0EDDD7C0", MacFormat.BleConnectSource.LEDGER)

        val res = BleShowerController.connectWithCandidates(
            candidates = listOf(candidate),
            connectAttempt = { c, timeout ->
                calls += c.mac to timeout
                BleConnectResult.Ready
            }
        )

        assertEquals(
            BleShowerController.CandidateConnectResult.Ready("C47F0EDDD7C0", MacFormat.BleConnectSource.LEDGER),
            res
        )
        assertEquals(listOf("C47F0EDDD7C0" to 15_000L), calls)
    }

    @Test
    fun `dual candidate falls back after retryable timeout with settle delay`() = runBlocking {
        val calls = mutableListOf<Pair<String, Long>>()
        val delays = mutableListOf<Long>()
        val candidates = listOf(
            MacFormat.BleConnectCandidate("001583C05A61", MacFormat.BleConnectSource.LEDGER),
            MacFormat.BleConnectCandidate("C01583C05A61", MacFormat.BleConnectSource.DERIVED)
        )

        val res = BleShowerController.connectWithCandidates(
            candidates = candidates,
            connectAttempt = { c, timeout ->
                calls += c.mac to timeout
                if (c.mac == "001583C05A61") {
                    BleConnectResult.Failed("连接超时，请靠近设备后重试", retryableAddress = true)
                } else {
                    BleConnectResult.Ready
                }
            },
            betweenAttemptsDelay = { delays += it }
        )

        assertEquals(
            BleShowerController.CandidateConnectResult.Ready("C01583C05A61", MacFormat.BleConnectSource.DERIVED),
            res
        )
        assertEquals(listOf("001583C05A61" to 8_000L, "C01583C05A61" to 10_000L), calls)
        assertEquals(listOf(250L), delays)
    }

    @Test
    fun `NoService stops immediately without trying second candidate`() = runBlocking {
        val calls = mutableListOf<String>()
        val candidates = listOf(
            MacFormat.BleConnectCandidate("001583C05A61", MacFormat.BleConnectSource.LEDGER),
            MacFormat.BleConnectCandidate("C01583C05A61", MacFormat.BleConnectSource.DERIVED)
        )

        val res = BleShowerController.connectWithCandidates(
            candidates = candidates,
            connectAttempt = { c, _ ->
                calls += c.mac
                BleConnectResult.NoService
            }
        )

        assertEquals(BleShowerController.CandidateConnectResult.NoService, res)
        assertEquals(listOf("001583C05A61"), calls)
    }

    @Test
    fun `non-retryable local failure stops immediately without trying second candidate`() = runBlocking {
        val calls = mutableListOf<String>()
        val candidates = listOf(
            MacFormat.BleConnectCandidate("001583C05A61", MacFormat.BleConnectSource.LEDGER),
            MacFormat.BleConnectCandidate("C01583C05A61", MacFormat.BleConnectSource.DERIVED)
        )

        val res = BleShowerController.connectWithCandidates(
            candidates = candidates,
            connectAttempt = { c, _ ->
                calls += c.mac
                BleConnectResult.Failed("蓝牙未开启", retryableAddress = false)
            }
        )

        assertTrue(res is BleShowerController.CandidateConnectResult.Failed)
        assertEquals("蓝牙未开启", (res as BleShowerController.CandidateConnectResult.Failed).reason)
        assertEquals(listOf("001583C05A61"), calls)
    }
}
