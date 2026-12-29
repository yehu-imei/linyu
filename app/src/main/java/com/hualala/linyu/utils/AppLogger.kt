package com.hualala.linyu.utils

import android.content.Context
import android.util.Log
import com.hualala.linyu.data.InstalledPlugins
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 应用内日志记录器。
 *
 * 解决"没电脑/没 adb 就看不了日志"的问题：
 * - 内存环形缓冲：保留最新 [MAX_MEMORY_LOGS] 条，供界面实时查看
 * - 文件滚动：后台单线程异步写入本地文件，超过 [MAX_FILE_SIZE] 自动按行边界截断，避免阻塞主线程与蓝牙回调
 * - 自动脱敏：手机号 / password / loginCode / secret 等在写入前打码
 *
 * 全局崩溃堆栈由 [installCrashHandler] 捕获后走同步刷盘写入，确保进程退出前不丢堆栈。
 */
object AppLogger {

    private const val TAG = "LinYu"
    private const val MAX_MEMORY_LOGS = 300
    internal const val MAX_FILE_SIZE = 2 * 1024 * 1024L // 2MB
    private const val LOG_FILE_NAME = "linyu_log.txt"

    private val memoryLogs = ArrayDeque<String>()
    private val timeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val fileLock = Any()

    @Volatile private var ioThread: Thread? = null
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "linyu-applog-io").apply {
            isDaemon = true
            ioThread = this
        }
    }

    @Volatile private var logFile: File? = null
    @Volatile private var ready = false

    fun init(context: Context) {
        if (ready) return
        logFile = File(context.filesDir, LOG_FILE_NAME)
        ready = true
        i("AppLogger 初始化完成")
    }

    internal fun setLogFileForTest(file: File?) {
        flush()
        logFile = file
    }

    internal fun flush(timeoutMs: Long = 2_000L) {
        if (Thread.currentThread() === ioThread) return
        runCatching {
            ioExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun d(msg: String) = write("D", msg)
    fun i(msg: String) = write("I", msg)
    fun w(msg: String) = write("W", msg)

    private fun formatThrowable(tr: Throwable): String =
        runCatching { Log.getStackTraceString(tr) }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: tr.stackTraceToString()

    fun e(msg: String, tr: Throwable? = null) {
        val full = if (tr != null) "$msg\n${formatThrowable(tr)}" else msg
        write("E", full)
    }

    internal fun writeSyncForCrash(msg: String, tr: Throwable? = null) {
        val full = if (tr != null) "$msg\n${formatThrowable(tr)}" else msg
        write("E", full, syncDisk = true)
    }

    private fun write(level: String, msg: String, syncDisk: Boolean = false) {
        if (!InstalledPlugins.canRecordRuntimeLogs()) return
        val line = "${LocalDateTime.now().format(timeFmt)} [$level] ${mask(msg)}"
        synchronized(memoryLogs) {
            memoryLogs.addLast(line)
            while (memoryLogs.size > MAX_MEMORY_LOGS) memoryLogs.removeFirst()
        }
        // 同步打到 logcat（方便有 adb 时看）
        runCatching { Log.println(Log.INFO, TAG, line) }
        if (logFile == null) return
        if (syncDisk) {
            flush(500L)
            appendToFile(line)
        } else {
            ioExecutor.execute { appendToFile(line) }
        }
    }

    private fun appendToFile(line: String, maxFileSize: Long = MAX_FILE_SIZE) {
        val f = logFile ?: return
        synchronized(fileLock) {
            runCatching {
                if (f.exists() && f.length() > maxFileSize) {
                    // 截断和追加共用一把锁，并按换行边界截取尾部字节，避免一次性分配数 MB 字符串或切断 UTF-8 多字节字符。
                    truncateKeepTail(f, (maxFileSize / 2).toInt().coerceAtLeast(1024))
                }
                f.appendText(line + "\n")
            }
        }
    }

    internal fun truncateKeepTail(f: File, keepBytes: Int) {
        val len = f.length()
        if (len <= keepBytes || keepBytes <= 0) return
        val buf = ByteArray(keepBytes)
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(len - keepBytes)
            raf.readFully(buf)
        }
        val firstNewline = buf.indexOf('\n'.code.toByte())
        val start = if (firstNewline in 0 until buf.lastIndex) firstNewline + 1 else 0
        f.outputStream().use { out ->
            out.write(buf, start, buf.size - start)
        }
    }

    /** 敏感信息脱敏，兼容 form（k=v&）与 JSON（"k":"v"）两种格式 */
    private fun mask(s: String): String {
        var r = s
        // 手机号：保留前 3 后 4
        //
        // ⚠️ 前后必须加**数字边界**（`(?<!\d)` / `(?!\d)`）。少了它，任何
        // 「13 开头、后面还有数字」的长串都会被截走 11 位——最典型的就是订单号：
        // `13200000000000000000`（20 位）会被打成 `132****0000000000000`。
        // 那不是脱敏，是把日志里唯一能把订单和账单对上的线索毁掉了：
        // 实测排查结算问题时，日志里的 orderNo 和账单里的 orderNo 因此没法比对。
        r = r.replace(Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")) { m ->
            m.value.take(3) + "****" + m.value.takeLast(4)
        }
        // 敏感字段的值 → ***
        //
        // ⚠️ `code` 前面**必须**加 `(?<![A-Za-z])`。
        //    `QzxyService` 用通用字段名 `code` 传短信验证码（getVerificationCode /
        //    registerAndLogin / updatePhone / forgetPassword 四处），这个词太通用，
        //    不加边界的话 `snCode` / `useCode` 里的 "Code" 也会被吃掉——
        //    设备序列号是排查结算问题时**唯一**能把日志和账单对上的线索，
        //    打码掉等于自断一臂。
        //
        // `useCode`（使用码）单独列出：它是能在物理键盘上开阀的凭证，属于该保护的。
        // `userId` / `accountId` / `studentName` / `name` / `studentNumber` / `idCardNumber` / `coordinates`
        // 等个人身份与位置字段一律打码；`name` 与 `code` 前加 `(?<![A-Za-z])`，避免误伤 `deviceName` / `snCode` / `errorCode`。
        //
        // ⚠️ 值部分不能只匹配到第一个逗号/空格为止。旧写法 `[^\"'&\\s,}]+` 遇到
        // `"coordinates":"119.64,29.06"` 只吃掉经度，纬度 `29.06` 原样留在导出日志里；
        // 带空格的姓名同理只遮一半。所以分三种情况吃完整值：
        // 1. 带引号（JSON）：整段引号内容（含逗号/空格/转义）一次吃完；
        //    闭合引号可有可无——响应体被截断时引号未闭合，以前整段匹配
        //    失败、敏感值原样泄漏。现在未闭合就吃到行尾，宁可多遮；
        // 2. 无引号（form / 纯文本）：逗号或空格后的续段也算值的一部分
        //    （如 `coordinates=119.64,29.06&...`、`studentName=John Smith ...`），
        //    但续段若是下一个 `key=` / `key:` 赋值就停下，避免把 `project=` /
        //    `errorCode=` 这类排查线索一起吞掉；续段只认空格/制表符、不跨行，
        //    免得把后面几行的堆栈也遮掉。
        r = r.replace(
            Regex(
                "(?i)(password|oldPassword|loginCode|secret|telPhone|telephone|newTelephone|smsCode|useCode" +
                    "|userId|accountId|signature|token|authorization|studentName|realName|studentNumber" +
                    "|idCardNumber|cardNumber|coordinates|(?<![A-Za-z])name|(?<![A-Za-z])code)" +
                    "[\"']?\\s*[:=]\\s*(?:\"(?:\\\\[^\n]|[^\"\\\\\n])*\"?|'(?:\\\\[^\n]|[^'\\\\\n])*'?|" +
                    "[^\"'&\\s,}]+(?:(?:,[ \\t]*|[ \\t]+)" +
                    "(?![\\[(]?[A-Za-z_][A-Za-z0-9_]*[ \\t]*[:=])[^\"'&\\s,}]+)*)"
            )
        ) { m -> "${m.groupValues[1]}=***" }
        return r
    }

    /** 取内存中的日志（供界面显示） */
    fun getLogs(): List<String> = synchronized(memoryLogs) { memoryLogs.toList() }

    /** 导出用的日志文件 */
    fun logFile(): File? = logFile

    /**
     * 文件日志的总行数。
     *
     * 界面显示的是**内存缓冲**（上限 [MAX_MEMORY_LOGS] 条、只含本次运行），
     * 而文件是**累积**的（上限 [MAX_FILE_SIZE]）。两者数量差很多是正常的，
     * 但界面上没有任何说明，很容易让人以为「导出带上了别人的日志」。
     * 所以这个数字要显示在界面上，把差异摆明。
     */
    fun fileLineCount(): Int {
        flush()
        val f = logFile ?: return 0
        return synchronized(fileLock) {
            runCatching { f.readLines().size }.getOrDefault(0)
        }
    }

    /**
     * 读文件**末尾** [maxLines] 行——导出优先用这个。
     *
     * ⚠️ 为什么不直接导出整个文件：文件上限 2MB，实测累积几天就有
     * **1.4 万行**，而排查问题基本只看最后几百行。整份导出既慢、又难读，
     * 分享给别人也显得没重点。
     *
     * 读不出来时返回空列表（调用方回退到 [getLogs]）。
     */
    private val legacyNoiseLine = Regex("^\\s*(req|resp):|^\\s*at\\s+[A-Za-z0-9_.$]+\\(r8-map-id-|^java\\.(io\\.IOException: Canceled|net\\.SocketException: Socket closed)")

    fun tailLines(maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        flush()
        val f = logFile ?: return emptyList()
        return synchronized(fileLock) {
            runCatching {
                // 导出时顺手清洗旧日志文件里历史遗留的原始 req/resp 续行、R8 混淆取消堆栈并二次脱敏（对齐 iOS LogRedactor.exportLines）
                val cleaned = f.readLines()
                    .filterNot { legacyNoiseLine.containsMatchIn(it) }
                    .map(::mask)
                if (cleaned.size <= maxLines) cleaned else cleaned.takeLast(maxLines)
            }.getOrDefault(emptyList())
        }
    }

    /** 清空内存与文件日志 */
    fun clear() {
        flush()
        synchronized(memoryLogs) { memoryLogs.clear() }
        synchronized(fileLock) {
            runCatching { logFile?.delete() }
        }
    }

    /**
     * 安装全局未捕获异常处理器：崩溃时先把堆栈同步刷入日志，再交给系统默认处理。
     * 这样用户下次打开 App 就能在日志里看到崩溃原因。
     */
    fun installCrashHandler(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeSyncForCrash("未捕获异常 @ ${thread.name}", throwable)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
