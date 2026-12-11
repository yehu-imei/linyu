package com.hualala.linyu.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit

/**
 * 单行文本：保持固定字号不缩小，放不下时直接从**左侧（开头）省略**。
 *
 * 为什么不用 `TextOverflow.Ellipsis`：
 * 1. 默认省略的是**结尾**，而设备名 `龙川北苑 3号楼南 320房` 的辨识度全在结尾的房号上；
 * 2. 点击「编辑」右侧出现收藏/排序按钮时，如果缩小字号会导致卡片标题突然变小且风格不统一；
 *    直接固定原字号并从左侧省略，既保住末尾房号又保持视觉字号稳定（与 iOS `truncationMode(.head)` 一致）。
 */
@Composable
fun TailEllipsisText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.StartEllipsis
    )
}
