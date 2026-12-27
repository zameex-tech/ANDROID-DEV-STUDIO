package com.haalawallet.app.data.report

import com.haalawallet.app.domain.MoneyMath
import com.haalawallet.app.domain.MoneyParser

/** Immutable report inputs for PDF rendering. No floating-point values are used. */
data class ReportLine(
    val effectiveDate: Long,
    val transactionId: String,
    val type: String,
    val note: String,
    val signedEffectMinor: Long,
    val runningBalanceMinor: Long,
)

data class AccountReport(
    val title: String,
    val personName: String,
    val fromDate: Long,
    val asOfDate: Long,
    val openingBalanceMinor: Long,
    val periodLines: List<ReportLine>,
    val closingBalanceMinor: Long,
)

object ReportCalculator {
    fun checkedAccountOpening(openingTransactions: Iterable<Long>): Long =
        MoneyMath.sum(openingTransactions)

    fun closing(openingMinor: Long, periodEffects: Iterable<Long>): Long {
        var balance = openingMinor
        for (effect in periodEffects) balance = MoneyMath.add(balance, effect)
        return balance
    }

    fun displayMinor(minor: Long): String = MoneyParser.formatMinorUnits(minor, currencyCode = "Rs")
}
