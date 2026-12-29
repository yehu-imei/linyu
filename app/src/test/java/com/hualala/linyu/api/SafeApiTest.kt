package com.hualala.linyu.api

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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import java.io.IOException

class SafeApiTest {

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
