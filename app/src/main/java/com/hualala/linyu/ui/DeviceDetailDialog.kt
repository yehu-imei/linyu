package com.hualala.linyu.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.ui.theme.AppColors
import com.hualala.linyu.utils.MoneyFormat

@Composable
fun DeviceDetailDialog(
    device: DeviceInfo?,
    isActive: Boolean = false,
    isOwner: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    /** 首页直接结束用水；仅蓝牙表、且订单归属当前账号时传入。 */
    onStop: (() -> Unit)? = null,
    /** 「结束并开始」：设备正被别人使用时强制换单；仅「忽略蓝牙占用」插件开启时传入。 */
    onForceStart: (() -> Unit)? = null,
    isFavorite: Boolean = false,
    onFavorite: (() -> Unit)? = null
) {
    if (device == null) return

    var confirmForceStart by remember { mutableStateOf(false) }

    val emoji = device.typeEmoji
    val type = when {
        device.isDrinkingWater -> device.waterTemperature?.let { "饮水（$it）" } ?: "饮水"
        device.typeName == "洗手台" -> "洗漱"
        else -> "沐浴"
    }
    val location = device.displayName
    val startText = if (device.isDrinkingWater) "开始接水" else "开始使用"
    // 蓝牙表：App 内**已支持**，走 BleShowerController。
    // 只是要多提醒一句「手机是网关、别走远」——这是这类设备固有的限制，
    // 用户不知道的话很容易开了水然后就关不上了。
    val isBle = device.needsBluetoothControl

    ScreenCenteredAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // ⚠️ 这里用 emoji，**不要**换成 DeviceGlyph。
                    //
                    // DeviceGlyph 的图标 tint 写死是白色，因为它默认压在设备类型色的
                    // 圆底上（首页那几张卡片都有底色）。而这个标题行**没有底色**——
                    // 白图标直接压在对话框的浅色背景上，等于看不见。
                    Text(emoji, fontSize = 22.sp)
                    Spacer(Modifier.width(6.dp))
                    Text(type, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
                    if (onFavorite != null) {
                        Spacer(Modifier.width(4.dp))
                        FavoriteButton(isFavorite, onFavorite)
                    }
                }
                Text(location, fontSize = 15.sp, color = Color.Gray, fontWeight = FontWeight.Medium)
            }
        },
        text = {
            Column {
                DetailRow("类型", device.typeName)
                DetailRow("SN 码", device.snCode)
                DetailRow("MAC 地址", device.macAddress)
                DetailRow("预扣金额", MoneyFormat.withSymbol(device.withholdMoney))
                DetailRow("状态", if (isActive) "使用中" else "空闲")
                if (isBle) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "使用期间请保持蓝牙开启并留在设备附近，以便结束用水。",
                        fontSize = 13.sp,
                        color = AppColors.TextSecondary,
                        lineHeight = 18.sp
                    )
                }
            }
        },
        confirmButton = {
            val canUse = !isActive || isOwner
            val txt = when {
                isActive && !isOwner -> "占用中"
                isActive -> "恢复使用"
                else -> startText
            }
            Button(onClick = { if (canUse) { onConfirm(); onDismiss() } },
                enabled = canUse,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (canUse) AppColors.Accent else AppColors.TextSecondary
                )) {
                Text(txt)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onForceStart != null) {
                    TextButton(onClick = { confirmForceStart = true }) {
                        Text("结束并开始", color = AppColors.Accent, fontWeight = FontWeight.Medium)
                    }
                }
                // 蓝牙表：允许从首页直接关阀，不必先进用水页——部分项目拿不到订单号，
                // 恢复流程会被挡住，这个按钮是那条路上唯一的出口。
                if (onStop != null && isActive && isOwner) {
                    TextButton(onClick = { onStop(); onDismiss() }) {
                        Text("结束用水", color = AppColors.Warning, fontWeight = FontWeight.Medium)
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )

    // 「结束并开始」会先通过蓝牙关闭当前阀门，必须二次确认——点错了会把正在用水的人直接停掉，
    // 没有撤销入口；设备上的消费记录不会由本机代为结算，而是在后续连接时补结算。
    if (confirmForceStart) {
        AlertDialog(
            onDismissRequest = { confirmForceStart = false },
            title = { Text("结束当前用水并重新开启？") },
            text = {
                Text(
                    "这会立即通过蓝牙关闭该设备阀门，确认回到空闲后开始你的计费。" +
                        "若现场确实有人正在用水，对方出水会被直接中断。请确认现场无人使用后再继续。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmForceStart = false
                    onForceStart?.invoke()
                    onDismiss()
                }) { Text("结束并开始", color = AppColors.Warning, fontWeight = FontWeight.Medium) }
            },
            dismissButton = {
                TextButton(onClick = { confirmForceStart = false }) { Text("取消") }
            }
        )
    }
}

@Composable
fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
