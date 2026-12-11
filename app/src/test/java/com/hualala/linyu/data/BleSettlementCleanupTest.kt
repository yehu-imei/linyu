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
            "未能结束当前用水，设备暂不允许关阀或信号弱，请靠近重试",
            "已结束当前用水，但重连设备无响应，请稍后重试",
            "已关闭阀门，但清理设备上一笔记录失败（结算签名校验未通过，请稍后重试），请稍后重试",
            "已关闭阀门并上传记录，但设备清理未确认，请靠近后重试",
            "已结束当前用水并结清记录，但重新连接失败，请再次点击开始",
            "已发送关阀指令，但阀门仍在开启状态（可能处于设备保护期），请稍后重试",
            "已发送关阀指令，但设备尚未回到空闲（状态码 3），请稍后重试",
            "已结束当前用水，但本次开启失败：获取计费信息失败，请重试",
            "设备当前正在使用中。若前一位已用完未关水，可在「我的」页插件管理中安装「忽略蓝牙占用」后结束当前用水并开启"
        )
        for (msg in messages) {
            assertEquals("Message must not be swallowed into generic fallback: $msg",
                msg, UserFeedback.message(msg, fallback))
        }
    }
}
