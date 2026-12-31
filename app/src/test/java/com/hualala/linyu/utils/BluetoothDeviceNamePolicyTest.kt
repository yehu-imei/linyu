package com.hualala.linyu.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothDeviceNamePolicyTest {

    @Test fun `marker anywhere in the trimmed name is a candidate`() {
        // No multi-firmware sample proves the advertised name always
        // starts with the marker; a firmware/building prefix or padding
        // must not hide a real meter the way the old UUID filter did.
        // Renamed impostors are screened later by the ledger lookup and
        // the GATT service check after connecting.
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("KLCXKJ-Water"))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("klcxkj-water-320"))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("  KLCXKJ-Water-320  "))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("3号楼KLCXKJ-Water"))
        assertTrue(BluetoothDeviceNamePolicy.isCandidate("MyKLCXKJ-WaterBuds"))
    }

    @Test fun `near miss names are logged but not candidates`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("KLCXKJ-Wate-320"))
        assertTrue(BluetoothDeviceNamePolicy.isNearMiss("KLCXKJ-Wate-320"))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss("KLCXKJ-Water"))
    }

    @Test fun `unrelated names are neither candidates nor near misses`() {
        assertFalse(BluetoothDeviceNamePolicy.isCandidate("AirPods"))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss("AirPods"))
        assertFalse(BluetoothDeviceNamePolicy.isCandidate(""))
        assertFalse(BluetoothDeviceNamePolicy.isNearMiss(""))
    }
}
