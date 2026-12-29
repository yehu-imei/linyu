package com.hualala.linyu.utils

import com.hualala.linyu.ble.BleController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BluetoothDeviceNamePolicyTest {
    private val otherUuid: UUID = UUID.fromString("0000110B-0000-1000-8000-00805F9B34FB")

    @Test fun `renamed earbuds containing the prefix are not candidates`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("MyKLCXKJ-WaterBuds", null))
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("耳机KLCXKJ-Water", emptyList()))
        assertTrue(BluetoothDeviceNamePolicy.isNearMiss("MyKLCXKJ-WaterBuds", null))
    }

    @Test fun `prefix name without advertised uuids is still a candidate`() {
        // 部分固件不广播服务列表，硬性要求 UUID 会把真设备漏扫
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("KLCXKJ-Water", null))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("klcxkj-water-320", emptyList()))
    }

    @Test fun `advertised uuids must include the water service`() {
        assertTrue(
            BluetoothDeviceNamePolicy.isCandidate(
                "KLCXKJ-Water", listOf(otherUuid, BleController.SERVICE_UUID)
            )
        )
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("KLCXKJ-Water", listOf(otherUuid)))
        assertTrue(BluetoothDeviceNamePolicy.isNearMiss("KLCXKJ-Water", listOf(otherUuid)))
    }

    @Test fun `unrelated names are neither candidates nor near misses`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("AirPods", null))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss("AirPods", null))
    }
}
