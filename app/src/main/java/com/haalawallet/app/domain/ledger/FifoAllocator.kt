package com.haalawallet.app.domain.ledger

import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.MoneyMath

/** Deterministic FIFO allocation proposal: oldest eligible obligation first by (effective_date, recorded_at, id). */
object FifoAllocator {
    fun propose(
        state: AccountLedgerState,
        repaymentId: String,
        repaymentAmountMinor: Long,
        repaymentDate: Long,
        createdAt: Long = 0L
    ): List<AllocationLink> {
        MoneyMath.enforceTransactionLimit(repaymentAmountMinor)
        val allocated = HashMap<String, Long>()
        for (allocation in state.allocations) {
            allocated[allocation.obligationId] = MoneyMath.add(
                allocated[allocation.obligationId] ?: 0L,
                allocation.amountMinor
            )
        }
        val eligible = state.transactions
            .filter { it.isActive && it.type.isObligation && it.effectiveDate <= repaymentDate }
            .sortedWith(compareBy({ it.effectiveDate }, { it.recordedAt }, { it.id }))

        var remainingToAllocate = repaymentAmountMinor
        val result = ArrayList<AllocationLink>()
        for (obligation in eligible) {
            if (remainingToAllocate > 0L) {
                val remainingCapacity = MoneyMath.subtract(obligation.amountMinor, allocated[obligation.id] ?: 0L)
                if (remainingCapacity > 0L) {
                    val amount = minOf(remainingCapacity, remainingToAllocate)
                    result.add(
                        AllocationLink(
                            repaymentId = repaymentId,
                            obligationId = obligation.id,
                            amountMinor = amount,
                            createdAt = createdAt,
                            updatedAt = createdAt
                        )
                    )
                    remainingToAllocate = MoneyMath.subtract(remainingToAllocate, amount)
                }
            }
        }
        if (remainingToAllocate > 0L) {
            val available = MoneyMath.subtract(repaymentAmountMinor, remainingToAllocate)
            throw DomainException.Overpayment(
                accountId = state.account.id,
                effectiveDate = repaymentDate,
                requestedMinor = repaymentAmountMinor,
                availableMinor = available
            )
        }
        return result
    }
}
