package com.hualala.linyu.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hualala.linyu.data.InstalledPlugins
import com.hualala.linyu.utils.BackgroundManager
import com.hualala.linyu.utils.BackgroundState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 全局自定义背景层：绘制在 App 最底层。
 *
 * @param scope [BackgroundManager.SCOPE_HOME]（首页/账单/我的）或 SCOPE_SHOWER（使用页）
 *
 * 只负责「图片 + 透明度 + 模糊 + 亮度」，不参与主题逻辑；
 * 优先走内存缓存，未命中时在 IO 线程解码，避免主线程卡顿。
 */
@Composable
fun AppBackgroundLayer(scope: String) {
    if (InstalledPlugins.BACKGROUND !in installedPluginIds()) return
    val cfg = BackgroundState.config(scope)
    if (!cfg.enabled) return

    val context = LocalContext.current
    val version = BackgroundState.imageVersion
    var bitmap by remember(version, scope) {
        mutableStateOf(BackgroundManager.peekCached(scope))
    }
    LaunchedEffect(version, scope) {
        if (bitmap == null) {
            bitmap = withContext(Dispatchers.IO) {
                BackgroundManager.loadBitmap(context, scope)
            }
        }
    }
    val currentBitmap = bitmap ?: return

    // 亮度：用 ColorMatrix 缩放 RGB 通道（1.0 = 原始亮度）
    val brightnessMatrix = remember(cfg.brightness) {
        ColorMatrix().apply {
            val b = cfg.brightness
            setToScale(b, b, b, 1f)
        }
    }

    Image(
        bitmap = currentBitmap,
        contentDescription = null,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = cfg.opacity }
            .let { if (cfg.blur > 0f) it.blur(cfg.blur.dp) else it }, // Android 12+ 生效，blur=0 时不挂额外离屏层
        contentScale = ContentScale.Crop,
        colorFilter = ColorFilter.colorMatrix(brightnessMatrix)
    )
}
