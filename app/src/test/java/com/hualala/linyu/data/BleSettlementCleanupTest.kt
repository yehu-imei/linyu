package com.hualala.linyu.data

import com.hualala.linyu.api.parseBleUploadResponse
import com.hualala.linyu.utils.UserFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BleSettlementCleanupTest {
    @Test fun `write ack does not prove idle`() = runBlocking {
        for (state in listOf(1, 3, 6, null)) {
            assertFalse(BleSettlementCleanup.confirm({}, { state }, retryDelay = {}))
        }
    }
    @Test fun `readback follows write and proves idle`() = runBlocking {
        val calls = mutableListOf<String>()
        assertTrue(BleSettlementCleanup.confirm({ calls += "write" }, { calls += "query"; 0 }, retryDelay = {}))
        assertEquals(listOf("write", "query"), calls)
    }
    @Test fun `retries once when meter stays pending after first writeBack`() = runBlocking {
        val states = ArrayDeque(listOf(3, 0))
        var writes = 0
        assertTrue(
            BleSettlementCleanup.confirm(
                writeBack = { writes++ },
                readState = { states.removeFirst() },
                maxAttempts = 2,
                retryDelay = {}
            )
        )
        assertEquals(2, writes)
    }
    @Test fun `returns false when still pending after retries`() = runBlocking {
        var writes = 0
        assertFalse(
            BleSettlementCleanup.confirm(
                writeBack = { writes++ },
                readState = { 3 },
                maxAttempts = 2,
                retryDelay = {}
            )
        )
        assertEquals(2, writes)
    }
    @Test fun `lost write ack can still be confirmed idle`() = runBlocking {
        assertTrue(BleSettlementCleanup.confirm({ error("lost ack") }, { 0 }))
    }
    @Test fun `query failure remains unconfirmed`() = runBlocking {
        assertFalse(BleSettlementCleanup.confirm({}, { error("disconnected") }))
    }
    @Test fun `missing clear data does not invent success`() = runBlocking {
        assertFalse(BleSettlementCleanup.confirm({}, { 3 }))
        assertTrue(BleSettlementCleanup.confirm({}, { 0 }))
    }
    @Test fun `cancelled write never queries another session`() = runBlocking {
        var queried = false
        try {
            BleSettlementCleanup.confirm({ throw CancellationException() }, { queried = true; 0 })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertFalse(queried)
    }
    @Test fun `cancelled query does not become success`() = runBlocking {
        try {
            BleSettlementCleanup.confirm({}, { throw CancellationException() })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }
    @Test fun `accepted upload preserves amount even without device cleanup`() {
        val result: BleShowerController.SettleOutcome = BleShowerController.SettleOutcome.Uploaded(1840, false)
        assertTrue(result is BleShowerController.SettleOutcome.Uploaded)
        assertEquals(1840, (result as BleShowerController.SettleOutcome.Uploaded).rawUpMoney)
        assertFalse(result.recordCleared)
    }

    @Test fun `ble upload parser tolerates decimal strings and duplicate codes without throwing`() {
        val decimalZero = parseBleUploadResponse(
            """{"success":true,"errorCode":0,"data":{"clData":"abc","upMoney":"0.0","perMoney":"5.0","upLeadMoney":0.0}}"""
        )
        assertTrue(decimalZero.success)
        assertEquals("abc", decimalZero.data?.clData)
        assertEquals(0, decimalZero.data?.upMoney)
        assertNull(decimalZero.data?.perMoney)
        assertEquals(0, decimalZero.data?.upLeadMoney)

        val milliInt = parseBleUploadResponse(
            """{"success":true,"errorCode":0,"data":{"clData":"def","consumeMoney":240,"preDeductMoney":"5000"}}"""
        )
        assertEquals(240, milliInt.data?.upMoney)
        assertEquals(5000, milliInt.data?.perMoney)

        val dupAccepted = parseBleUploadResponse(
            """{"success":false,"errorCode":206,"errorMessage":"已结算","data":null}"""
        )
        assertEquals(206, dupAccepted.errorCode)
        assertNull(dupAccepted.data)
    }

    @Test fun `ble force replace error messages are never censored by UserFeedback`() {
        val fallback = "开启失败，请重试"
        val messages = listOf(
            "设备缺少有效的蓝牙地址，无法连接",
            "原订单无法确认，请在官方客户端核对",
            "上次开启结果仍未确认，请检查设备或在官方客户端核对",
            "上次开启未确认且设备占用中，是否强制重开？",
            "未能关阀，请靠近设备后重试",
            "已结束当前用水，但重连设备无响应，请稍后重试",
            "已关闭阀门，但清理设备上一笔记录失败（结算签名校验未通过，请稍后重试），请稍后重试",
            "已关阀并上传，设备清理未确认，请靠近重试",
            "已结束上笔用水，重连失败，请重新开始",
            "阀门仍未关闭，请稍后重试",
            "关阀后设备未空闲（状态码 3），请重试",
            "已结束当前用水，但本次开启失败：获取计费信息失败，请重试",
            "设备使用中。若无人使用，可安装「抢占开阀」插件强制开启",
            "蓝牙设备暂不支持小组件，请在应用内开启",
            "云端设备不支持蓝牙强制关阀"
        )
        for (msg in messages) {
            assertEquals("Message must not be swallowed into generic fallback: $msg",
                msg, UserFeedback.message(msg, fallback))
        }
    }
}
