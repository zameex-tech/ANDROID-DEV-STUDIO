package com.haalawallet.app.domain

enum class AccountKind(val code: String) {
    TO_BE_RECEIVED("TO_BE_RECEIVED"),
    TO_BE_PAID("TO_BE_PAID")
    ;

    companion object {
        fun fromCode(code: String): AccountKind = entries.firstOrNull { it.code == code }
            ?: throw DomainException.Validation.InvalidInput("Unknown account kind: $code")
    }
}

enum class TransactionType(
    val code: String,
    val accountKind: AccountKind,
    val isObligation: Boolean,
    val sameDayOrder: Int
) {
    LEND("LEND", AccountKind.TO_BE_RECEIVED, isObligation = true, sameDayOrder = 0),
    RECEIVE_REPAYMENT("RECEIVE_REPAYMENT", AccountKind.TO_BE_RECEIVED, isObligation = false, sameDayOrder = 1),
    BORROW("BORROW", AccountKind.TO_BE_PAID, isObligation = true, sameDayOrder = 0),
    PAY_REPAYMENT("PAY_REPAYMENT", AccountKind.TO_BE_PAID, isObligation = false, sameDayOrder = 1)
    ;

    val isRepayment: Boolean get() = !isObligation

    fun compatibleWith(kind: AccountKind): Boolean = accountKind == kind

    /** +amount for obligations, -amount for repayments. */
    fun signedEffect(amountMinor: Long): Long = if (isObligation) amountMinor else MoneyMath.negate(amountMinor)

    companion object {
        fun fromCode(code: String): TransactionType = entries.firstOrNull { it.code == code }
            ?: throw DomainException.Validation.InvalidInput("Unknown transaction type: $code")
    }
}

enum class TransactionOrigin(val code: String) {
    MANUAL("MANUAL"),
    IMPORT("IMPORT"),
    RESTORE("RESTORE"),
    MIGRATION("MIGRATION")
    ;

    companion object {
        fun fromCode(code: String): TransactionOrigin = entries.firstOrNull { it.code == code }
            ?: throw DomainException.Validation.InvalidInput("Unknown origin: $code")
    }
}

enum class AllocationStrategy(val code: String) {
    FIFO("FIFO"),
    MANUAL("MANUAL")
    ;

    companion object {
        fun fromCode(code: String): AllocationStrategy = entries.firstOrNull { it.code == code }
            ?: throw DomainException.Validation.InvalidInput("Unknown allocation strategy: $code")
    }
}

enum class ReportType(val code: String) {
    PERSON_STATEMENT("PERSON_STATEMENT"),
    TO_BE_RECEIVED_REPORT("TO_BE_RECEIVED_REPORT"),
    TO_BE_PAID_REPORT("TO_BE_PAID_REPORT"),
    ACCOUNT_STATEMENT("ACCOUNT_STATEMENT"),
    ALL_PEOPLE_SUMMARY("ALL_PEOPLE_SUMMARY"),
    AUDIT_LOG("AUDIT_LOG")
    ;

    companion object {
        fun fromCode(code: String): ReportType = entries.firstOrNull { it.code == code }
            ?: throw DomainException.Validation.InvalidInput("Unknown report type: $code")
    }
}

enum class AuditEntityType(val code: String) {
    TRANSACTION("TRANSACTION"),
    PERSON("PERSON"),
    ACCOUNT("ACCOUNT"),
    ALLOCATION("ALLOCATION"),
    BACKUP("BACKUP"),
    SETTINGS("SETTINGS"),
    REPORT("REPORT")
}

/** Deterministic statement/validation comparator key. */
data class LedgerOrderKey(
    val effectiveDate: Long,
    val sameDayOrder: Int,
    val recordedAt: Long,
    val id: String
) : Comparable<LedgerOrderKey> {
    override fun compareTo(other: LedgerOrderKey): Int = compareBy<LedgerOrderKey>(
        { it.effectiveDate },
        { it.sameDayOrder },
        { it.recordedAt },
        { it.id }
    ).compare(this, other)
}
