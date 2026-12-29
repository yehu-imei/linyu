package com.hualala.linyu.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

/**
 * 自定义背景图片的读写与缓存。
 *
 * 支持两套**互相独立**的背景：
 * - [SCOPE_HOME]   ：首页 / 账单 / 我的
 * - [SCOPE_SHOWER] ：使用页（洗澡中）
 *
 * 性能要点：
 * - 存图时按最大边 [MAX_DIM] 缩放，避免 4000×3000 大图占内存，并一次性完成内存缓存与主题色提取
 * - 组合期优先走 [peekCached] 零磁盘 I/O 读取，未命中时在 IO 线程解码
 */
object BackgroundManager {
    const val SCOPE_HOME = "home"
    const val SCOPE_SHOWER = "shower"

    private const val MAX_DIM = 2560 // 背景最大边（px）

    // 每套背景各自缓存
    private val cache = HashMap<String, ImageBitmap?>()
    private val cacheStamp = HashMap<String, Long>()
    private val themeColorCache = HashMap<String, Int?>()
    private var pluginDataVersion = 0
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun imageFile(context: Context, scope: String): File =
        File(context.filesDir, "background_$scope.jpg")

    fun hasImage(context: Context, scope: String): Boolean = imageFile(context, scope).exists()

    /** 纯内存命中查询，不在主线程触发 File.exists / lastModified 磁盘系统调用 */
    @Synchronized
    fun peekCached(scope: String): ImageBitmap? = cache[scope]

    /** 启动阶段后台预热已启用的自定义背景，不阻塞首帧 */
    fun preloadEnabledAsync(context: Context) {
        val appCtx = context.applicationContext
        val homeEnabled = BackgroundState.config(SCOPE_HOME).enabled
        val showerEnabled = BackgroundState.config(SCOPE_SHOWER).enabled
        if (!homeEnabled && !showerEnabled) return
        preloadScope.launch {
            if (homeEnabled) loadBitmap(appCtx, SCOPE_HOME)
            if (showerEnabled) loadBitmap(appCtx, SCOPE_SHOWER)
        }
    }

    /** 从相册 Uri 复制到私有目录（自动缩放，并顺带更新内存缓存与提取主题色，避免重复解码 3 次） */
    suspend fun saveFromUri(context: Context, uri: Uri, scope: String): Boolean {
        // 相册解码在 IO 线程上，卸载后不得把正在处理的旧图写回来。
        val version = synchronized(this) { pluginDataVersion }
        return withContext(Dispatchers.IO) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext false
                val bmp = decodeScaled(bytes, MAX_DIM) ?: return@withContext false
                val extractedColor = extractThemeColorFromBitmap(bmp)
                var retainedInCache = false
                try {
                    val file = imageFile(context, scope)
                    synchronized(this@BackgroundManager) {
                        if (version != pluginDataVersion) return@withContext false
                        file.outputStream().use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                        }
                        cache[scope] = bmp.asImageBitmap()
                        cacheStamp[scope] = file.lastModified()
                        themeColorCache[scope] = extractedColor
                        retainedInCache = true
                    }
                    true
                } finally {
                    if (!retainedInCache) bmp.recycle()
                }
            } catch (e: Exception) {
                AppLogger.e("保存自定义背景失败($scope)", e)
                false
            }
        }
    }

    /** 加载背景图（带缓存，避免每帧解码） */
    @Synchronized
    fun loadBitmap(context: Context, scope: String): ImageBitmap? {
        val f = imageFile(context, scope)
        if (!f.exists()) {
            cache[scope] = null
            themeColorCache.remove(scope)
            return null
        }
        val stamp = f.lastModified()
        cache[scope]?.let { if (cacheStamp[scope] == stamp) return it }
        return try {
            BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap()?.also {
                cache[scope] = it
                cacheStamp[scope] = stamp
            }
        } catch (e: Exception) {
            AppLogger.e("加载自定义背景失败($scope)", e)
            null
        }
    }

    @Synchronized
    fun clear(context: Context, scope: String): Boolean {
        val removed = runCatching {
            val image = imageFile(context, scope)
            !image.exists() || image.delete()
        }.getOrDefault(false)
        if (removed) {
            cache.remove(scope)
            cacheStamp.remove(scope)
            themeColorCache.remove(scope)
        }
        return removed
    }

    @Synchronized
    internal fun clearPluginData(context: Context): Boolean {
        pluginDataVersion++
        val homeRemoved = clear(context, SCOPE_HOME)
        val showerRemoved = clear(context, SCOPE_SHOWER)
        if (!homeRemoved || !showerRemoved) return false
        PrefsHelper.clearBackgroundOptions()
        BackgroundState.refresh()
        BackgroundState.notifyImageChanged()
        return true
    }

    /**
     * 从当前背景图提取「UI 可用的主题色」。
     *
     * 做法：缩到 48×48 → 颜色量化统计 → 过滤过暗/过亮/过灰 → 取占比最高的 →
     * 再把饱和度/亮度夹到适合 UI 的范围（不直接使用原图颜色）。
     * 失败返回 null。
     */
    fun extractThemeColor(context: Context, scope: String): Int? {
        synchronized(this) {
            if (themeColorCache.containsKey(scope)) return themeColorCache[scope]
        }
        val f = imageFile(context, scope)
        if (!f.exists()) return null
        return try {
            val src = BitmapFactory.decodeFile(f.absolutePath) ?: return null
            val color = try {
                extractThemeColorFromBitmap(src)
            } finally {
                src.recycle()
            }
            synchronized(this) { themeColorCache[scope] = color }
            color
        } catch (e: Exception) {
            AppLogger.e("提取主题色失败", e)
            null
        }
    }

    private fun extractThemeColorFromBitmap(src: Bitmap): Int? = try {
        val small = Bitmap.createScaledBitmap(src, 48, 48, true)
        val pixels = IntArray(48 * 48)
        small.getPixels(pixels, 0, 48, 0, 0, 48, 48)
        if (small !== src) small.recycle()

        // 每通道按 32 一档量化后统计
        val counts = HashMap<Int, Int>()
        for (p in pixels) {
            val q = android.graphics.Color.rgb(
                (android.graphics.Color.red(p) / 32) * 32,
                (android.graphics.Color.green(p) / 32) * 32,
                (android.graphics.Color.blue(p) / 32) * 32
            )
            counts[q] = (counts[q] ?: 0) + 1
        }

        val hsv = FloatArray(3)
        val best = counts.entries
            .filter { (c, _) ->
                android.graphics.Color.colorToHSV(c, hsv)
                hsv[1] > 0.15f && hsv[2] > 0.20f && hsv[2] < 0.95f
            }
            .maxByOrNull { it.value }?.key ?: return null

        // 调整到适合 UI 的饱和度 / 亮度
        android.graphics.Color.colorToHSV(best, hsv)
        hsv[1] = hsv[1].coerceIn(0.35f, 0.75f)
        hsv[2] = hsv[2].coerceIn(0.45f, 0.85f)
        android.graphics.Color.HSVToColor(hsv)
    } catch (e: Exception) {
        AppLogger.e("提取主题色失败", e)
        null
    }

    private fun decodeScaled(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null

        // ⚠️ BitmapFactory 不看 EXIF：竖拍的相机照片很多是横向存储 +
        // `Orientation=6/8`，不旋转直接用就是横过来的。而且 [saveFromUri] 会把
        // 解码结果重编码成 JPEG 存进私有目录（不带 EXIF），方向信息一旦丢掉，
        // 之后 [loadBitmap] 再怎么读也救不回来——所以必须在存图这一步就转正。
        // 处理方式与扫码相册解码（QrScanActivity.loadBitmapForDecode）保持一致：
        // 用框架自带的 `android.media.ExifInterface`（API 24+，minSdk 26 够用），
        // 只处理 90/180/270 旋转。旋转只是交换宽高，最大边不变，采样结果仍满足 [MAX_DIM]。
        val degrees = exifRotationDegrees(bytes)
        if (degrees == 0) return decoded
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return try {
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } catch (e: OutOfMemoryError) {
            // 旋转要再分配一张同尺寸位图，低内存时可能 OOM。
            // 降级存未旋转图：方向不对也比崩掉/存图失败强。
            AppLogger.w("背景图旋转内存不足，降级保存未旋转图")
            decoded
        }
    }

    private fun exifRotationDegrees(bytes: ByteArray): Int {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return rotationDegreesForOrientation(orientation)
    }

    /** EXIF Orientation → 需要顺时针旋转的角度；与扫码处一致，只认 90/180/270 三种旋转。 */
    internal fun rotationDegreesForOrientation(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }
}
