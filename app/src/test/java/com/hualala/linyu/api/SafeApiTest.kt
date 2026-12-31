package com.hualala.linyu.api

import com.hualala.linyu.data.ownedOrderNo
import com.hualala.linyu.model.BillItem
import com.hualala.linyu.model.OrderStatus
import com.hualala.linyu.model.WalletData
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit

/**
 * 服务端/网关不保证永远回标准 JSON：空体、HTML 拦截页、数组、字段类型漂移
 * 都必须变成普通的请求失败（IOException），不能以强转异常把调用方打崩，
 * 更不能把无法判定的 success 猜成成功。
 */
class SafeApiTest {
    @Test
    fun `non-object bodies fail with IOException instead of crashing`() {
        for (body in listOf("", "   ", "<html><body>login</body></html>", "[]", "null", "not json")) {
            assertThrows(IOException::class.java) { parse(body, WalletData::class.java) }
            assertThrows(IOException::class.java) { parseList(body, BillItem::class.java) }
            assertThrows(IOException::class.java) { parseBleUploadResponse(body) }
        }
    }

    @Test
    fun `string and numeric success and errorCode are accepted`() {
        val wallet = parse(
            """{"success":"true","errorCode":"0","data":{"money":"55.460"}}""",
            WalletData::class.java
        )
        assertTrue(wallet.success)
        assertEquals("55.460", wallet.data?.money)

        val failed = parse(
            """{"success":0,"errorCode":"12","errorMessage":"无效支付配置"}""",
            WalletData::class.java
        )
        assertFalse(failed.success)
        assertEquals(12, failed.errorCode)
        assertEquals("无效支付配置", failed.displayMessage)
    }

    @Test
    fun `unparseable success must fail rather than be guessed`() {
        for (body in listOf(
            """{"data":{"money":"1"}}""",
            """{"success":null,"data":{"money":"1"}}""",
            """{"success":"yes","data":{"money":"1"}}""",
            """{"success":{},"data":{"money":"1"}}""",
            """{"success":2,"data":{"money":"1"}}"""
        )) {
            assertThrows(IOException::class.java) { parse(body, WalletData::class.java) }
        }
    }

    @Test
    fun `missing success with error info is a failure that keeps its message`() {
        val byMessage = parse(
            """{"errorMessage":"账户异常，请检查账户信息","data":{"money":"1"}}""",
            WalletData::class.java
        )
        assertFalse(byMessage.success)
        assertEquals("账户异常，请检查账户信息", byMessage.displayMessage)

        val byCode = parse(
            """{"success":null,"errorCode":307,"msg":"已有订单"}""",
            WalletData::class.java
        )
        assertFalse(byCode.success)
        assertEquals(307, byCode.errorCode)
        assertEquals("已有订单", byCode.displayMessage)

        val ble = parseBleUploadResponse(
            """{"errorCode":170,"errorMessage":"签名错误","data":{"upMoney":120}}"""
        )
        assertFalse(ble.success)
        assertEquals("签名错误", ble.displayMessage)
        assertEquals(120, ble.data?.upMoney)
    }

    @Test
    fun `failure response still parses data so 307 recovery keeps the order`() {
        // 307 carries the existing order in data; dropping it made the
        // owned-order recovery path unreachable.
        val conflict = parse(
            """{"success":false,"errorCode":307,"errorMessage":"已有订单",
                "data":{"orderNo":"ORD-1","snCode":"SN1","isOwner":true}}""",
            OrderStatus::class.java
        )
        assertFalse(conflict.success)
        assertEquals("ORD-1", conflict.ownedOrderNo("SN1"))
    }

    @Test
    fun `failure response keeps its message and ignores malformed data`() {
        val failed = parse(
            """{"success":false,"errorCode":12,"errorMessage":"无效支付配置","data":"garbage"}""",
            WalletData::class.java
        )
        assertFalse(failed.success)
        assertNull(failed.data)
        assertEquals("无效支付配置", failed.displayMessage)

        // errorMessage 是对象时当没有，而不是 asString 强转崩溃。
        val noMessage = parse(
            """{"success":false,"errorMessage":{"code":1},"msg":null}""",
            WalletData::class.java
        )
        assertNull(noMessage.displayMessage)
        assertEquals(0, noMessage.errorCode)
    }

    @Test
    fun `malformed data on a successful response fails with IOException`() {
        assertThrows(IOException::class.java) {
            parse("""{"success":true,"data":"garbage"}""", WalletData::class.java)
        }
        assertThrows(IOException::class.java) {
            parseList("""{"success":true,"data":{"not":"a list"}}""", BillItem::class.java)
        }
        assertThrows(IOException::class.java) {
            parseList("""{"success":true,"data":["garbage"]}""", BillItem::class.java)
        }
    }

    @Test
    fun `list parsing skips null items`() {
        val bills = parseList(
            """{"success":"true","data":[null,{"consumeBillDTO":{"orderId":"1"}}]}""",
            BillItem::class.java
        )
        assertTrue(bills.success)
        assertEquals(1, bills.data?.size)
        assertEquals("1", bills.data?.single()?.consumeBillDTO?.orderId)
    }

    @Test
    fun `ble upload response uses the same safe envelope`() {
        val ok = parseBleUploadResponse(
            """{"success":"true","errorCode":"0","data":{"upMoney":"120","fishTime":"2026-11-10 09:00:00"}}"""
        )
        assertTrue(ok.success)
        assertEquals(120, ok.data?.upMoney)

        assertThrows(IOException::class.java) {
            parseBleUploadResponse("""{"success":null,"data":{"upMoney":120}}""")
        }
    }

    /** A body whose stream dies while being read, like a dropped connection. */
    private class ThrowingBody : ResponseBody() {
        override fun contentType(): MediaType = "application/json".toMediaType()
        override fun contentLength(): Long = -1L
        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long =
                throw IOException("body read failed")
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }.buffer()
    }

    /** A body that records whether it was closed. */
    private class TrackingBody : ResponseBody() {
        var closed = false
        override fun contentType(): MediaType = "application/json".toMediaType()
        override fun contentLength(): Long = 2L
        override fun source(): BufferedSource = object : Source {
            private val buffer = Buffer().writeUtf8("{}")
            override fun read(sink: Buffer, byteCount: Long): Long = buffer.read(sink, byteCount)
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                closed = true
            }
        }.buffer()
    }

    private fun service(body: ResponseBody, code: Int = 200): Pair<QzxyService, OkHttpClient> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Server Error")
                .body(body)
                .build()
        }.build()
        val api = Retrofit.Builder()
            .baseUrl("https://example.invalid")
            .client(client)
            .build()
            .create(QzxyService::class.java)
        return api to client
    }

    @Test fun `body read failure fails the request instead of escaping the callback`() {
        val (api, client) = service(ThrowingBody())
        try {
            val error = assertThrows(IOException::class.java) {
                runBlocking { api.getWalletSafe() }
            }
            assertEquals("body read failed", error.message)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test fun `http error closes the error body`() {
        val body = TrackingBody()
        val (api, client) = service(body, code = 500)
        try {
            val error = assertThrows(Exception::class.java) {
                runBlocking { api.getWalletSafe() }
            }
            assertEquals("HTTP 500: Server Error", error.message)
            assertTrue("error body must be closed so the connection is released", body.closed)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
