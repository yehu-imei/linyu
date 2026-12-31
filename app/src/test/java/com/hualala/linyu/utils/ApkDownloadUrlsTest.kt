package com.hualala.linyu.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkDownloadUrlsTest {

    private val gitee = "https://gitee.com/yehu-imei/linyu/releases/download/v3.2.4/linyu-v3.2.4.apk"
    private val github = "https://github.com/yehu-imei/linyu/releases/download/v3.2.4/linyu-v3.2.4.apk"

    @Test
    fun `mirror first then github fallback`() {
        assertEquals(listOf(gitee, github), apkDownloadUrls(gitee, github))
    }

    @Test
    fun `no fallback keeps single url`() {
        assertEquals(listOf(github), apkDownloadUrls(github, null))
    }

    @Test
    fun `identical fallback is not retried`() {
        // 镜像地址拼不出来时首选本身就是 GitHub 地址，不能对同一地址重试一遍
        assertEquals(listOf(github), apkDownloadUrls(github, github))
    }

    @Test
    fun `blank fallback is dropped`() {
        assertEquals(listOf(gitee), apkDownloadUrls(gitee, ""))
        assertEquals(listOf(gitee), apkDownloadUrls(gitee, "  "))
    }
}
