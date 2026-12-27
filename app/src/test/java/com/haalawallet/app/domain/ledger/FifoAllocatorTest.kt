package com.haalawallet.app.domain.ledger

import com.haalawallet.app.domain.AccountKind
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FifoAllocatorTest {
    private val account = AccountInfo("acc-r", "p1", AccountKind.TO_BE_RECEIVED)
    private val today = 20_814L

    private fun tx(id: String, amount: Long, date: Long, recordedAt: Long) = LedgerTransaction(
        id = id,
        accountId = account.id,
        type = TransactionType.LEND,
        amountMinor = amount,
        effectiveDate = date,
        recordedAt = recordedAt
    )

    @Test
    fun proposesFifoDeterministicSplitAndRespectsExistingAllocations() {
        val state = AccountLedgerState(
            account = account,
            transactions = listOf(
                tx("o2", 1_000L, date = today - 5, recordedAt = 200),
                tx("o1", 1_000L, date = today - 10, recordedAt = 300),
                tx("o3", 1_000L, date = today, recordedAt = 100)
            ),
            allocations = listOf(AllocationLink("old-r", "o1", 400L))
        )
        val proposal = FifoAllocator.propose(state, "r1", 1_200L, today, createdAt = 9_000L)
        assertEquals(
            listOf(
                AllocationLink("r1", "o1", 600L, 9_000L, 9_000L),
                AllocationLink("r1", "o2", 600L, 9_000L, 9_000L)
            ),
            proposal
        )
    }

    @Test
    fun rejectsRepaymentBeyondCapacityOnThatDate() {
        val state = AccountLedgerState(
            account = account,
            transactions = listOf(tx("o1", 500L, date = today - 5, recordedAt = 1)),
            allocations = emptyList()
        )
        val error = assertThrows(DomainException.Overpayment::class.java) {
            FifoAllocator.propose(state, "r1", 600L, today)
        }
        assertEquals(500L, error.availableMinor)
        assertEquals(600L, error.requestedMinor)
        assertEquals(today, error.effectiveDate)
    }

    @Test
    fun laterObligationsAreNotEligibleForEarlierRepaymentDate() {
        val state = AccountLedgerState(
            account = account,
            transactions = listOf(tx("o1", 500L, date = today, recordedAt = 1)),
            allocations = emptyList()
        )
        assertThrows(DomainException.Overpayment::class.java) {
            FifoAllocator.propose(state, "r1", 100L, today - 1)
        }
    }
}
