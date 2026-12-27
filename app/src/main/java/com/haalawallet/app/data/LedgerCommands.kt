package com.haalawallet.app.data

import com.haalawallet.app.domain.TransactionType

/** User-supplied allocation entry; repayment ID and audit timestamps are assigned by the service. */
data class AllocationInput(
    val obligationId: String,
    val amountMinor: Long,
    val repaymentId: String? = null
)

sealed interface LedgerCommand {
    val correlationId: String
}

data class CreatePersonCommand(
    val name: String,
    val phone: String? = null,
    val note: String? = null,
    override val correlationId: String
) : LedgerCommand

data class UpdatePersonCommand(
    val id: String,
    val expectedVersion: Long,
    val name: String,
    val phone: String?,
    val note: String?,
    val isArchived: Boolean,
    override val correlationId: String
) : LedgerCommand

data class ArchivePersonCommand(
    val id: String,
    val expectedVersion: Long,
    val isArchived: Boolean,
    override val correlationId: String
) : LedgerCommand

data class DeleteEmptyPersonCommand(
    val id: String,
    val expectedVersion: Long,
    val confirmed: Boolean,
    override val correlationId: String
) : LedgerCommand

data class RecordTransactionCommand(
    val personId: String,
    val type: TransactionType,
    val amountMinor: Long,
    val effectiveDate: Long,
    val note: String = "",
    val allocations: List<AllocationInput>? = null,
    val idempotencyKey: String? = null,
    val idempotencyHash: String? = null,
    override val correlationId: String
) : LedgerCommand

data class EditTransactionCommand(
    val id: String,
    val expectedVersion: Long,
    val amountMinor: Long,
    val effectiveDate: Long,
    val note: String = "",
    val allocations: List<AllocationInput>? = null,
    override val correlationId: String
) : LedgerCommand

data class DeleteTransactionCommand(
    val id: String,
    val expectedVersion: Long,
    val confirmed: Boolean,
    val reason: String? = null,
    val replacementAllocations: List<AllocationInput>? = null,
    override val correlationId: String
) : LedgerCommand

data class CloseAccountCommand(
    val accountId: String,
    val expectedVersion: Long,
    override val correlationId: String
) : LedgerCommand

data class ReopenAccountCommand(
    val accountId: String,
    val expectedVersion: Long,
    override val correlationId: String
) : LedgerCommand

data class RecordTransactionResult(
    val transactionId: String,
    val accountId: String,
    val closingBalanceMinor: Long,
    val idempotentReplay: Boolean = false
)
