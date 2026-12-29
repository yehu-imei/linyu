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
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.model.NearbyDevice
import java.util.UUID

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
            // 广播里带了服务 UUID 时拿它二次确认；没带时只能靠名字前缀，
            // 不能因为固件没广播 FF00 就把真设备全漏掉（见 BluetoothDeviceNamePolicy）。
            val advertisedUuids = result.scanRecord?.serviceUuids?.map { it.uuid }
            if (BluetoothDeviceNamePolicy.isCandidate(deviceName, advertisedUuids)) {
                onDeviceFound(
                    NearbyDevice(
                        name = deviceName,
                        mac = device.address,
                        rssi = result.rssi
                    )
                )
            } else if (BluetoothDeviceNamePolicy.isNearMiss(deviceName, advertisedUuids) &&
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
 * 以前用 `contains("KLCXKJ-Water")`：任何蓝牙设备改名成
 * `xxKLCXKJ-Waterxx`（比如耳机）都会混进附近设备列表，点开还查不到台账。
 * 现在要求广播名以该前缀**开头**；广播里带了服务 UUID 时再二次确认
 * 含热水器的 FF00 服务——改名冒充的设备通常广播的是自己的服务 UUID，
 * 对不上就挡下。广播里没带服务 UUID 时不硬拦：部分固件不广播服务列表，
 * 硬性要求会把真设备整批漏扫，只能退回前缀判定。
 */
internal object BluetoothDeviceNamePolicy {
    private const val DEVICE_NAME_PREFIX = "KLCXKJ-Water"

    fun isCandidate(deviceName: String, advertisedServiceUuids: Collection<UUID>?): Boolean {
        if (!deviceName.startsWith(DEVICE_NAME_PREFIX, ignoreCase = true)) return false
        if (advertisedServiceUuids.isNullOrEmpty()) return true
        return advertisedServiceUuids.any { it == BleController.SERVICE_UUID }
    }

    /** 名字像热水器但没通过判定（子串冒充，或服务 UUID 对不上），值得记一条日志。 */
    fun isNearMiss(deviceName: String, advertisedServiceUuids: Collection<UUID>?): Boolean =
        deviceName.contains(DEVICE_NAME_PREFIX, ignoreCase = true) &&
            !isCandidate(deviceName, advertisedServiceUuids)
}
