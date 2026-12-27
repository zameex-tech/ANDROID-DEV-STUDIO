package com.haalawallet.app.domain.ledger

import com.haalawallet.app.domain.AccountKind
import com.haalawallet.app.domain.AllocationStrategy
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.LedgerOrderKey
import com.haalawallet.app.domain.MoneyMath
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_CODE
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_SCALE
import com.haalawallet.app.domain.TransactionType

/**
 * Deterministic replay validation of one account (§5.4). Pure Kotlin; runs inside the
 * caller's write transaction before commit and after restore. All folds use checked arithmetic.
 */
object AccountValidator {
    fun validate(
        state: AccountLedgerState,
        todayEpochDay: Long,
        allowFutureDated: Boolean = false
    ): AccountValidationResult {
        val account = state.account
        validateAccountMetadata(account)

        val active = state.transactions.filter { it.isActive }
        val byId = HashMap<String, LedgerTransaction>(active.size)
        for (tx in active) {
            validateTransaction(tx, account, todayEpochDay, allowFutureDated, byId)
        }

        val allocatedByRepayment = HashMap<String, Long>()
        val allocatedByObligation = HashMap<String, Long>()
        val repaymentAllocations = HashMap<String, Int>()
        validateAllocations(
            state.allocations,
            byId,
            account,
            allocatedByRepayment,
            allocatedByObligation,
            repaymentAllocations
        )

        val obligationsRemaining = HashMap<String, Long>()
        for (tx in active) {
            if (tx.type.isObligation) {
                val allocated = allocatedByObligation[tx.id] ?: 0L
                if (allocated > tx.amountMinor) {
                    throw DomainException.AllocationError.ExceedsObligation(
                        "Obligation ${tx.id} allocated $allocated exceeds amount ${tx.amountMinor}"
                    )
                }
                obligationsRemaining[tx.id] = MoneyMath.subtract(tx.amountMinor, allocated)
            } else {
                val count = repaymentAllocations[tx.id] ?: 0
                if (count == 0) {
                    throw DomainException.AllocationError.MissingAllocation(
                        "Repayment ${tx.id} has no allocations"
                    )
                }
                val allocated = allocatedByRepayment[tx.id] ?: 0L
                if (allocated != tx.amountMinor) {
                    throw DomainException.AllocationError.SumMismatch(
                        "Repayment ${tx.id} allocations sum $allocated differs from amount ${tx.amountMinor}"
                    )
                }
            }
        }

        val ordered = active.sortedBy {
            LedgerOrderKey(it.effectiveDate, it.type.sameDayOrder, it.recordedAt, it.id)
        }
        var running = 0L
        val dateEndBalances = LinkedHashMap<Long, Long>()
        var currentDate: Long? = null
        for (tx in ordered) {
            val next = MoneyMath.add(running, tx.type.signedEffect(tx.amountMinor))
            if (next < 0L) {
                throw DomainException.Overpayment(
                    accountId = account.id,
                    effectiveDate = tx.effectiveDate,
                    requestedMinor = tx.amountMinor,
                    availableMinor = running
                )
            }
            MoneyMath.enforceBalanceLimit(next)
            running = next
            if (currentDate != tx.effectiveDate) {
                currentDate = tx.effectiveDate
                dateEndBalances[tx.effectiveDate] = running
            } else {
                dateEndBalances[tx.effectiveDate] = running
            }
        }

        val directRemainingSum = MoneyMath.sum(obligationsRemaining.values)
        if (directRemainingSum != running) {
            throw DomainException.AllocationError.SumMismatch(
                "Account ${account.id} running balance $running differs from remaining obligations $directRemainingSum"
            )
        }
        return AccountValidationResult(running, obligationsRemaining, dateEndBalances)
    }

    private fun validateAccountMetadata(account: AccountInfo) {
        if (account.currencyCode != SUPPORTED_CURRENCY_CODE) {
            throw DomainException.CurrencyNotSupported(account.currencyCode)
        }
        if (account.scale != SUPPORTED_CURRENCY_SCALE) {
            throw DomainException.CurrencyScaleMismatch("Expected LKR scale $SUPPORTED_CURRENCY_SCALE")
        }
        if (account.kind !in AccountKind.entries) {
            throw DomainException.Validation.InvalidInput("Unknown account kind: ${account.kind}")
        }
    }

    private fun validateTransaction(
        tx: LedgerTransaction,
        account: AccountInfo,
        todayEpochDay: Long,
        allowFutureDated: Boolean,
        byId: MutableMap<String, LedgerTransaction>
    ) {
        if (tx.accountId != account.id) {
            throw DomainException.AllocationError.AccountMismatch(
                "Transaction ${tx.id} belongs to account ${tx.accountId}, expected ${account.id}"
            )
        }
        if (!tx.type.compatibleWith(account.kind)) {
            throw DomainException.AllocationError.TypeMismatch(
                "Transaction ${tx.id} type ${tx.type} incompatible with account kind ${account.kind}"
            )
        }
        MoneyMath.enforceTransactionLimit(tx.amountMinor)
        if (!allowFutureDated && tx.effectiveDate > todayEpochDay) {
            throw DomainException.Validation.FutureDateNotAllowed(
                "Transaction ${tx.id} effective date ${tx.effectiveDate} is after today $todayEpochDay"
            )
        }
        if ((tx.idempotencyKey == null) != (tx.idempotencyHash == null)) {
            throw DomainException.Validation.InvalidInput("Idempotency key and hash must both be null or both set")
        }
        val previous = byId.putIfAbsent(tx.id, tx)
        if (previous != null) {
            throw DomainException.Validation.InvalidInput("Duplicate transaction ID: ${tx.id}")
        }
    }

    private fun validateAllocations(
        allocations: List<AllocationLink>,
        byId: Map<String, LedgerTransaction>,
        account: AccountInfo,
        allocatedByRepayment: MutableMap<String, Long>,
        allocatedByObligation: MutableMap<String, Long>,
        repaymentAllocations: MutableMap<String, Int>
    ) {
        val seenPairs = HashSet<Pair<String, String>>()
        for (allocation in allocations) {
            MoneyMath.enforceTransactionLimit(allocation.amountMinor)
            if (allocation.repaymentId == allocation.obligationId) {
                throw DomainException.AllocationError.TypeMismatch(
                    "Allocation cannot link transaction ${allocation.repaymentId} to itself"
                )
            }
            val pair = allocation.repaymentId to allocation.obligationId
            if (!seenPairs.add(pair)) {
                throw DomainException.AllocationError.SumMismatch("Duplicate allocation pair: $pair")
            }
            val repayment = byId[allocation.repaymentId]
                ?: throw DomainException.AllocationError.MissingAllocation(
                    "Allocation references missing or deleted repayment ${allocation.repaymentId}"
                )
            val obligation = byId[allocation.obligationId]
                ?: throw DomainException.AllocationError.MissingAllocation(
                    "Allocation references missing or deleted obligation ${allocation.obligationId}"
                )
            if (repayment.accountId != account.id || obligation.accountId != account.id) {
                throw DomainException.AllocationError.AccountMismatch(
                    "Allocation ${allocation.repaymentId} -> ${allocation.obligationId} crosses account boundaries"
                )
            }
            if (!isValidTypePair(repayment.type, obligation.type)) {
                throw DomainException.AllocationError.TypeMismatch(
                    "Invalid allocation pair ${repayment.type} -> ${obligation.type}"
                )
            }
            if (obligation.effectiveDate > repayment.effectiveDate) {
                throw DomainException.AllocationError.DateInvalid(
                    "Obligation ${obligation.id} date ${obligation.effectiveDate} is after " +
                        "repayment ${repayment.id} date ${repayment.effectiveDate}"
                )
            }
            allocatedByRepayment[repayment.id] =
                MoneyMath.add(allocatedByRepayment[repayment.id] ?: 0L, allocation.amountMinor)
            allocatedByObligation[obligation.id] =
                MoneyMath.add(allocatedByObligation[obligation.id] ?: 0L, allocation.amountMinor)
            repaymentAllocations[repayment.id] = (repaymentAllocations[repayment.id] ?: 0) + 1
        }
    }

    private fun isValidTypePair(repayment: TransactionType, obligation: TransactionType): Boolean =
        (repayment == TransactionType.RECEIVE_REPAYMENT && obligation == TransactionType.LEND) ||
            (repayment == TransactionType.PAY_REPAYMENT && obligation == TransactionType.BORROW)

    /** Capacity available for repayments on or before [effectiveDate] for FIFO proposals. */
    fun availableCapacityAt(state: AccountLedgerState, effectiveDate: Long): Long {
        val allocated = HashMap<String, Long>()
        for (allocation in state.allocations) {
            allocated[allocation.obligationId] = MoneyMath.add(
                allocated[allocation.obligationId] ?: 0L,
                allocation.amountMinor
            )
        }
        var capacity = 0L
        for (tx in state.transactions) {
            if (tx.isActive && tx.type.isObligation && tx.effectiveDate <= effectiveDate) {
                capacity = MoneyMath.add(capacity, MoneyMath.subtract(tx.amountMinor, allocated[tx.id] ?: 0L))
            }
        }
        return capacity
    }

    fun validateSettingsFlags(allowFutureDated: Boolean, defaultAllocationStrategy: AllocationStrategy) {
        if (allowFutureDated) {
            throw DomainException.Validation.InvalidInput("Future-dated transactions are disabled in v1")
        }
        if (defaultAllocationStrategy !in setOf(AllocationStrategy.FIFO, AllocationStrategy.MANUAL)) {
            throw DomainException.Validation.InvalidInput("Unknown allocation strategy: $defaultAllocationStrategy")
        }
    }
}
