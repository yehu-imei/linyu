package com.hualala.linyu.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothDeviceNamePolicyTest {

    @Test fun `renamed earbuds containing the prefix are not candidates`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("MyKLCXKJ-WaterBuds"))
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("耳机KLCXKJ-Water"))
        assertTrue(BluetoothDeviceNamePolicy.isNearMiss("MyKLCXKJ-WaterBuds"))
    }

    @Test fun `prefix name is a candidate regardless of advertised uuids`() {
        // FF00 是连接后 GATT 里的服务，固件未必广播它；广播 UUID 不参与判定，
        // 名字对上就收——以前广播带了非 FF00 的 UUID 会把真设备挡在列表外。
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("KLCXKJ-Water"))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("klcxkj-water-320"))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss("KLCXKJ-Water"))
    }

    @Test fun `unrelated names are neither candidates nor near misses`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("AirPods"))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss("AirPods"))
    }
}
