package com.hualala.linyu.utils

import java.util.Locale

/**
 * 金额显示的统一格式化。
 *
 * ## 为什么不能再用 `%.2f`
 *
 * 服务端金额以**厘**（0.001 元）为单位传输——蓝牙结算返回 `upMoney=25` 就是 ¥0.025，
 * 账单里也写着 `0.025`。用 `%.2f` 会把它四舍五入成 `¥0.03`，用户看到账单是 0.025、
 * 提示却写 0.03，会以为多扣了钱（2026-09-30 实测反馈）。
 *
 * 所以统一保留 **3 位小数**（精度到厘）；**末位为 0 时收敛为 2 位**——有些学校的
 * 消费精度只到分，金额常年是 `5.000`、`10.150` 这种，硬留 3 位会多一个无意义的 0。
 */
object MoneyFormat {

    /** 金额数字（不带货币符号）：`0.025` → `"0.025"`，`5.0` → `"5.00"` */
    fun format(value: Double): String {
        val s = String.format(Locale.ROOT, "%.3f", value)
        return if (s.endsWith('0')) s.dropLast(1) else s
    }

    fun formatOrNull(value: String?): String? =
        value?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(::format)

    /** 消费记录的金额文案。服务端缺少金额时保留未知状态。 */
    fun billAmount(value: String?): String {
        val amount = value?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return "¥ —"
        return if (amount < 0) "¥ ${format(-amount)}" else "-¥ ${format(amount)}"
    }

    /**
     * 可代扣金额：有限且大于 0 才算数，否则一律当「金额无法确认」。
     *
     * ⚠️ `"NaN".toDoubleOrNull()` 返回的是 NaN 而不是 null，`"Infinity"` 同理——
     * 只判 null 会把 ¥NaN 显示到代扣确认弹窗上且确认按钮可点。
     * 0 元和负数也不是一笔可代扣的账单，同样挡下。
     */
    fun deductibleAmount(value: Double?): Double? =
        value?.takeIf { it.isFinite() && it > 0 }

    fun deductibleAmount(value: String?): Double? =
        deductibleAmount(value?.toDoubleOrNull())

    /** 带 ¥ 前缀：`0.025` → `"¥0.025"` */
    fun withSymbol(value: Double): String = "¥${format(value)}"

    /** 厘 → 元。服务端 `upMoney` / `preDeductMoney` 等整数字段的单位是厘 */
    fun milliToYuan(milli: Int?): Double? = milli?.let { it / 1000.0 }
}
