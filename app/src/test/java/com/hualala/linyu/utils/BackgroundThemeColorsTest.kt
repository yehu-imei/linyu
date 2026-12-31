package com.hualala.linyu.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BackgroundThemeColorsTest {

    private fun argb(r: Int, g: Int, b: Int, a: Int = 255): Int =
        (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun hueOf(c: Int): Float {
        val r = ((c ushr 16) and 0xFF) / 255f
        val g = ((c ushr 8) and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        if (d == 0f) return 0f
        val h = when (max) {
            r -> 60f * (((g - b) / d) % 6f)
            g -> 60f * (((b - r) / d) + 2f)
            else -> 60f * (((r - g) / d) + 4f)
        }
        return if (h < 0f) h + 360f else h
    }

    private fun hueDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return minOf(d, 360f - d)
    }

    @Test
    fun `extracts multiple dominant colors ordered by pixel share`() {
        val pixels = IntArray(100) { i ->
            when {
                i < 50 -> argb(220, 40, 40)    // 红 50%
                i < 80 -> argb(40, 80, 220)    // 蓝 30%
                i < 95 -> argb(40, 190, 80)    // 绿 15%
                else -> argb(220, 200, 40)     // 黄 5%
            }
        }
        val colors = BackgroundManager.extractThemeColorsFromArgb(pixels, maxColors = 5)
        assertEquals(4, colors.size)
        // 红 ≈ 0°, 蓝 ≈ 230°, 绿 ≈ 135°, 黄 ≈ 55°
        assertTrue(hueDiff(hueOf(colors[0]), 0f) < 25f)
        assertTrue(hueDiff(hueOf(colors[1]), 228f) < 25f)
        assertTrue(hueDiff(hueOf(colors[2]), 136f) < 25f)
        assertTrue(hueDiff(hueOf(colors[3]), 55f) < 25f)
    }

    @Test
    fun `deduplicates nearly identical shades of the same hue`() {
        val pixels = IntArray(100) { i ->
            when {
                i < 30 -> argb(30, 100, 220)
                i < 55 -> argb(35, 105, 225)
                i < 75 -> argb(40, 110, 215)
                i < 90 -> argb(45, 108, 210)
                else -> argb(220, 120, 40) // 橙色
            }
        }
        val colors = BackgroundManager.extractThemeColorsFromArgb(pixels, maxColors = 5)
        assertTrue("Expected distinct orange color included, got $colors", colors.size >= 2)
        // 排在最前的仍是蓝色，紧接着应该是对比鲜明的橙色而不是另一档几乎相同的蓝
        assertTrue(hueDiff(hueOf(colors[0]), 215f) < 25f)
        assertTrue(hueDiff(hueOf(colors[1]), 26f) < 25f)
    }

    @Test
    fun `filters out black white gray and transparent pixels`() {
        val pixels = intArrayOf(
            argb(0, 0, 0),
            argb(255, 255, 255),
            argb(128, 128, 128),
            argb(200, 200, 200),
            argb(220, 40, 40, a = 0)
        )
        assertTrue(BackgroundManager.extractThemeColorsFromArgb(pixels).isEmpty())
    }

    @Test
    fun `handles monochromatic and empty input gracefully`() {
        assertTrue(BackgroundManager.extractThemeColorsFromArgb(IntArray(0)).isEmpty())
        val mono = IntArray(64) { argb(50, 150, 210) }
        val colors = BackgroundManager.extractThemeColorsFromArgb(mono, maxColors = 5)
        assertEquals(1, colors.size)
        assertTrue(hueDiff(hueOf(colors[0]), 202f) < 25f)
    }
}
