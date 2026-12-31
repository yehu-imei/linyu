package com.hualala.linyu.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.hualala.linyu.utils.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** 连接结果。**必须区分「连上了但不是水控设备」**——见 [NoService] */
sealed interface BleConnectResult {
    /** 已就绪，可以发命令 */
    data object Ready : BleConnectResult

    /**
     * 连上了，但设备上**没有 FF00/FF01/FF02 服务**。
     *
     * 这只有一个解释：**它根本不是水控设备**（不是蓝牙表）。
     * 上层据此可以**自动撤销**「这台需要蓝牙」的标记，避免以后每次白试。
     *
     * ⚠️ 和普通的连接失败（超时 / 连不上）**不是一回事**：
     * 那种情况设备可能确实是蓝牙表，只是走远了或正忙，标记要保留。
     */
    data object NoService : BleConnectResult

    /** 连接失败（找不到设备、超时、系统异常等） */
    data class Failed(val reason: String, val retryableAddress: Boolean = false) : BleConnectResult
}

/**
 * 蓝牙水表的 GATT 连接管理。
 *
 * ## 与 `BluetoothScanner` 的分工
 *
 * `BluetoothScanner` 只负责**发现**设备（拿 MAC）；这个类负责**连接与控制**。
 * 两者互不依赖——已经有 MAC 时直接连即可，不需要再扫一遍。
 *
 * ## 设计：把回调包成挂起函数
 *
 * BLE 的天生形态是回调，直接写业务流程会变成多层嵌套 + 状态标志，
 * 极难维护（参考实现里就有一堆 `xxxInFlight` 布尔量）。
 * 这里把每个操作包成 **suspend 函数**，用 [CompletableDeferred] / [Channel]
 * 等结果，上层就能按顺序写：
 *
 * ```kotlin
 * val st = ble.query() ?: return fail()
 * val rate = api.rateOrder(...) ?: return fail()
 * if (!ble.writeRate(rate)) return fail()
 * ```
 *
 * ## 协议要点（详见 [BleFrame]）
 *
 * | 命令 | 用途 | 应答 |
 * |---|---|---|
 * | `0x23` | 查询状态 | payload ≥31B：`p[19]`=protocolType、`p[24..27]`=randomNumber、`p[28]`=state |
 * | `0x21` | 下发费率包 | `payload[0] == 0x80` 表示成功 |
 * | `0x22` | 关阀 | `payload[0] == 0x80` 表示成功 |
 * | `0x85` | 采集消费数据 | payload 即 xfData |
 * | `0x86` | 写回设备存储 | `payload[0] == 0x80` 表示成功 |
 *
 * ## ⚠️ 调用前必须已有蓝牙权限
 *
 * `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`（Android 12+）由上层负责申请，
 * 这里只做 `@SuppressLint` 不做检查——权限没给会在系统层抛 SecurityException。
 */
@SuppressLint("MissingPermission")
class BleController(
    private val context: Context,
    private val onDisconnected: (() -> Unit)? = null
) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000FF00-0000-1000-8000-00805F9B34FB")
        val NOTIFY_UUID: UUID = UUID.fromString("0000FF01-0000-1000-8000-00805F9B34FB")
        val WRITE_UUID: UUID = UUID.fromString("0000FF02-0000-1000-8000-00805F9B34FB")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** 单次写入分片大小。BLE 默认 MTU 23，减去 3 字节头就是 20 */
        private const val CHUNK = 20

        /** 分片之间要留点时间，写太快设备会丢 */
        private const val CHUNK_GAP_MS = 20L

        const val CMD_QUERY = 0x23
        const val CMD_RATE = 0x21
        const val CMD_CLOSE = 0x22
        const val CMD_COLLECT = 0x85
        const val CMD_WRITE_BACK = 0x86

        /** 应答里表示「成功」的字节 */
        private const val ACK_OK = 0x80

        /** 0x22 关阀应答里表示「阀门本来就已关闭」的字节（实测返回 81 01） */
        private const val ACK_ALREADY_CLOSED = 0x81

        const val DEFAULT_TIMEOUT_MS = 8_000L
    }

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    /**
     * 连接代次：每次 [connect] / [disconnect] / 断开回调都递增。
     *
     * 每条连接用**自己的回调对象**（闭包捕获代次），旧连接迟到的回调
     * 代次对不上就直接丢弃，不会污染新连接的等待者、帧队列和 ready 状态。
     */
    private val connectionGeneration = AtomicLong(0L)

    /**
     * 收到的帧（cmd to payload）。用 Channel 而非回调，上层可以直接 await。
     *
     * ⚠️ 每个代次一条 Channel：断开时关闭旧 Channel，等应答的协程立刻被
     * [ClosedReceiveChannelException] 唤醒失败，而不是悬到超时；重连用新
     * Channel，旧连接排队的帧也不会串进新连接。
     */
    @Volatile private var incoming = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)

    /** 累积收到的字节，按 `0x0A` 切帧——一帧可能分多次通知到达 */
    private val rxBuf = java.io.ByteArrayOutputStream()

    private var notifySignal: CompletableDeferred<Boolean>? = null
    private var writeSignal: CompletableDeferred<Boolean>? = null

    /**
     * 命令互斥：同一时刻只允许一条命令在等应答。
     *
     * 写回执等待者与帧队列都是单槽的，两条命令并发会互相覆盖等待者、
     * 抢对方的应答帧。断开会失败当前等待者，所以持锁命令不会悬死。
     */
    private val commandMutex = Mutex()

    @Volatile private var ready = false

    /** 本次连接是否遇到「连上了但没水控服务」——用于区分设备类型猜错的场景 */
    @Volatile private var sawNoService = false

    val isReady: Boolean get() = ready
    val isBluetoothOn: Boolean get() = adapter?.isEnabled == true

    // ════════════════════════════════════════════
    //  连接
    // ════════════════════════════════════════════

    /**
     * 把各种写法的 MAC 归一化成 `getRemoteDevice` 要求的格式。
     *
     * ## ⚠️ 这里踩过坑：两种格式要求是**相反**的
     *
     * - 服务端接口（`rateOrder` 的 `macAddress` 参数）要 **无冒号**：`AABBCCDDEEFF`
     * - `BluetoothAdapter.getRemoteDevice()` 要 **带冒号**：`C4:7F:0E:DD:D7:C0`
     *
     * 之前上层把冒号去掉后直接传进来，`getRemoteDevice` 抛异常，
     * 日志里就是「MAC 非法 AABBCCDDEEFF」——**12 位十六进制它不认**。
     *
     * 归一化放在这里做（而不是让每个调用方自己拼），是因为**只有这一层知道
     * `getRemoteDevice` 的要求**；上层只管传服务端给的那个值。
     *
     * @return 带冒号的大写 MAC；长度不对时返回 null
     */
    private fun normalizeMac(raw: String): String? {
        val plain = raw.replace(":", "").replace("-", "").uppercase()
        if (plain.length != 12 || !plain.all { it in "0123456789ABCDEF" }) return null
        return plain.chunked(2).joinToString(":")
    }

    /**
     * 连接到指定 MAC，并等到「服务发现 + 通知开启」全部就绪。
     *
     * @param mac 服务端给的 MAC（**可带冒号也可不带**，内部会归一化）
     *
     * ⚠️ 只有返回 [BleConnectResult.Ready] 才能发命令。刚 connected 就写，
     * 特征还没拿到，会静默失败（`writeCharacteristic` 返回 false，但很容易被忽略）。
     */
    suspend fun connect(mac: String, timeoutMs: Long = 15_000L): BleConnectResult {
        val a = adapter ?: return BleConnectResult.Failed("本机没有蓝牙适配器")
        if (!a.isEnabled) return BleConnectResult.Failed("蓝牙未开启")

        val normalized = normalizeMac(mac)
            ?: return BleConnectResult.Failed("设备地址无效").also {
                AppLogger.e("BLE 连接失败：MAC 格式不对（$mac）", null)
            }

        val device = try {
            a.getRemoteDevice(normalized)
        } catch (t: Throwable) {
            AppLogger.e("BLE 连接失败：$normalized", t)
            return BleConnectResult.Failed("设备地址无效")
        }

        // 先清干净，避免上一次的残留状态影响这一次
        disconnect()
        ready = false
        sawNoService = false
        val generation = connectionGeneration.incrementAndGet()
        incoming = Channel(Channel.UNLIMITED)
        synchronized(rxBuf) { rxBuf.reset() }
        val notifyDone = CompletableDeferred<Boolean>()
        notifySignal = notifyDone

        return try {
            withTimeout(timeoutMs) {
                // 本条连接专属的回调对象捕获 generation：旧连接的迟到回调
                // 即使在新 gatt 赋值前到达，也会因代次不符被丢弃。
                val newGatt = device.connectGatt(
                    context,
                    false,
                    makeCallback(generation),
                    BluetoothDevice.TRANSPORT_LE
                ) ?: return@withTimeout BleConnectResult.Failed("蓝牙连接异常")
                if (generation == connectionGeneration.get()) gatt = newGatt
                else runCatching { newGatt.close() }
                // 等「通知已开启」——这才是真正可用的时刻
                if (notifyDone.await()) BleConnectResult.Ready
                else if (sawNoService) BleConnectResult.NoService
                else BleConnectResult.Failed("连接中断", retryableAddress = true)
            }
        } catch (_: TimeoutCancellationException) {
            AppLogger.w("BLE 连接超时（${timeoutMs}ms）：$mac")
            // 超时前如果已经发现「没有水控服务」，也算 NoService
            if (sawNoService) BleConnectResult.NoService
            else BleConnectResult.Failed("连接超时，请靠近设备后重试", retryableAddress = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("BLE 连接异常", t)
            BleConnectResult.Failed("蓝牙连接异常")
        } finally {
            // 只清自己的等待者，别清掉并发新连接刚挂上的
            if (notifySignal === notifyDone) notifySignal = null
            if (generation == connectionGeneration.get() && (sawNoService || !ready)) disconnect()
        }
    }

    fun disconnect() {
        // 先推进代次：此后旧连接的任何回调都是迟到回调，直接丢弃
        connectionGeneration.incrementAndGet()
        ready = false
        val oldGatt = gatt
        gatt = null
        runCatching { oldGatt?.disconnect() }
        runCatching { oldGatt?.close() }
        writeChar = null
        synchronized(rxBuf) { rxBuf.reset() }
        failWaiters()
    }

    /**
     * 失败全部等待者：通知开启、写回执、等应答帧三处都不能悬着。
     * 关旧帧 Channel 唤醒 `incoming.receive()`，再换一条新的给下个代次。
     */
    private fun failWaiters() {
        notifySignal?.takeIf { !it.isCompleted }?.complete(false)
        writeSignal?.takeIf { !it.isCompleted }?.complete(false)
        val stale = incoming
        incoming = Channel(Channel.UNLIMITED)
        stale.close()
    }

    // ════════════════════════════════════════════
    //  收发
    // ════════════════════════════════════════════

    /**
     * 发一条命令并**等对应 cmd 的应答帧**。
     *
     * @return 应答 payload；超时或写入失败返回 null
     */
    private suspend fun sendAndAwait(
        cmd: Int,
        data: ByteArray = ByteArray(0),
        replyCmd: Int = cmd,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): ByteArray? = commandMutex.withLock {
        if (!ready) { AppLogger.w("BLE 未就绪，丢弃命令 0x${cmd.toString(16)}"); return@withLock null }
        val generation = connectionGeneration.get()
        // 捕获本代次的帧 Channel：断开关闭它时，下面的 receive 立刻失败，
        // 不会悬到超时，也不会收到重连后新代次的帧。
        val channel = incoming

        // ⚠️ **先清残留、再发命令**——顺序不能反。
        // 设备会**主动推帧**（上一笔未结算交易的 0x22+0x85，即官方「蓝牙重连自动结算」
        // 的设备侧机制）。如果先 write 再 drain，写命令与等应答之间的窗口里到达的
        // 主动推帧会被误当成**本次命令的应答**：2026-09-29 实测，上一笔的消费数据
        // 被用这一笔的会话上传，服务端对不上账，报 170「签名错误」。
        drainIncoming(channel)

        if (!write(BleFrame.cmdToWire(cmd, data), generation)) return@withLock null
        try {
            withTimeout(timeoutMs) {
                while (true) {
                    val (got, payload) = channel.receive()
                    if (got == replyCmd) return@withTimeout payload
                    AppLogger.i("BLE 丢弃非期望帧 cmd=0x${got.toString(16)}")
                }
                @Suppress("UNREACHABLE_CODE") null
            }
        } catch (_: TimeoutCancellationException) {
            AppLogger.w("BLE 等应答超时 cmd=0x${cmd.toString(16)}（${timeoutMs}ms）")
            null
        } catch (_: ClosedReceiveChannelException) {
            AppLogger.w("BLE 连接已断开，等应答的命令失败 cmd=0x${cmd.toString(16)}")
            null
        }
    }

    /** 查询设备状态（`0x23`）。返回 null 表示无有效应答或不支持该载荷格式。 */
    suspend fun query(timeoutMs: Long = DEFAULT_TIMEOUT_MS): DeviceQueryState? {
        val p = sendAndAwait(CMD_QUERY, data = DeviceQueryParser.requestData(), timeoutMs = timeoutMs)
            ?: return null
        return DeviceQueryParser.parse(p).also { state ->
            // 打长度而不是内容：既够定位问题，也不把账号、MAC 之类写进日志。
            if (state == null) AppLogger.w("无法解析状态应答：${p.size}B")
        }
    }

    /**
     * 下发费率包（`0x21`）。
     *
     * ⚠️ 这是**真正开阀**的一步。`downData` 必须来自服务端的 `rateOrder` 应答，
     * 不能自己造——写错可能多扣钱或损坏设备。
     *
     * @param downData 费率包原始字节（由服务端返回的 hex 串解码而来）
     */
    suspend fun writeRate(downData: ByteArray, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val p = sendAndAwait(CMD_RATE, downData, timeoutMs = timeoutMs) ?: return false
        val ok = p.isNotEmpty() && (p[0].toInt() and 0xFF) == ACK_OK
        if (!ok) AppLogger.w("BLE 0x21 写费率未获成功应答：${BleFrame.toHex(p)}")
        return ok
    }

    /** 关阀（`0x22`）。与官方 SDK 一致，传**一个零字节**而不是空载荷；`0x81` 表示设备已处于关阀态。 */
    suspend fun closeValve(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val p = sendAndAwait(CMD_CLOSE, data = byteArrayOf(0), timeoutMs = timeoutMs) ?: return false
        if (p.isEmpty()) return false
        val code = p[0].toInt() and 0xFF
        if (code == ACK_ALREADY_CLOSED) {
            AppLogger.i("BLE 0x22 应答 0x81：设备已处于关阀状态")
            return true
        }
        if (code != ACK_OK) {
            AppLogger.w("BLE 0x22 关阀未获成功应答：${BleFrame.toHex(p)}")
        }
        return code == ACK_OK
    }

    /**
     * 采集消费数据（`0x85`）。与官方 SDK 一致，传**一个零字节**而不是空载荷。
     *
     * @return payload 即上传用的 `xfData`（hex 前需要自己转）
     */
    suspend fun collect(timeoutMs: Long = DEFAULT_TIMEOUT_MS): ByteArray? =
        sendAndAwait(CMD_COLLECT, data = byteArrayOf(0), timeoutMs = timeoutMs)

    /** 把结算结果写回设备存储（`0x86`） */
    suspend fun writeBack(data: ByteArray, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val p = sendAndAwait(CMD_WRITE_BACK, data, timeoutMs = timeoutMs) ?: return false
        val ok = p.isNotEmpty() && (p[0].toInt() and 0xFF) == ACK_OK
        if (!ok) AppLogger.w("BLE 0x86 写回未获成功应答：${BleFrame.toHex(p)}")
        return ok
    }

    /** 丢掉还没被取走的帧 */
    private fun drainIncoming(channel: Channel<Pair<Int, ByteArray>>) {
        while (true) {
            val r = channel.tryReceive()
            if (r.isFailure) break
            AppLogger.i("BLE 丢弃残留帧 cmd=0x${r.getOrNull()?.first?.toString(16)}")
        }
    }
    // ════════════════════════════════════════════
    //  写入（分片）
    // ════════════════════════════════════════════

    /**
     * 把线上帧分片写入。
     *
     * ⚠️ 必须**分片**且**逐片等回执**：BLE 单次写入上限是 MTU-3（默认 20 字节），
     * 一帧 HEX 文本动辄上百字节，一次性写只会失败；而连续写不等回执，
     * 设备侧会丢片。
     */
    private suspend fun write(wire: ByteArray, generation: Long): Boolean {
        val c = writeChar ?: run { AppLogger.w("BLE 写入失败：特征未就绪"); return false }
        val g = gatt ?: return false

        var offset = 0
        while (offset < wire.size) {
            // 连接已换代（断开/重连）就别再往旧 gatt 上写分片
            if (generation != connectionGeneration.get() || !ready) return false
            val len = minOf(CHUNK, wire.size - offset)
            val chunk = wire.copyOfRange(offset, offset + len)
            val signal = CompletableDeferred<Boolean>()
            writeSignal = signal

            val accepted = try {
                writeChunk(g, c, chunk)
            } catch (t: Throwable) {
                AppLogger.e("BLE 写入异常", t)
                if (writeSignal === signal) writeSignal = null
                return false
            }
            if (!accepted) {
                AppLogger.w("BLE 分片未被接受（offset=$offset）")
                if (writeSignal === signal) writeSignal = null
                return false
            }
            // 断开时 failWaiters 会把 signal 完成为 false，这里立刻醒来失败，
            // 不必等满 3 秒；重连后的新等待者也不会被这里清掉（恒等比对）。
            val ok = try {
                withTimeout(3_000L) { signal.await() }
            } catch (_: TimeoutCancellationException) {
                AppLogger.w("BLE 分片写入超时（offset=$offset）")
                if (writeSignal === signal) writeSignal = null
                return false
            }
            if (writeSignal === signal) writeSignal = null
            if (!ok) return false

            offset += len
            if (offset < wire.size) kotlinx.coroutines.delay(CHUNK_GAP_MS)
        }
        return true
    }

    /** 兼容各 API 版本的写入调用 */
    private fun writeChunk(
        g: BluetoothGatt,
        c: BluetoothGattCharacteristic,
        chunk: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        // ⚠️ Android 13+ 这个重载返回的是 BluetoothStatusCodes，**不是** BluetoothGatt.GATT_SUCCESS
        // （后者是旧 API 的返回值）。混用会被 Lint 判 WrongConstant；虽然两者数值恰好都是 0、
        // 实际比较能过，但语义不对，统一用 BluetoothStatusCodes。
        g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
            android.bluetooth.BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        c.value = chunk
        @Suppress("DEPRECATION")
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        g.writeCharacteristic(c)
    }

    // ════════════════════════════════════════════
    //  GATT 回调
    // ════════════════════════════════════════════

    /**
     * 每条连接专属的回调对象，闭包捕获该连接的 [generation]。
     *
     * 校验两层，缺一不可：
     * 1. **代次**：旧连接的回调对象代次已过期，迟到回调直接丢弃——
     *    哪怕它赶在新 `gatt` 赋值之前到达，也认得出不是本条连接的；
     * 2. **实例 + UUID**：`g === gatt` 且特征/描述符 UUID 对得上，
     *    别的特征的写回执/通知不能完成本命令的等待者或冒充应答帧。
     */
    private fun makeCallback(generation: Long) = object : BluetoothGattCallback() {

        /** 本回调是否仍属于当前连接（代次未过期且 gatt 实例一致） */
        private fun isCurrent(g: BluetoothGatt): Boolean =
            generation == connectionGeneration.get() && (gatt == null || g === gatt)

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrent(g)) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (gatt == null) gatt = g
                    AppLogger.i("BLE 已连接，开始发现服务")
                    runCatching { g.discoverServices() }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    AppLogger.w("BLE 已断开（status=$status）")
                    // 推进代次并失败全部等待者：等写回执/等应答帧的协程
                    // 立刻醒来失败，不悬到各自的超时；此后本连接的任何
                    // 迟到回调都会因代次不符被丢弃。
                    connectionGeneration.incrementAndGet()
                    ready = false
                    if (gatt === g) gatt = null
                    writeChar = null
                    synchronized(rxBuf) { rxBuf.reset() }
                    runCatching { g.close() }
                    failWaiters()
                    runCatching { onDisconnected?.invoke() }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!isCurrent(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLogger.w("BLE 服务发现失败 status=$status")
                notifySignal?.takeIf { !it.isCompleted }?.complete(false)
                return
            }
            val svc = g.getService(SERVICE_UUID)
            val notify = svc?.getCharacteristic(NOTIFY_UUID)
            val write = svc?.getCharacteristic(WRITE_UUID)
            if (svc == null || notify == null || write == null) {
                // ⚠️ 这个分支很重要：设备连上了但没有水控服务 → **它根本不是水控表**。
                // 上层会据此撤销「这台需要蓝牙」的标记，免得以后每次都白试。
                AppLogger.w("BLE 未找到 FF00/FF01/FF02 特征——这台设备没有水控协议，不是蓝牙表")
                sawNoService = true
                notifySignal?.takeIf { !it.isCompleted }?.complete(false)
                return
            }
            writeChar = write
            runCatching { g.setCharacteristicNotification(notify, true) }

            val cccd = notify.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                AppLogger.w("BLE 未找到 CCCD 描述符")
                notifySignal?.takeIf { !it.isCompleted }?.complete(false)
                return
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }.onFailure {
                AppLogger.e("BLE 开启通知失败", it)
                notifySignal?.takeIf { !it.isCompleted }?.complete(false)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (!isCurrent(g)) return
            // 只认 FF01 特征的 CCCD 写回执，别的描述符不能把连接标成可用
            if (descriptor.uuid != CCCD_UUID ||
                descriptor.characteristic?.uuid != NOTIFY_UUID
            ) return
            val ok = status == BluetoothGatt.GATT_SUCCESS
            ready = ok
            AppLogger.i("BLE 通知开启${if (ok) "成功，可以发命令" else "失败 status=$status"}")
            notifySignal?.takeIf { !it.isCompleted }?.complete(ok)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (!isCurrent(g) || characteristic.uuid != WRITE_UUID) return
            writeSignal?.takeIf { !it.isCompleted }?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (!isCurrent(g) || characteristic.uuid != NOTIFY_UUID) return
            val bytes = characteristic.value ?: return
            appendAndDispatch(bytes, generation)
        }
    }

    /** 累积字节并按 `0x0A` 切出完整帧。代次已过期的字节不进缓冲、不进队列。 */
    private fun appendAndDispatch(bytes: ByteArray, generation: Long) {
        if (generation != connectionGeneration.get()) return
        val channel = incoming
        val frames = mutableListOf<ByteArray>()
        synchronized(rxBuf) {
            rxBuf.write(bytes)
            val all = rxBuf.toByteArray()
            var start = 0
            for (i in all.indices) {
                if (all[i].toInt() and 0xFF == BleFrame.WIRE_END) {
                    frames += all.copyOfRange(start, i + 1)
                    start = i + 1
                }
            }
            rxBuf.reset()
            if (start < all.size) rxBuf.write(all, start, all.size - start)
        }
        for (f in frames) {
            val frame = BleFrame.parseWire(f)
            if (frame == null) {
                AppLogger.w("BLE 收到非法帧：${BleFrame.toHex(f)}")
                continue
            }
            val cmd = BleFrame.cmdOf(frame)
            val payload = BleFrame.payloadOf(frame) ?: ByteArray(0)
            AppLogger.i("BLE 收帧 cmd=0x${cmd.toString(16)} payload=${BleFrame.toHex(payload)}")
            if (generation == connectionGeneration.get()) channel.trySend(cmd to payload)
        }
    }
}
