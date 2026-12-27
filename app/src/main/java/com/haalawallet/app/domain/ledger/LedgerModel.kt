package com.haalawallet.app.domain.ledger

import com.haalawallet.app.domain.AccountKind
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_CODE
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_SCALE
import com.haalawallet.app.domain.TransactionOrigin
import com.haalawallet.app.domain.TransactionType

data class AccountInfo(
    val id: String,
    val personId: String,
    val kind: AccountKind,
    val currencyCode: String = SUPPORTED_CURRENCY_CODE,
    val scale: Int = SUPPORTED_CURRENCY_SCALE,
    val closedAt: Long? = null
)

data class LedgerTransaction(
    val id: String,
    val accountId: String,
    val type: TransactionType,
    val amountMinor: Long,
    val effectiveDate: Long,
    val note: String = "",
    val recordedAt: Long,
    val updatedAt: Long = recordedAt,
    val deletedAt: Long? = null,
    val deletedReason: String? = null,
    val idempotencyKey: String? = null,
    val idempotencyHash: String? = null,
    val origin: TransactionOrigin = TransactionOrigin.MANUAL,
    val version: Long = 1L
) {
    val isActive: Boolean get() = deletedAt == null
}

data class AllocationLink(
    val repaymentId: String,
    val obligationId: String,
    val amountMinor: Long,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

data class AccountLedgerState(
    val account: AccountInfo,
    val transactions: List<LedgerTransaction>,
    val allocations: List<AllocationLink>
)

data class AccountValidationResult(
    val closingBalanceMinor: Long,
    val obligationsRemainingMinor: Map<String, Long>,
    val dateEndBalancesMinor: Map<Long, Long>
)

object PersonNameNormalizer {
    fun cleanDisplay(name: String): String = name.trim().replace(Regex("\\s+"), " ")

    fun normalize(name: String): String {
        val cleaned = cleanDisplay(name)
        if (cleaned.isEmpty()) {
            throw DomainException.Validation.InvalidInput("Person name must not be blank")
        }
        val noDiacritics = java.text.Normalizer.normalize(cleaned, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noDiacritics.lowercase(java.util.Locale.ROOT)
    }
}
