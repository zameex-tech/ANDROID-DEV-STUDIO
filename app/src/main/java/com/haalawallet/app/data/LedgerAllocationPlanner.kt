package com.haalawallet.app.data

import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.ledger.AllocationInput
import com.haalawallet.app.domain.MoneyMath
import com.haalawallet.app.domain.ledger.AccountLedgerState
import com.haalawallet.app.domain.ledger.AllocationLink
import com.haalawallet.app.domain.ledger.FifoAllocator
import com.haalawallet.app.domain.ledger.LedgerTransaction

/** Pure allocation planning and validation helpers shared by create/edit/delete commands. */
internal object LedgerAllocationPlanner {
    fun propose(
        state: AccountLedgerState,
        tx: LedgerTransaction,
        supplied: List<AllocationInput>?,
        now: Long
    ): List<AllocationLink> {
        if (tx.type.isObligation) {
            if (!supplied.isNullOrEmpty()) {
                throw DomainException.AllocationError.TypeMismatch("Obligation ${tx.id} cannot have allocations")
            }
            return emptyList()
        }
        val links = if (supplied == null) {
            val candidate = state.copy(transactions = state.transactions + tx)
            FifoAllocator.propose(candidate, tx.id, tx.amountMinor, tx.effectiveDate, now)
        } else {
            val normalized = normalizeRepaymentLinks(supplied, tx.id, now)
            requireSum(normalized, tx)
            normalized
        }
        return links
    }

    fun resolveForEdit(
        tx: LedgerTransaction,
        existing: List<AllocationLink>,
        supplied: List<AllocationInput>?,
        state: AccountLedgerState,
        now: Long
    ): List<AllocationLink> = when {
        tx.type.isObligation -> validateObligationEdit(tx, existing, supplied, state)
        supplied != null -> normalizeRepaymentLinks(supplied, tx.id, now).also { requireSum(it, tx) }
        else -> existing.also {
            if (it.isEmpty() || MoneyMath.sum(it.map { link -> link.amountMinor }) != tx.amountMinor) {
                throw DomainException.AllocationError.SumMismatch(
                    "Repayment ${tx.id} existing allocations no longer match new amount; supply a new plan"
                )
            }
        }
    }

    fun existingLinksFor(state: AccountLedgerState, tx: LedgerTransaction): List<AllocationLink> =
        if (tx.type.isObligation) {
            state.allocations.filter { it.obligationId == tx.id }
        } else {
            state.allocations.filter { it.repaymentId == tx.id }
        }

    fun replaceTransactionAndLinks(
        state: AccountLedgerState,
        updated: LedgerTransaction,
        newLinks: List<AllocationLink>
    ): AccountLedgerState {
        val isRelated: (AllocationLink) -> Boolean = if (updated.type.isObligation) {
            { it.obligationId == updated.id }
        } else {
            { it.repaymentId == updated.id }
        }
        return state.copy(
            transactions = state.transactions.map { if (it.id == updated.id) updated else it },
            allocations = state.allocations.filterNot(isRelated) + newLinks
        )
    }

    fun normalizeReplacement(
        inputs: List<AllocationInput>,
        affectedRepayments: Set<String>,
        deletedObligationId: String,
        now: Long
    ): List<AllocationLink> {
        val seen = HashSet<Pair<String, String>>()
        return inputs.map { input ->
            MoneyMath.enforceTransactionLimit(input.amountMinor)
            if (input.obligationId == deletedObligationId) {
                throw DomainException.AllocationError.TypeMismatch("Replacement still targets deleted obligation")
            }
            val repaymentId = input.repaymentId ?: affectedRepayments.singleOrNull()
                ?: throw DomainException.Validation.InvalidInput(
                    "Replacement plan must specify repaymentId when multiple repayments are affected"
                )
            if (repaymentId !in affectedRepayments) {
                throw DomainException.AllocationError.AccountMismatch(
                    "Replacement allocation for unrelated repayment $repaymentId"
                )
            }
            if (!seen.add(repaymentId to input.obligationId)) {
                throw DomainException.AllocationError.SumMismatch("Duplicate replacement allocation pair")
            }
            AllocationLink(repaymentId, input.obligationId, input.amountMinor, now, now)
        }
    }

    private fun validateObligationEdit(
        tx: LedgerTransaction,
        existing: List<AllocationLink>,
        supplied: List<AllocationLink>?,
        state: AccountLedgerState
    ): List<AllocationLink> {
        if (!supplied.isNullOrEmpty()) {
            throw DomainException.AllocationError.TypeMismatch("Obligation ${tx.id} cannot have allocations")
        }
        val allocated = MoneyMath.sum(existing.map { it.amountMinor })
        if (allocated > tx.amountMinor) {
            throw DomainException.AllocationError.ExceedsObligation(
                "Obligation ${tx.id} amount ${tx.amountMinor} is below allocated $allocated"
            )
        }
        val byId = state.transactions.associateBy { it.id }
        for (link in existing) {
            val repayment = byId[link.repaymentId] ?: throw DomainException.AllocationError.MissingAllocation(
                "Missing repayment ${link.repaymentId}"
            )
            if (tx.effectiveDate > repayment.effectiveDate) {
                throw DomainException.AllocationError.DateInvalid(
                    "Obligation ${tx.id} date moved after repayment ${repayment.id} date"
                )
            }
        }
        return existing
    }

    private fun normalizeRepaymentLinks(
        inputs: List<AllocationInput>,
        repaymentId: String,
        now: Long
    ): List<AllocationLink> {
        val seen = HashSet<String>()
        return inputs.map { input ->
            MoneyMath.enforceTransactionLimit(input.amountMinor)
            if (!seen.add(input.obligationId)) {
                throw DomainException.AllocationError.SumMismatch("Duplicate obligation ${input.obligationId} in plan")
            }
            AllocationLink(repaymentId, input.obligationId, input.amountMinor, now, now)
        }
    }

    private fun requireSum(links: List<AllocationLink>, tx: LedgerTransaction) {
        val sum = MoneyMath.sum(links.map { it.amountMinor })
        if (sum != tx.amountMinor) {
            throw DomainException.AllocationError.SumMismatch(
                "Repayment ${tx.id} allocations sum $sum differs from amount ${tx.amountMinor}"
            )
        }
    }
}
