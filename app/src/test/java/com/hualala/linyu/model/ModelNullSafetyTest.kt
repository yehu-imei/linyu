package com.hualala.linyu.model

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务端没下发的字段 Gson 会塞 null。模型字段声明成可空、内部
 * contains/substring 全部兜底后，缺字段只是「不知道」，不能 NPE，
 * 也不能编造一个设备名出来。
 */
class ModelNullSafetyTest {
    private val gson = Gson()

    @Test
    fun `device with missing fields does not crash or invent a name`() {
        val device = gson.fromJson("{}", DeviceInfo::class.java)
        assertNull(device.deviceName)
        assertNull(device.snCode)
        assertNull(device.macAddress)
        assertFalse(device.hasDeviceIdentity)
        assertEquals("", device.displayName)
        assertEquals("", device.locationOnly)
        assertFalse(device.isDrinkingWater)
        assertNull(device.waterTemperature)
        // 类型兜底沿用原有默认（热水器），但设备名本身保持为空。
        assertEquals("热水器", device.typeName)
        assertEquals("🚿", device.typeEmoji)
        assertEquals("卫生间热水器", device.typeLabel)
        assertEquals("正在沐浴中", device.statusText)
    }

    @Test
    fun `room key helpers tolerate a missing device name`() {
        assertNull(DeviceInfo.roomKey(null))
        assertNull(DeviceInfo.roomKey(""))
        assertEquals("", DeviceInfo.formatDeviceName(null))
        // 取不出寝室键时放行，和原有「宁可多显示」规则一致。
        assertTrue(DeviceInfo.inSameRoom("320", null))
    }

    @Test
    fun `bill with missing fields does not crash`() {
        val bill = gson.fromJson("{}", BillDTO::class.java)
        assertNull(bill.orderId)
        assertNull(bill.consumeDate)
        assertNull(bill.consumeMoney)
        assertNull(bill.description)
        assertEquals("", bill.displayDesc)
        assertFalse(bill.isDrinkingWater)
        assertEquals("卫生间热水器", bill.deviceTypeLabel)
        assertEquals("🚿", bill.deviceEmoji)
    }

    @Test
    fun `login and wallet models expose missing fields as null`() {
        val login = gson.fromJson("{}", LoginData::class.java)
        assertNull(login.userId)
        assertNull(login.loginCode)
        assertNull(login.userAccount)

        val account = gson.fromJson("""{"accountId":1}""", UserAccount::class.java)
        assertEquals(1L, account.accountId)
        assertNull(account.name)
        assertNull(account.projectId)

        val wallet = gson.fromJson("{}", WalletData::class.java)
        assertNull(wallet.money)
        assertNull(wallet.accountRealMoney)
    }
}
