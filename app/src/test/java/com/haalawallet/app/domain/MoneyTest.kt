package com.haalawallet.app.domain

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MoneyTest {
    @Test
    fun parseAndFormatRoundTripScale2() {
        assertEquals(123_456L, MoneyParser.parseMinorUnits("1234.56"))
        assertEquals(1L, MoneyParser.parseMinorUnits("0.01"))
        assertEquals(0L, MoneyParser.parseMinorUnits("0.00", allowZero = true))
        assertEquals(9_999_999_999L, MoneyParser.parseMinorUnits("99999999.99"))
        assertEquals("1,234.56 LKR", MoneyParser.formatMinorUnits(123_456, locale = Locale.US, currencyCode = "LKR"))
        assertEquals("0.01", MoneyParser.formatMinorUnits(1, locale = Locale.US))
        assertEquals("-1,234.56", MoneyParser.formatMinorUnits(-123_456, locale = Locale.US))
        assertEquals("99,999,999.99", MoneyParser.formatMinorUnits(9_999_999_999, locale = Locale.US))
        assertEquals("999,999,999.99", MoneyParser.formatMinorUnits(99_999_999_999, locale = Locale.US))
    }

    @Test
    fun parseRejectsInvalidAndExtraFractionDigits() {
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("  ") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("-5.00") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("0") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("12.345") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("abc") }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MoneyParser.parseMinorUnits("1e3") }
        assertThrows(
            DomainException.TransactionLimitExceeded::class.java
        ) { MoneyParser.parseMinorUnits("100000000.00") }
        assertThrows(
            DomainException.Validation.InvalidAmount::class.java
        ) { MoneyParser.parseMinorUnits("1.2", scale = 0) }
        assertEquals(1L, MoneyParser.parseMinorUnits("1", scale = 0))
        assertEquals(1_234L, MoneyParser.parseMinorUnits("1.234", scale = 3))
    }

    @Test
    fun checkedOperationsNeverWrap() {
        assertEquals(Long.MAX_VALUE, MoneyMath.add(Long.MAX_VALUE - 1, 1))
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.add(Long.MAX_VALUE, 1) }
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.subtract(Long.MIN_VALUE, 1) }
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.multiply(Long.MAX_VALUE, 2) }
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.negate(Long.MIN_VALUE) }
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.abs(Long.MIN_VALUE) }
        assertEquals(Long.MAX_VALUE, MoneyMath.abs(Long.MIN_VALUE + 1))
        assertThrows(DomainException.AmountOverflow::class.java) {
            MoneyMath.sum(listOf(Long.MAX_VALUE - 1, 1, 1))
        }
    }

    @Test
    fun v1LimitsAreExact() {
        assertEquals(MinorUnits.of(9_999_999_999L), MinorUnits.parse("99999999.99"))
        assertThrows(DomainException.TransactionLimitExceeded::class.java) { MinorUnits.of(10_000_000_000L) }
        MoneyMath.enforceBalanceLimit(99_999_999_999L)
        assertThrows(
            DomainException.BalanceLimitExceeded::class.java
        ) { MoneyMath.enforceBalanceLimit(100_000_000_000L) }
        assertThrows(DomainException.AmountOverflow::class.java) { MoneyMath.enforceBalanceLimit(-1L) }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MinorUnits.of(0L) }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) { MinorUnits.of(Long.MIN_VALUE) }
    }

    @Test
    fun exactMinorUnitParsingForBackup() {
        assertEquals(9_999_999_999L, MoneyParser.parseExactMinorUnits("9999999999"))
        assertThrows(DomainException.Validation.InvalidAmount::class.java) {
            MoneyParser.parseExactMinorUnits("123.45")
        }
        assertThrows(DomainException.Validation.InvalidAmount::class.java) {
            MoneyParser.parseExactMinorUnits("-1")
        }
        assertThrows(DomainException.AmountOverflow::class.java) {
            MoneyParser.parseExactMinorUnits("9223372036854775808")
        }
        assertThrows(DomainException.TransactionLimitExceeded::class.java) {
            MoneyParser.parseExactMinorUnits("10000000000")
        }
    }

    @Test
    fun formatSupportsGenericScalesAndGroupingToggle() {
        assertEquals("1.234", MoneyParser.formatMinorUnits(1234, scale = 3, locale = Locale.US))
        assertEquals("1", MoneyParser.formatMinorUnits(1, scale = 0, locale = Locale.US))
        assertEquals("123456.78", MoneyParser.formatMinorUnits(12345678, locale = Locale.US, grouping = false))
    }
}
