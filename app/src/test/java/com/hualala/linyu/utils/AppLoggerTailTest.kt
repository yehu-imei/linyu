package com.hualala.linyu.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppLoggerTailTest {
    private fun tempLog(content: String): File =
        File.createTempFile("linyu_tail_test_", ".txt").apply { writeText(content) }

    @Test fun `readTailLines returns only the last lines of a large file`() {
        val content = (1..5000).joinToString("\n", postfix = "\n") { "line-$it" }
        val file = tempLog(content)
        try {
            assertEquals((4991..5000).map { "line-$it" }, AppLogger.readTailLines(file, 10))
        } finally {
            file.delete()
        }
    }

    @Test fun `readTailLines expands past trailing noise lines`() {
        // 尾部全是会被清洗掉的噪声行时，要继续往前读而不是少给
        val noise = (1..20000).joinToString("\n", postfix = "\n") { "req: noise-$it" }
        val file = tempLog("keep-1\nkeep-2\nkeep-3\n" + noise)
        try {
            assertEquals(listOf("keep-1", "keep-2", "keep-3"), AppLogger.readTailLines(file, 3))
        } finally {
            file.delete()
        }
    }

    @Test fun `readTailLines handles missing trailing newline and empty file`() {
        val file = tempLog("a\nb\nc")
        val empty = tempLog("")
        try {
            assertEquals(listOf("b", "c"), AppLogger.readTailLines(file, 2))
            assertTrue(AppLogger.readTailLines(empty, 5).isEmpty())
            assertTrue(AppLogger.readTailLines(file, 0).isEmpty())
        } finally {
            file.delete()
            empty.delete()
        }
    }

    @Test fun `recentLogs matches tailLines for viewer and export parity`() {
        val file = tempLog("01-01 00:00:01.000 [I] first\nreq: legacy-noise\n01-01 00:00:02.000 [I] second\n")
        val previous = AppLogger.logFile()
        AppLogger.setLogFileForTest(file)
        try {
            assertEquals(AppLogger.tailLines(500), AppLogger.recentLogs(500))
            assertEquals(
                listOf("01-01 00:00:01.000 [I] first", "01-01 00:00:02.000 [I] second"),
                AppLogger.recentLogs(500)
            )
            assertEquals(listOf("01-01 00:00:02.000 [I] second"), AppLogger.recentLogs(1))
            assertTrue(AppLogger.recentLogs(0).isEmpty())
        } finally {
            AppLogger.setLogFileForTest(previous)
            file.delete()
        }
    }
}
