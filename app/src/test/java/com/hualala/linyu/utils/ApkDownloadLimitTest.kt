package com.hualala.linyu.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkDownloadLimitTest {
    @Test fun `unknown expected size falls back to the hard cap`() {
        assertEquals(ApkDownloadLimit.HARD_MAX_BYTES, ApkDownloadLimit.capBytes(0))
        assertEquals(ApkDownloadLimit.HARD_MAX_BYTES, ApkDownloadLimit.capBytes(-1))
    }

    @Test fun `known size gets mirror tolerance but stays bounded`() {
        val expected = 40L * 1024 * 1024
        val cap = ApkDownloadLimit.capBytes(expected)
        assertTrue(cap > expected)
        assertTrue(cap <= expected + expected / 20)
    }

    @Test fun `absurd expected size cannot raise the hard cap`() {
        assertEquals(
            ApkDownloadLimit.HARD_MAX_BYTES,
            ApkDownloadLimit.capBytes(ApkDownloadLimit.HARD_MAX_BYTES * 4)
        )
        assertEquals(ApkDownloadLimit.HARD_MAX_BYTES, ApkDownloadLimit.capBytes(Long.MAX_VALUE))
    }
}
