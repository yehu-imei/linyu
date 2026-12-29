package com.hualala.linyu.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志脱敏的回归测试。
 *
 * `AppLogger.mask` 是「导出日志不泄密」的**唯一**防线（`NetworkModule` 的
 * Release 拦截器会把响应体前 400 字符原样送进来），所以它的边界必须锁死：
 *
 * 1. 验证码（`QzxyService` 用通用字段名 `code` 传）必须被遮
 * 2. `snCode` / `useCode` 这类**含 Code 但不该遮**的，不能被误伤——
 *    设备序列号是排查结算问题时唯一能把日志和账单对上的线索
 * 3. 账号标识、手机号按既有规则处理
 */
class AppLoggerMaskingTest {

    /**
     * 走真实写入路径（`write()` → `mask()` → 内存缓冲），而不是直接调 private 的 mask。
     * 不 `init(context)`：`logFile` 为 null 时 `appendToFile` 会直接返回，
     * 内存缓冲照常工作，单测里不需要文件系统。
     */
    private fun masked(msg: String): String {
        AppLogger.clear()
        AppLogger.i(msg)
        return AppLogger.getLogs().last()
    }

    @Test
    fun `sms code field is masked`() {
        val line = masked("resp: {\"code\":\"481920\"}")
        assertTrue(line.contains("code=***"))
        assertFalse(line.contains("481920"))
    }

    @Test
    fun `sms code in form body is masked`() {
        val line = masked("req: telephone=19112342082&code=481920&typeId=3")
        assertTrue(line.contains("code=***"))
        assertFalse(line.contains("481920"))
    }

    @Test
    fun `device serial is NOT masked`() {
        val line = masked("open valve snCode=AABBCCDDEEFF")
        assertTrue(line.contains("AABBCCDDEEFF"))
    }

    @Test
    fun `order number is NOT masked`() {
        val line = masked("settle orderNo=13200000000000000000")
        assertTrue(line.contains("13200000000000000000"))
    }

    @Test
    fun `use code IS masked because it can open a valve`() {
        val line = masked("{\"useCode\":\"87654321\"}")
        assertTrue(line.contains("useCode=***"))
        assertFalse(line.contains("87654321"))
    }

    @Test
    fun `account identifiers are masked`() {
        val line = masked("{\"userId\":991234,\"accountId\":556677}")
        assertFalse(line.contains("991234"))
        assertFalse(line.contains("556677"))
    }

    @Test
    fun `password and loginCode are masked`() {
        val line = masked("{\"password\":\"abc123\",\"loginCode\":\"xy7788\"}")
        assertFalse(line.contains("abc123"))
        assertFalse(line.contains("xy7788"))
    }

    /**
     * 手机号出现在 `telephone=` 之类**字段名**后面时，整值替换成 `***`——
     * 字段级规则优先于号码级规则，这是对的：既然知道它是手机号字段，
     * 就没必要再留前 3 后 4。
     */
    @Test
    fun `phone inside a known field is fully masked`() {
        val line = masked("telephone=19112342082")
        assertTrue(line.contains("telephone=***"))
        assertFalse(line.contains("19112342082"))
    }

    /** 裸手机号（不在已知字段名后）才走「保留前 3 后 4」 */
    @Test
    fun `bare phone keeps first three and last four`() {
        val line = masked("用户手机号 19112342082 已登录")
        assertTrue(line.contains("191****2082"))
        assertFalse(line.contains("19112342082"))
    }

    @Test
    fun `student identity and coordinates are masked without hiding deviceName or errorCode`() {
        val line = masked(
            """{"studentNumber":"202410101080040","studentName":"张三","name":"张三","idCardNumber":"202410101080040","coordinates":"119.64,29.06","deviceName":"热水表-320房","errorCode":306}"""
        )
        assertFalse(line.contains("202410101080040"))
        assertFalse(line.contains("张三"))
        // 经纬度必须分别断言：只断言整串 "119.64,29.06" 不存在的话，
        // 只遮经度、纬度原样保留的旧实现也能蒙混过关。
        assertFalse(line.contains("119.64"))
        assertFalse(line.contains("29.06"))
        assertTrue(line.contains("热水表-320房"))
        assertTrue(line.contains("306"))
    }

    @Test
    fun `comma inside a form value does not leak the second half`() {
        val line = masked("coordinates=119.64,29.06&project=4375")
        assertTrue(line.contains("coordinates=***"))
        assertFalse(line.contains("119.64"))
        assertFalse(line.contains("29.06"))
        assertTrue(line.contains("project=4375"))
    }

    @Test
    fun `space inside a quoted or plain name does not leak the second half`() {
        val quoted = masked("""{"studentName":"John Smith","errorCode":306}""")
        assertFalse(quoted.contains("John"))
        assertFalse(quoted.contains("Smith"))
        assertTrue(quoted.contains("306"))

        val plain = masked("studentName=John Smith project=4375")
        assertFalse(plain.contains("John"))
        assertFalse(plain.contains("Smith"))
        assertTrue(plain.contains("project=4375"))
    }

    @Test
    fun `unclosed quote masks to end of line instead of leaking`() {
        // Truncated response bodies leave the closing quote off; the
        // whole value must still be masked, not left in the export.
        val truncated = masked("{\"password\":\"hunter2secret")
        assertTrue(truncated.contains("password=***"))
        assertFalse(truncated.contains("hunter2secret"))

        val single = masked("token='abc123secret")
        assertTrue(single.contains("token=***"))
        assertFalse(single.contains("abc123secret"))

        // Masking stops at the newline so following log lines survive.
        val twoLines = masked("{\"password\":\"hunter2secret\nerrorCode=306 next line")
        assertFalse(twoLines.contains("hunter2secret"))
        assertTrue(twoLines.contains("errorCode=306"))
    }

    @Test
    fun `comma between json fields is a separator not part of the value`() {
        val line = masked("""{"userId":991234,"errorCode":306}""")
        assertFalse(line.contains("991234"))
        assertTrue(line.contains("errorCode"))
        assertTrue(line.contains("306"))
    }

    @Test
    fun `http summary errorCode is preserved while sms code stays masked`() {
        val waiting = masked("HTTP 200 POST /order/tcpDevice/query/downRateResult (128ms) project=4375 errorCode=1")
        assertTrue(waiting.contains("errorCode=1"))

        val occupied = masked("HTTP 200 POST /order/tcpDevice/query/rateOrder/using (176ms) project=4375 [errorCode=307 msg=设备正在使用中]")
        assertTrue(occupied.contains("errorCode=307"))
        assertTrue(occupied.contains("设备正在使用中"))
    }

    @Test
    fun `async file write flushes before tailLines and crash write persists synchronously`() {
        val tempFile = java.io.File.createTempFile("linyu_logger_test_", ".txt")
        try {
            AppLogger.setLogFileForTest(tempFile)
            AppLogger.clear()
            for (idx in 1..20) {
                AppLogger.i("异步写入第${idx}条 snCode=AABBCC$idx")
            }
            val exported = AppLogger.tailLines(50)
            org.junit.Assert.assertEquals(20, exported.size)
            assertTrue(exported.last().contains("异步写入第20条 snCode=AABBCC20"))

            AppLogger.writeSyncForCrash("模拟崩溃写入", IllegalStateException("boom-check"))
            val rawDisk = tempFile.readText()
            assertTrue(rawDisk.contains("模拟崩溃写入"))
            assertTrue(rawDisk.contains("boom-check"))
        } finally {
            AppLogger.clear()
            AppLogger.setLogFileForTest(null)
            tempFile.delete()
        }
    }

    @Test
    fun `truncateKeepTail aligns to newline without breaking utf8 multibyte characters`() {
        val tempFile = java.io.File.createTempFile("linyu_truncate_test_", ".txt")
        try {
            val content = (1..60).joinToString("\n", postfix = "\n") { idx ->
                "12-01 18:00:00.000 [I] 🚿 龙川北苑-3号楼南-3层-320 第${idx}次开关水记录正常"
            }
            tempFile.writeText(content, Charsets.UTF_8)
            AppLogger.truncateKeepTail(tempFile, 512)
            val kept = tempFile.readText(Charsets.UTF_8)
            assertFalse(kept.contains('\uFFFD'))
            assertTrue(kept.startsWith("12-01 18:00:00.000 [I]"))
            assertTrue(kept.trimEnd().endsWith("第60次开关水记录正常"))
        } finally {
            tempFile.delete()
        }
    }
}
