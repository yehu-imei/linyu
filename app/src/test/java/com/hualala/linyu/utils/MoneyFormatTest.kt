package com.hualala.linyu.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoneyFormatTest {
    @Test
    fun billAmountsAlwaysDisplayTwoDecimalsOrThreeWhenNeeded() {
        assertEquals("-¥ 1.90", MoneyFormat.billAmount("1.9"))
        assertEquals("-¥ 2.00", MoneyFormat.billAmount("2"))
        assertEquals("-¥ 2.10", MoneyFormat.billAmount("2.100"))
        assertEquals("-¥ 0.125", MoneyFormat.billAmount("0.125"))
    }

    @Test
    fun unknownAmountsAreNotShownAsZero() {
        assertEquals("¥ —", MoneyFormat.billAmount(null))
        assertEquals("¥ —", MoneyFormat.billAmount("NaN"))
    }

    @Test
    fun deductibleAmountRejectsNonFiniteZeroAndNegative() {
        // "NaN"/"Infinity" 能被 toDoubleOrNull 解析出来，只判 null 挡不住
        assertNull(MoneyFormat.deductibleAmount("NaN"))
        assertNull(MoneyFormat.deductibleAmount("Infinity"))
        assertNull(MoneyFormat.deductibleAmount("-Infinity"))
        assertNull(MoneyFormat.deductibleAmount("0"))
        assertNull(MoneyFormat.deductibleAmount("0.000"))
        assertNull(MoneyFormat.deductibleAmount("-1.5"))
        assertNull(MoneyFormat.deductibleAmount(null as String?))
        assertNull(MoneyFormat.deductibleAmount("abc"))
        assertNull(MoneyFormat.deductibleAmount(Double.NaN))
        assertNull(MoneyFormat.deductibleAmount(Double.POSITIVE_INFINITY))
        assertEquals(0.025, MoneyFormat.deductibleAmount("0.025")!!, 0.0)
        assertEquals(5.0, MoneyFormat.deductibleAmount(5.0)!!, 0.0)
    }
}
