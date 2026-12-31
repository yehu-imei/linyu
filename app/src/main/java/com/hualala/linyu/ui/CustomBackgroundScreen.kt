package com.hualala.linyu.ui

import android.os.Build
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import com.hualala.linyu.ui.theme.AppColors
import com.hualala.linyu.utils.BackgroundManager
import com.hualala.linyu.utils.BackgroundState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.LaunchedEffect
import com.hualala.linyu.utils.PrefsHelper

/**
 * 自定义背景设置页（全屏）。
 *
 * 「主页」（首页/账单/我的）与「使用页」是**两套互相独立**的背景，
 * 顶部可切换当前编辑哪一套。
 *
 * ⚠️ 只负责"背景图片 + 效果"，**不包含任何深色/浅色模式控件**，与主题切换完全解耦。
 */
@Composable
fun CustomBackgroundScreen(onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 记住上次在看哪个范围（home / shower），退出重进不再复位到「主页」
    var bgScope by remember {
        mutableStateOf(PrefsHelper.backgroundScope.ifEmpty { BackgroundManager.SCOPE_HOME })
    }
    LaunchedEffect(bgScope) { PrefsHelper.backgroundScope = bgScope }
    DisposableEffect(bgScope) {
        onDispose { BackgroundState.commit(bgScope) }
    }
    val cfg = BackgroundState.config(bgScope)

    var preview by remember(bgScope, BackgroundState.imageVersion) {
        mutableStateOf(BackgroundManager.peekCached(bgScope))
    }
    var extractedColors by remember(bgScope, BackgroundState.imageVersion) {
        mutableStateOf(BackgroundManager.peekThemeColors(bgScope))
    }
    LaunchedEffect(bgScope, BackgroundState.imageVersion) {
        // 入口快照：协程里再读 bgScope，切页后会把另一套的图读进当前预览
        val targetScope = bgScope
        if (preview == null) {
            val loaded = withContext(Dispatchers.IO) {
                BackgroundManager.loadBitmap(context, targetScope)
            }
            if (bgScope == targetScope) preview = loaded
        }
        if (targetScope == BackgroundManager.SCOPE_HOME) {
            if (extractedColors.isEmpty()) {
                val colors = withContext(Dispatchers.IO) {
                    if (BackgroundManager.hasImage(context, targetScope)) {
                        BackgroundManager.extractThemeColors(context, targetScope)
                    } else {
                        emptyList()
                    }
                }
                if (bgScope == targetScope) extractedColors = colors
            }
        } else {
            extractedColors = emptyList()
        }
    }
    var showResetConfirm by remember { mutableStateOf(false) }
    // 恢复默认确认的是打开弹窗时那一套，弹窗期间切页不能串套
    var resetScope by remember { mutableStateOf(bgScope) }
    // 选图入口快照：点「选择背景图片」时编辑的是哪一套，保存就落到哪一套。
    // 以前协程里现读 bgScope，保存中（大图解码慢）切到另一页，
    // 图片和效果参数会整套串到另一页上。
    var pendingPickScope by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val targetScope = pendingPickScope ?: bgScope
        pendingPickScope = null
        if (uri != null) {
            scope.launch {
                if (BackgroundManager.saveFromUri(context, uri, targetScope)) {
                    // 预览只在还停留在目标页时才刷新，免得把目标页的图显示到另一页
                    if (bgScope == targetScope) {
                        preview = BackgroundManager.peekCached(targetScope)
                            ?: withContext(Dispatchers.IO) {
                                BackgroundManager.loadBitmap(context, targetScope)
                            }
                    }
                    BackgroundState.setEnabled(targetScope, true)
                    // 换图后把三个效果参数重置为默认：透明度 100% / 模糊 0 / 亮度 100%，
                    // 否则会沿用它上一张图调过的参数，新图看着"莫名其妙变暗/变糊"
                    BackgroundState.setOpacity(targetScope, BackgroundState.DEFAULT_OPACITY)
                    BackgroundState.setBlur(targetScope, BackgroundState.DEFAULT_BLUR)
                    BackgroundState.setBrightness(targetScope, BackgroundState.DEFAULT_BRIGHTNESS)
                    if (targetScope == BackgroundManager.SCOPE_HOME) {
                        val colors = withContext(Dispatchers.IO) {
                            BackgroundManager.extractThemeColors(context, targetScope)
                        }
                        if (bgScope == targetScope) {
                            extractedColors = colors
                        }
                        BackgroundState.setThemeColor(targetScope, colors.firstOrNull())
                    }
                    BackgroundState.notifyImageChanged() // 让全局背景层重新取图
                }
            }
        }
    }

    val hostView = LocalView.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogView = LocalView.current
        val window = (dialogView.parent as? DialogWindowProvider)?.window
        @Suppress("DEPRECATION")
        SideEffect {
            if (window != null) {
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                window.setDimAmount(0f)
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isStatusBarContrastEnforced = false
                    window.isNavigationBarContrastEnforced = false
                }
                ViewCompat.getWindowInsetsController(hostView)?.let { hostBars ->
                    val dialogBars = WindowCompat.getInsetsController(window, dialogView)
                    dialogBars.isAppearanceLightStatusBars = hostBars.isAppearanceLightStatusBars
                    dialogBars.isAppearanceLightNavigationBars = hostBars.isAppearanceLightNavigationBars
                }
            }
        }
        Surface(Modifier.fillMaxSize(), color = AppColors.SolidSurface) {
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                    .verticalScroll(rememberScrollState()).padding(20.dp)
            ) {
                // 顶栏
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = AppColors.TextPrimary)
                    }
                    Text("自定义背景", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        color = AppColors.TextPrimary)
                }
                Spacer(Modifier.height(12.dp))

                // 页面切换：主页 / 使用页（两套独立背景）
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ScopeChip("主页", bgScope == BackgroundManager.SCOPE_HOME,
                        Modifier.weight(1f)) { bgScope = BackgroundManager.SCOPE_HOME }
                    ScopeChip("使用页", bgScope == BackgroundManager.SCOPE_SHOWER,
                        Modifier.weight(1f)) { bgScope = BackgroundManager.SCOPE_SHOWER }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (bgScope == BackgroundManager.SCOPE_HOME) "应用于：首页 / 账单 / 我的"
                    else "应用于：洗澡中的使用页",
                    color = AppColors.TextSecondary, fontSize = 12.sp
                )
                Spacer(Modifier.height(14.dp))

                // 预览区：背景 + 模拟卡片，直观感受可读性
                Box(
                    Modifier.fillMaxWidth().height(200.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(AppColors.Background),
                    contentAlignment = Alignment.Center
                ) {
                    if (preview != null) {
                        val previewBrightnessMatrix = remember(cfg.brightness) {
                            ColorMatrix().apply {
                                val b = cfg.brightness
                                setToScale(b, b, b, 1f)
                            }
                        }
                        Image(
                            bitmap = preview!!,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize()
                                .graphicsLayer { alpha = cfg.opacity }
                                .let { if (cfg.blur > 0f) it.blur(cfg.blur.dp) else it },
                            contentScale = ContentScale.Crop,
                            // 亮度：与全局背景层保持一致，预览即所得
                            colorFilter = ColorFilter.colorMatrix(previewBrightnessMatrix)
                        )
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = AppColors.Card,
                            border = BorderStroke(0.8.dp, AppColors.Border),
                            modifier = Modifier.fillMaxWidth(0.7f).padding(16.dp)
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier.width(4.dp).height(14.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(AppColors.Accent)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("示例卡片", fontWeight = FontWeight.SemiBold,
                                        color = AppColors.TextPrimary, fontSize = 14.sp)
                                }
                                Spacer(Modifier.height(4.dp))
                                Text("文字在背景上的可读性效果", color = AppColors.TextSecondary, fontSize = 12.sp)
                            }
                        }
                    } else {
                        Text("未设置背景", color = AppColors.TextSecondary)
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 选择 / 更换图片（存到当前选中的那套）
                Button(
                    onClick = {
                        pendingPickScope = bgScope
                        picker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Accent)
                ) { Text(if (preview == null) "选择背景图片" else "更换背景图片") }

                // 效果调节（有背景时才显示）
                if (preview != null) {
                    Spacer(Modifier.height(20.dp))

                    // 自动提取的主题色（仅主页生效，单行右侧展示可点选色块）
                    if (bgScope == BackgroundManager.SCOPE_HOME) {
                        val tc = cfg.themeColor
                        val palette = remember(extractedColors, tc) {
                            if (tc != null && tc !in extractedColors) listOf(tc) + extractedColors
                            else extractedColors
                        }
                        if (palette.isNotEmpty()) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("主题色", color = AppColors.TextSecondary, fontSize = 13.sp)
                                Spacer(Modifier.width(12.dp))
                                Row(
                                    Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    palette.forEach { colorInt ->
                                        val selected = tc == colorInt
                                        Box(
                                            Modifier
                                                .size(30.dp)
                                                .clip(CircleShape)
                                                .border(
                                                    width = if (selected) 2.dp else 1.dp,
                                                    color = if (selected) AppColors.TextPrimary
                                                    else AppColors.Border,
                                                    shape = CircleShape
                                                )
                                                .clickable { BackgroundState.setThemeColor(bgScope, colorInt) }
                                                .padding(3.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Box(
                                                Modifier.fillMaxSize().clip(CircleShape)
                                                    .background(Color(colorInt)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (selected) {
                                                    Icon(
                                                        Icons.Default.Check,
                                                        contentDescription = "已选中",
                                                        tint = Color.White,
                                                        modifier = Modifier.size(14.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }
                    }

                    SliderRow(
                        label = "透明度",
                        value = cfg.opacity,
                        range = 0.2f..1.0f,
                        display = { "%.0f%%".format(it * 100) },
                        onChange = { BackgroundState.previewOpacity(bgScope, it) },
                        onChangeFinished = { BackgroundState.commit(bgScope) }
                    )
                    SliderRow(
                        label = "模糊度",
                        value = cfg.blur,
                        range = 0f..20f,
                        display = { "%.0f".format(it) },
                        onChange = { BackgroundState.previewBlur(bgScope, it) },
                        onChangeFinished = { BackgroundState.commit(bgScope) }
                    )
                    SliderRow(
                        label = "亮度",
                        value = cfg.brightness,
                        range = 0.4f..1.5f,
                        display = { "%.0f%%".format(it * 100) },
                        onChange = { BackgroundState.previewBrightness(bgScope, it) },
                        onChangeFinished = { BackgroundState.commit(bgScope) }
                    )
                }

                Spacer(Modifier.height(24.dp))

                Button(
                    onClick = { resetScope = bgScope; showResetConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.Danger,
                        contentColor = Color.White
                    )
                ) { Text("恢复默认背景（仅当前页面）") }

                Spacer(Modifier.height(60.dp))
            }
        }
    }

    if (showResetConfirm) {
        ScreenCenteredAlertDialog(
            onDismissRequest = { showResetConfirm = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = AppColors.SolidSurface,
            title = { Text("恢复默认背景？", fontWeight = FontWeight.Bold) },
            text = { Text("这将移除当前页面的自定义背景",
                color = AppColors.TextSecondary) },
            confirmButton = {
                Button(onClick = {
                    val targetScope = resetScope
                    BackgroundManager.clear(context, targetScope)
                    BackgroundState.setEnabled(targetScope, false)
                    BackgroundState.setThemeColor(targetScope, null)
                    BackgroundState.notifyImageChanged()
                    if (bgScope == targetScope) {
                        preview = null
                        extractedColors = emptyList()
                    }
                    showResetConfirm = false
                }) { Text("恢复默认") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("取消") }
            }
        )
    }
}

/** 主页 / 使用页 切换按钮 */
@Composable
private fun ScopeChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) AppColors.Accent else AppColors.Card,
        border = BorderStroke(0.8.dp, AppColors.Border)
    ) {
        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                color = if (selected) Color.White else AppColors.TextPrimary)
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    display: (Float) -> String,
    onChange: (Float) -> Unit,
    onChangeFinished: () -> Unit = {}
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = AppColors.TextSecondary, fontSize = 13.sp)
            Text(display(value), color = AppColors.TextPrimary, fontSize = 13.sp)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onChangeFinished,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = AppColors.Accent,
                activeTrackColor = AppColors.Accent
            )
        )
    }
}
