package com.hualala.linyu.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hualala.linyu.model.NearbyDevice

/**
 * @param onScanTimeout 扫描结束回调，参数是**是否正常扫完**。
 *        正常扫完但一台都没扫到也是 true——那是个有效结果（"附近没有设备"）；
 *        只有当扫描本身失败（如蓝牙被关掉）时才传 false，
 *        调用方据此决定要不要更新小组件的「附近设备」快照。
 */
class BluetoothScanner(
    context: Context,
    private val onDeviceFound: (NearbyDevice) -> Unit,
    private val onScanTimeout: ((ok: Boolean) -> Unit)? = null
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    // 动态获取：打开 App 时若蓝牙尚未开启，后续打开蓝牙后仍可正常获取扫描器
    private val scanner get() = adapter?.bluetoothLeScanner
    private val handler = Handler(Looper.getMainLooper())
    private var isScanning = false
    private var callbackDelivered = false
    private var timeoutRunnable: Runnable? = null

    private fun complete(ok: Boolean) {
        if (callbackDelivered) return
        callbackDelivered = true
        onScanTimeout?.invoke(ok)
    }

    /** 本轮扫描已记过日志的近似冒充设备，避免广播回调刷屏。 */
    private val loggedNearMisses = mutableSetOf<String>()

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val deviceName = result.scanRecord?.deviceName ?: device.name ?: return
            // 只按广播名判定。FF00 是连接后 GATT 里的服务，不一定出现在
            // 广播包里，拿广播 UUID 硬过滤会把真设备整批挡掉；UUID 只留给
            // 下面近似名的排查日志，不参与拦截（见 BluetoothDeviceNamePolicy）。
            val advertisedUuids = result.scanRecord?.serviceUuids?.map { it.uuid }
            if (BluetoothDeviceNamePolicy.isCandidate(deviceName)) {
                onDeviceFound(
                    NearbyDevice(
                        name = deviceName,
                        mac = device.address,
                        rssi = result.rssi
                    )
                )
            } else if (BluetoothDeviceNamePolicy.isNearMiss(deviceName) &&
                loggedNearMisses.add("${device.address}|$deviceName")
            ) {
                // 留一条日志：真机若因固件改了广播名/服务 UUID 被这里挡下，
                // 排查时能从日志里看到它长什么样，而不是只看到「扫不到」。
                AppLogger.w(
                    "BLE 忽略近似设备名 name=$deviceName mac=${device.address} " +
                        "uuids=${advertisedUuids.orEmpty()}"
                )
            }
        }

        override fun onScanFailed(errorCode: Int) {
            AppLogger.w("BLE 扫描失败 errorCode=$errorCode")
            isScanning = false
            timeoutRunnable?.let(handler::removeCallbacks)
            timeoutRunnable = null
            complete(false)
        }
    }

    /** 默认扫描时长。热水器广播间隔很短，5 秒足够扫全，再久只是让用户干等 */
    @SuppressLint("MissingPermission")
    fun startScan(timeoutMillis: Long = 5_000) {
        if (isScanning) return
        val activeScanner = scanner ?: run {
            callbackDelivered = false
            complete(false)
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        callbackDelivered = false
        loggedNearMisses.clear()
        isScanning = true
        // 硬件过滤器精确匹配可能漏掉设备，靠回调里的软件过滤兜底
        activeScanner.startScan(null, settings, scanCallback)

        // 失败后若超时任务仍存活，上层会先收到失败、再把空列表当有效快照；
        // 保存同一个 Runnable 才能在失败或手动停止时精确撤销它。
        timeoutRunnable = Runnable {
            if (!isScanning) return@Runnable
            stopScanInternal()
            complete(true)
        }.also { handler.postDelayed(it, timeoutMillis) }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        stopScanInternal()
        // 手动停止不代表扫描成功，且要屏蔽随后到达的失败回调。
        callbackDelivered = true
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        timeoutRunnable?.let(handler::removeCallbacks)
        timeoutRunnable = null
        if (!isScanning) return
        isScanning = false
        scanner?.stopScan(scanCallback)
    }
}

/**
 * 扫描层判定一台广播设备是不是热水器。
 *
 * 只要求广播名（trim 后）**包含** `KLCXKJ-Water`，不拿广播服务 UUID
 * 二次确认、也不要求名字以它开头：没有多固件样本证明广播名永远以
 * 该串开头，固件在前面加楼栋/批次前缀、或带空白时，startsWith 硬过滤
 * 会和之前的 UUID 硬过滤一样把真设备整批挡在列表外，表现为
 * 「未发现附近设备」且根本走不到查台账那一步。改名冒充的设备即便
 * 混进列表，后续查台账 / 连接验 FF00/FF01/FF02 也会把它筛掉；
 * 列表多一台查不到台账的设备，远比真机扫不到代价小。
 */
internal object BluetoothDeviceNamePolicy {
    private const val DEVICE_NAME_MARKER = "KLCXKJ-Water"

    fun isCandidate(deviceName: String): Boolean =
        deviceName.trim().contains(DEVICE_NAME_MARKER, ignoreCase = true)

    /**
     * 名字像热水器但没通过判定，值得记一条日志。
     * 判定已降为 contains 后，近似名只剩「含标记的近似拼写」这类
     * 排查线索：含 Water 却不含完整标记的名字记一条，方便真机改名时定位。
     */
    fun isNearMiss(deviceName: String): Boolean {
        val name = deviceName.trim()
        return !isCandidate(name) && name.contains("Water", ignoreCase = true) &&
            name.contains("KLCXKJ", ignoreCase = true)
    }
}
