package com.haalawallet.app.domain

import java.math.BigDecimal
import java.text.DecimalFormatSymbols
import java.util.Locale

const val SUPPORTED_CURRENCY_CODE = "LKR"
const val SUPPORTED_CURRENCY_SCALE = 2
const val MAX_TRANSACTION_MINOR = 9_999_999_999L
const val MAX_ACCOUNT_BALANCE_MINOR = 99_999_999_999L

private val DECIMAL_PATTERN = Regex("\\d+(\\.\\d+)?")
private val INTEGER_PATTERN = Regex("\\d+")

/** Integer minor-unit money value. Never stores or derives money from floating point. */
@JvmInline
value class MinorUnits(val value: Long) {
    init {
        require(value > 0) { "Minor units must be positive" }
    }

    companion object {
        fun of(value: Long): MinorUnits {
            if (value <= 0L) throw DomainException.Validation.InvalidAmount("Amount must be positive: $value")
            if (value > MAX_TRANSACTION_MINOR) throw DomainException.TransactionLimitExceeded(value)
            return MinorUnits(value)
        }

        fun parse(input: String, scale: Int = SUPPORTED_CURRENCY_SCALE): MinorUnits {
            val parsed = MoneyParser.parseMinorUnits(input, scale, allowZero = false)
            return of(parsed)
        }
    }
}

object MoneyMath {
    fun add(a: Long, b: Long): Long = try {
        Math.addExact(a, b)
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("add($a, $b)").causedBy(e)
    }

    fun subtract(a: Long, b: Long): Long = try {
        Math.subtractExact(a, b)
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("subtract($a, $b)").causedBy(e)
    }

    fun multiply(a: Long, b: Long): Long = try {
        Math.multiplyExact(a, b)
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("multiply($a, $b)").causedBy(e)
    }

    fun negate(a: Long): Long = try {
        Math.negateExact(a)
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("negate($a)").causedBy(e)
    }

    fun abs(a: Long): Long = when {
        a >= 0L -> a
        a == Long.MIN_VALUE -> throw DomainException.AmountOverflow("abs(Long.MIN_VALUE)")
        else -> negate(a)
    }

    fun sum(values: Iterable<Long>): Long {
        var total = 0L
        for (value in values) total = add(total, value)
        return total
    }

    fun enforceTransactionLimit(amountMinor: Long) {
        if (amountMinor <= 0L) throw DomainException.Validation.InvalidAmount("Amount must be positive: $amountMinor")
        if (amountMinor > MAX_TRANSACTION_MINOR) throw DomainException.TransactionLimitExceeded(amountMinor)
    }

    fun enforceBalanceLimit(balanceMinor: Long) {
        if (balanceMinor > MAX_ACCOUNT_BALANCE_MINOR) throw DomainException.BalanceLimitExceeded(balanceMinor)
        if (balanceMinor < 0L) throw DomainException.AmountOverflow("negative balance: $balanceMinor")
    }
}

object MoneyParser {
    /**
     * Parses a decimal major-unit string into exact integer minor units using BigDecimal.
     * Rejects zero when [allowZero] is false, extra fractional digits, blank/non-digit input,
     * and values that overflow Long or exceed [MAX_TRANSACTION_MINOR].
     */
    fun parseMinorUnits(input: String, scale: Int = SUPPORTED_CURRENCY_SCALE, allowZero: Boolean = false): Long {
        if (scale !in 0..4) throw DomainException.CurrencyScaleMismatch("Unsupported scale: $scale")
        val trimmed = input.trim()
        requireDecimalFormat(trimmed, input, scale)
        val scaled = scaleBigDecimal(trimmed, input, scale)
        validateScaledPrecision(scaled, input, scale)
        val minor = toExactLong(scaled, input, scale)
        validateMinorResult(minor, allowZero)
        return minor
    }

    /** Strict parsing of an exact integer minor-unit string (used by backup restore). */
    fun parseExactMinorUnits(input: String): Long {
        val trimmed = input.trim()
        if (!trimmed.matches(INTEGER_PATTERN)) {
            throw DomainException.Validation.InvalidAmount("Invalid minor-unit integer: $input")
        }
        val value = trimmed.toLongOrNull() ?: throw DomainException.AmountOverflow("parseExactMinorUnits($input)")
        MoneyMath.enforceTransactionLimit(value)
        return value
    }

    /**
     * Formats exact minor units without converting through Double/Float.
     * Negative values (derived net display) keep their sign.
     */
    fun formatMinorUnits(
        minor: Long,
        scale: Int = SUPPORTED_CURRENCY_SCALE,
        locale: Locale = Locale.getDefault(),
        grouping: Boolean = true,
        currencyCode: String? = null
    ): String {
        if (scale !in 0..4) throw DomainException.CurrencyScaleMismatch("Unsupported scale: $scale")
        val symbols = DecimalFormatSymbols(locale)
        val negative = minor < 0
        val digits = MoneyMath.abs(minor).toString()
        val padded = if (scale == 0) digits else digits.padStart(scale + 1, '0')
        val whole = padded.substring(0, padded.length - scale)
        val fraction = if (scale == 0) "" else padded.substring(padded.length - scale)
        val groupedWhole = if (grouping) groupWholeDigits(whole, symbols.groupingSeparator) else whole
        val number = if (scale == 0) groupedWhole else groupedWhole + symbols.decimalSeparator + fraction
        val signed = if (negative) symbols.minusSign + number else number
        return if (currencyCode == null) signed else "$signed $currencyCode"
    }

    private fun requireDecimalFormat(trimmed: String, input: String, scale: Int) {
        if (trimmed.isEmpty()) throw DomainException.Validation.InvalidAmount("Amount is blank")
        if (!trimmed.matches(DECIMAL_PATTERN)) {
            throw DomainException.Validation.InvalidAmount("Invalid amount format for scale $scale: $input")
        }
    }

    private fun scaleBigDecimal(trimmed: String, input: String, scale: Int): BigDecimal = try {
        BigDecimal(trimmed).movePointRight(scale)
    } catch (e: NumberFormatException) {
        throw DomainException.Validation.InvalidAmount("Invalid amount: $input").causedBy(e)
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("scale($input, $scale)").causedBy(e)
    }

    private fun validateScaledPrecision(scaled: BigDecimal, input: String, scale: Int) {
        if (scaled.stripTrailingZeros().scale() > 0) {
            throw DomainException.Validation.InvalidAmount("Too many fractional digits for scale $scale: $input")
        }
    }

    private fun validateMinorResult(minor: Long, allowZero: Boolean) {
        if (minor == 0L && !allowZero) {
            throw DomainException.Validation.InvalidAmount("Amount must be greater than zero")
        }
        if (minor > MAX_TRANSACTION_MINOR) {
            throw DomainException.TransactionLimitExceeded(minor)
        }
    }

    private fun toExactLong(scaled: BigDecimal, input: String, scale: Int): Long = try {
        scaled.longValueExact()
    } catch (e: ArithmeticException) {
        throw DomainException.AmountOverflow("parse($input, $scale)").causedBy(e)
    }

    private fun groupWholeDigits(whole: String, separator: Char): String {
        val sb = StringBuilder()
        var first = true
        var index = 0
        while (index < whole.length) {
            val remaining = whole.length - index
            val firstChunk = remaining % 3
            val chunk = if (first) (if (firstChunk == 0) 3 else firstChunk) else 3
            if (!first) sb.append(separator)
            sb.append(whole, index, index + chunk)
            index += chunk
            first = false
        }
        return sb.toString()
    }
}
