package com.hualala.linyu.api

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hualala.linyu.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Gitee 上的镜像仓库。
 *
 * **检查更新仍走 GitHub API**（`api.github.com` 实测能通，0.6 秒），
 * 只有**下载安装包**这一步走这里——GitHub 的 Release 附件在大陆走
 * `objects.githubusercontent.com`，实测只有约 100 KB/s，Gitee 约 2 MB/s。
 */
private const val GITEE_REPO = "yehu-imei/linyu"

/** 发行版里的一个附件（这里主要用 APK） */
data class GithubAsset(
    val name: String,
    /** 浏览器直链，OkHttp 下载也走这个 */
    val downloadUrl: String,
    val sizeBytes: Long
)

/** GitHub 最新 Release 信息 */
data class GithubRelease(
    val tagName: String,
    val name: String,
    val body: String,
    val publishedAt: String,
    val htmlUrl: String,
    val assets: List<GithubAsset> = emptyList(),
    /** 预发布版本。列表里要滤掉，否则发个测试版会提示所有用户更新 */
    val prerelease: Boolean = false
) {
    /** 发行版里的 APK 附件，取第一个 */
    val apkAsset: GithubAsset? get() = assets.firstOrNull { it.name.endsWith(".apk", true) }

    /**
     * Gitee 镜像的下载直链。
     *
     * 不用额外发请求——两边的 tag 和附件名是一致的，直接拼就行：
     *   https://gitee.com/yehu-imei/linyu/releases/download/v2.2.2/linyu-v2.2.2.apk
     *
     * ⚠️ 前提是发版时 Gitee 那边用了**同名 tag、同名附件**。少一个就拼不出来，
     * 调用方要能回落到 [apkAsset] 的 GitHub 地址。
     */
    val giteeApkUrl: String?
        get() {
            val a = apkAsset ?: return null
            if (tagName.isEmpty()) return null
            return "https://gitee.com/$GITEE_REPO/releases/download/$tagName/${a.name}"
        }
}

/** GitHub 仓库信息 */
data class GithubRepoInfo(
    val fullName: String,
    val description: String,
    val stars: Int,
    val ownerLogin: String,
    val ownerAvatar: String,
    val htmlUrl: String
)

/**
 * GitHub 公开 API 客户端（读取本项目的 Release / 仓库信息）。
 *
 * ⚠️ 国内网络访问 api.github.com 可能失败，所有方法失败时返回 null，
 * 调用方应做降级处理（提示用户手动访问仓库）。
 */
object GithubApi {
    private const val BASE = "https://api.github.com"
    private const val REPO = "yehu-imei/linyu"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun request(path: String): Request =
        Request.Builder()
            .url("$BASE$path")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "LinYu-Android")
            .build()

    private suspend fun getJson(path: String): String? = withContext(Dispatchers.IO) {
        try {
            client.newCall(request(path)).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w("GitHub API ${resp.code} $path")
                    return@withContext null
                }
                resp.body?.string()
            }
        } catch (e: Exception) {
            // 国内直连常失败，属预期情况，仅记录不抛出
            AppLogger.w("GitHub API 请求失败 $path: ${e.message}")
            null
        }
    }

    /** 最新 Release；失败返回 null */
    suspend fun fetchLatestRelease(): GithubRelease? {
        val json = getJson("/repos/$REPO/releases/latest") ?: return null
        return try {
            parseRelease(JsonParser.parseString(json).asJsonObject)
        } catch (e: Exception) {
            AppLogger.e("解析 GitHub release 失败", e)
            null
        }
    }

    /**
     * 全部 Release（最新在前，最多 10 条）；失败返回空列表。
     *
     * **滤掉预发布**：调用方拿 `firstOrNull()` 当"最新版"来比对，
     * 不过滤的话，只要发过一个标记为 pre-release 的测试版，所有人都会被提示更新到它。
     */
    suspend fun fetchReleases(): List<GithubRelease> {
        val json = getJson("/repos/$REPO/releases?per_page=10") ?: return emptyList()
        return try {
            JsonParser.parseString(json).asJsonArray
                .mapNotNull { el -> (el as? JsonObject)?.let(::parseRelease) }
                .filterNot { it.prerelease }
        } catch (e: Exception) {
            AppLogger.e("解析 GitHub releases 失败", e)
            emptyList()
        }
    }

    /**
     * 解析一条 Release；tag 为空、或 prerelease 不是布尔（字符串 "true"
     * 这类）时返回 null 滤掉——前者没法比版本/拼下载链，后者若按
     * false 处理会把预发布误报成正式版提示所有人更新。prerelease 为
     * JSON null/缺失仍按 false（既有口径）。
     */
    internal fun parseRelease(o: JsonObject): GithubRelease? {
        if (o.stringOrEmpty("tag_name").isBlank()) return null
        val prereleaseElement = o.get("prerelease")
        if (prereleaseElement != null && !prereleaseElement.isJsonNull &&
            !(prereleaseElement.isJsonPrimitive && prereleaseElement.asJsonPrimitive.isBoolean)
        ) return null
        return GithubRelease(
            tagName = o.stringOrEmpty("tag_name"),
            // Release 没填标题/正文时 GitHub 返回 "name": null / "body": null，
            // 必须按空字符串处理，不能让整条 Release（乃至整个列表）解析失败
            name = o.stringOrEmpty("name"),
            body = o.stringOrEmpty("body"),
            publishedAt = o.stringOrEmpty("published_at"),
            htmlUrl = o.stringOrEmpty("html_url"),
            prerelease = o.booleanOrFalse("prerelease"),
            assets = (o.get("assets") as? JsonArray)?.mapNotNull { el ->
                val a = el as? JsonObject ?: return@mapNotNull null
                val url = a.stringOrNull("browser_download_url")
                val name = a.stringOrNull("name")
                // 没有下载直链的附件直接跳过——没它就没法下载
                if (url.isNullOrEmpty() || name.isNullOrEmpty()) null
                else GithubAsset(name, url, a.longOrZero("size"))
            } ?: emptyList()
        )
    }

    /** 仓库信息；失败返回 null */
    suspend fun fetchRepoInfo(): GithubRepoInfo? {
        val json = getJson("/repos/$REPO") ?: return null
        return try {
            parseRepoInfo(JsonParser.parseString(json).asJsonObject)
        } catch (e: Exception) {
            AppLogger.e("解析 GitHub 仓库信息失败", e)
            null
        }
    }

    internal fun parseRepoInfo(o: JsonObject): GithubRepoInfo {
        val owner = o.get("owner") as? JsonObject
        return GithubRepoInfo(
            fullName = o.stringOrNull("full_name") ?: REPO,
            // 仓库没写简介时 GitHub 返回 "description": null，同上按空字符串处理
            description = o.stringOrEmpty("description"),
            stars = o.intOrZero("stargazers_count"),
            ownerLogin = owner?.stringOrEmpty("login") ?: "",
            ownerAvatar = owner?.stringOrEmpty("avatar_url") ?: "",
            htmlUrl = o.stringOrNull("html_url") ?: "https://github.com/$REPO"
        )
    }

    // Gson 里显式 null 是 JsonNull 而不是 Kotlin null：o.get("name")?.asString
    // 对 "name": null 会在 JsonNull.asString 上抛 UnsupportedOperationException，
    // ?. 挡不住。所以所有字段都先确认是对应类型的 JsonPrimitive 再取值。
    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.stringOrEmpty(key: String): String = stringOrNull(key) ?: ""

    private fun JsonObject.booleanOrFalse(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false

    private fun JsonObject.longOrZero(key: String): Long =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: 0L

    private fun JsonObject.intOrZero(key: String): Int =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0

    /** 仓库主页（降级跳转用，不依赖网络） */
    const val REPO_URL = "https://github.com/$REPO"
}
