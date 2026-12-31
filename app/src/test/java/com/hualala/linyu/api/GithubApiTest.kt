package com.hualala.linyu.api

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GitHub API 把没填的字段返回为显式 JSON null（Release 的 name/body、
 * 仓库的 description）。Gson 里那是 JsonNull 而不是 Kotlin null，
 * 直接 ?.asString 会抛异常并让整个更新检查失败，这里锁住空值处理。
 */
class GithubApiTest {

    private fun parseRelease(json: String): GithubRelease =
        requireNotNull(GithubApi.parseRelease(JsonParser.parseString(json).asJsonObject))

    @Test
    fun `release without title and body still parses`() {
        val release = parseRelease(
            """
            {
              "tag_name": "v3.3.0",
              "name": null,
              "body": null,
              "published_at": "2026-12-29T00:00:00Z",
              "html_url": "https://github.com/yehu-imei/linyu/releases/tag/v3.3.0",
              "prerelease": false,
              "assets": [
                {
                  "name": "linyu-v3.3.0.apk",
                  "browser_download_url": "https://github.com/yehu-imei/linyu/releases/download/v3.3.0/linyu-v3.3.0.apk",
                  "size": 1234567
                }
              ]
            }
            """.trimIndent()
        )
        assertEquals("v3.3.0", release.tagName)
        assertEquals("", release.name)
        assertEquals("", release.body)
        assertFalse(release.prerelease)
        assertEquals("linyu-v3.3.0.apk", release.apkAsset?.name)
        assertEquals(1234567L, release.apkAsset?.sizeBytes)
    }

    @Test
    fun `release with null optional fields falls back to defaults`() {
        val release = parseRelease(
            """
            {
              "tag_name": "v3.3.0",
              "name": null,
              "body": null,
              "published_at": null,
              "html_url": null,
              "prerelease": null,
              "assets": null
            }
            """.trimIndent()
        )
        assertEquals("v3.3.0", release.tagName)
        assertEquals("", release.publishedAt)
        assertEquals("", release.htmlUrl)
        assertFalse(release.prerelease)
        assertTrue(release.assets.isEmpty())
        assertNull(release.apkAsset)
    }

    @Test
    fun `assets with null name or url are skipped and null size defaults to zero`() {
        val release = parseRelease(
            """
            {
              "tag_name": "v3.3.0",
              "assets": [
                {"name": null, "browser_download_url": "https://example.invalid/a.apk", "size": 1},
                {"name": "b.apk", "browser_download_url": null, "size": 2},
                null,
                {"name": "linyu-v3.3.0.apk", "browser_download_url": "https://example.invalid/linyu.apk", "size": null}
              ]
            }
            """.trimIndent()
        )
        assertEquals(1, release.assets.size)
        assertEquals("linyu-v3.3.0.apk", release.assets.single().name)
        assertEquals(0L, release.assets.single().sizeBytes)
    }

    @Test
    fun `release with blank tag or non-boolean prerelease is filtered out`() {
        fun raw(json: String) =
            GithubApi.parseRelease(JsonParser.parseString(json).asJsonObject)
        assertNull(raw("{\"tag_name\": \"\", \"prerelease\": false}"))
        assertNull(raw("{\"tag_name\": null, \"prerelease\": false}"))
        assertNull(raw("{\"prerelease\": false}"))
        // A string "true" must not be read as a stable release.
        assertNull(raw("{\"tag_name\": \"v3.3.0\", \"prerelease\": \"true\"}"))
        assertNull(raw("{\"tag_name\": \"v3.3.0\", \"prerelease\": 1}"))
        assertTrue(raw("{\"tag_name\": \"v3.3.0\", \"prerelease\": true}")?.prerelease == true)
    }

    @Test
    fun `repo info without description still parses`() {
        val repo = GithubApi.parseRepoInfo(
            JsonParser.parseString(
                """
                {
                  "full_name": "yehu-imei/linyu",
                  "description": null,
                  "stargazers_count": 42,
                  "owner": {"login": "yehu-imei", "avatar_url": null},
                  "html_url": "https://github.com/yehu-imei/linyu"
                }
                """.trimIndent()
            ).asJsonObject
        )
        assertEquals("yehu-imei/linyu", repo.fullName)
        assertEquals("", repo.description)
        assertEquals(42, repo.stars)
        assertEquals("yehu-imei", repo.ownerLogin)
        assertEquals("", repo.ownerAvatar)

        val noOwner = GithubApi.parseRepoInfo(
            JsonParser.parseString("""{"description": null, "owner": null}""").asJsonObject
        )
        assertEquals("yehu-imei/linyu", noOwner.fullName)
        assertEquals("", noOwner.description)
        assertEquals(0, noOwner.stars)
        assertEquals("", noOwner.ownerLogin)
        assertEquals("https://github.com/yehu-imei/linyu", noOwner.htmlUrl)
    }
}
