package com.haalawallet.app.domain.ledger

import com.haalawallet.app.domain.AccountKind
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.MAX_ACCOUNT_BALANCE_MINOR
import com.haalawallet.app.domain.MAX_TRANSACTION_MINOR
import com.haalawallet.app.domain.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AccountValidatorTest {
    private val today = 20_814L
    private val receivable = AccountInfo("acc-r", "p1", AccountKind.TO_BE_RECEIVED)
    private val payable = AccountInfo("acc-p", "p1", AccountKind.TO_BE_PAID)

    private fun tx(
        id: String,
        type: TransactionType,
        amount: Long,
        date: Long = today,
        recordedAt: Long = 1_000L,
        accountId: String = receivable.id,
        deletedAt: Long? = null
    ) = LedgerTransaction(
        id = id,
        accountId = accountId,
        type = type,
        amountMinor = amount,
        effectiveDate = date,
        recordedAt = recordedAt,
        deletedAt = deletedAt
    )

    private fun link(repaymentId: String, obligationId: String, amount: Long, createdAt: Long = 0L) =
        AllocationLink(repaymentId, obligationId, amount, createdAt, createdAt)

    @Test
    fun validPartialAndSplitRepaymentsComputeRemainingAndClosingBalance() {
        val state = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 10_000L, date = today - 10, recordedAt = 100),
                tx("o2", TransactionType.LEND, 5_000L, date = today - 5, recordedAt = 200),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 4_000L, date = today - 2, recordedAt = 300),
                tx("r2", TransactionType.RECEIVE_REPAYMENT, 6_000L, date = today, recordedAt = 400)
            ),
            allocations = listOf(
                link("r1", "o1", 4_000L),
                link("r2", "o1", 6_000L)
            )
        )
        val result = AccountValidator.validate(state, today)
        assertEquals(5_000L, result.closingBalanceMinor)
        assertEquals(mapOf("o1" to 0L, "o2" to 5_000L), result.obligationsRemainingMinor)
        assertEquals(10_000L, result.dateEndBalancesMinor[today - 10])
        assertEquals(5_000L, result.dateEndBalancesMinor[today])
    }

    @Test
    fun splitRepaymentAcrossMultipleObligations() {
        val state = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 3_000L, date = today - 5),
                tx("o2", TransactionType.LEND, 7_000L, date = today - 3),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 5_000L, date = today)
            ),
            allocations = listOf(link("r1", "o1", 3_000L), link("r1", "o2", 2_000L))
        )
        val result = AccountValidator.validate(state, today)
        assertEquals(5_000L, result.closingBalanceMinor)
        assertEquals(mapOf("o1" to 0L, "o2" to 5_000L), result.obligationsRemainingMinor)
    }

    @Test
    fun separatePayableLedgerUsesBorrowAndPayRepayment() {
        val state = AccountLedgerState(
            account = payable,
            transactions = listOf(
                tx("b1", TransactionType.BORROW, 8_000L, date = today - 2, accountId = payable.id),
                tx("p1", TransactionType.PAY_REPAYMENT, 3_000L, date = today, accountId = payable.id)
            ),
            allocations = listOf(link("p1", "b1", 3_000L))
        )
        assertEquals(5_000L, AccountValidator.validate(state, today).closingBalanceMinor)
    }

    @Test
    fun rejectsWrongTypeUnallocatedRepaymentAndOverAllocation() {
        val wrongType = AccountLedgerState(
            account = payable,
            transactions = listOf(tx("t1", TransactionType.LEND, 100L, accountId = payable.id)),
            allocations = emptyList()
        )
        assertThrows(DomainException.AllocationError.TypeMismatch::class.java) {
            AccountValidator.validate(wrongType, today)
        }

        val noAllocation = AccountLedgerState(
            account = receivable,
            transactions = listOf(tx("r1", TransactionType.RECEIVE_REPAYMENT, 100L)),
            allocations = emptyList()
        )
        assertThrows(DomainException.AllocationError.MissingAllocation::class.java) {
            AccountValidator.validate(noAllocation, today)
        }

        val overAllocated = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 100L, date = today - 1),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 120L, date = today)
            ),
            allocations = listOf(link("r1", "o1", 120L))
        )
        assertThrows(DomainException.AllocationError.ExceedsObligation::class.java) {
            AccountValidator.validate(overAllocated, today)
        }
    }

    @Test
    fun rejectsCrossAccountSelfLinkAndInvalidDateAllocations() {
        val crossAccount = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 100L, date = today - 2),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 100L, date = today)
            ),
            allocations = listOf(link("r1", "o1", 100L).copy(obligationId = "other-account-obligation"))
        )
        assertThrows(DomainException.AllocationError.MissingAllocation::class.java) {
            AccountValidator.validate(crossAccount, today)
        }

        val selfLink = AccountLedgerState(
            account = receivable,
            transactions = listOf(tx("o1", TransactionType.LEND, 100L, date = today - 2)),
            allocations = listOf(link("o1", "o1", 100L))
        )
        assertThrows(DomainException.AllocationError.TypeMismatch::class.java) {
            AccountValidator.validate(selfLink, today)
        }

        val futureObligation = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 100L, date = today - 2),
                tx("o2", TransactionType.LEND, 100L, date = today),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 100L, date = today - 1)
            ),
            allocations = listOf(link("r1", "o2", 100L))
        )
        assertThrows(DomainException.AllocationError.DateInvalid::class.java) {
            AccountValidator.validate(futureObligation, today)
        }
    }

    @Test
    fun backdatingBeforeAccountCreationIsAllowedAndHistoricalCapacityIsEnforced() {
        val backdated = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 500L, date = 0, recordedAt = 5000),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 300L, date = 10, recordedAt = 6000)
            ),
            allocations = listOf(link("r1", "o1", 300L))
        )
        assertEquals(200L, AccountValidator.validate(backdated, today).closingBalanceMinor)

        val backdatedRepaymentTooEarly = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 500L, date = 10),
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 300L, date = 5)
            ),
            allocations = listOf(link("r1", "o1", 300L))
        )
        assertThrows(DomainException.AllocationError.DateInvalid::class.java) {
            AccountValidator.validate(backdatedRepaymentTooEarly, today)
        }
    }

    @Test
    fun sameDayObligationsSortBeforeRepayments() {
        val state = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("r1", TransactionType.RECEIVE_REPAYMENT, 400L, date = today, recordedAt = 100),
                tx("o1", TransactionType.LEND, 400L, date = today, recordedAt = 200)
            ),
            allocations = listOf(link("r1", "o1", 400L))
        )
        val result = AccountValidator.validate(state, today)
        assertEquals(0L, result.closingBalanceMinor)
    }

    @Test
    fun futureDatesAreRejectedUnlessFlagAllows() {
        val state = AccountLedgerState(
            account = receivable,
            transactions = listOf(tx("o1", TransactionType.LEND, 100L, date = today + 1)),
            allocations = emptyList()
        )
        assertThrows(DomainException.Validation.FutureDateNotAllowed::class.java) {
            AccountValidator.validate(state, today)
        }
        assertEquals(100L, AccountValidator.validate(state, today + 1, allowFutureDated = true).closingBalanceMinor)
    }

    @Test
    fun deletedTransactionsAreExcludedFromValidationAndBalance() {
        val state = AccountLedgerState(
            account = receivable,
            transactions = listOf(
                tx("o1", TransactionType.LEND, 100L, date = today - 2),
                tx("o2", TransactionType.LEND, 500L, date = today - 1, deletedAt = 1L)
            ),
            allocations = emptyList()
        )
        assertEquals(100L, AccountValidator.validate(state, today).closingBalanceMinor)
    }

    @Test
    fun v1LimitsAndCurrencyAreEnforced() {
        val state = AccountLedgerState(
            account = receivable.copy(scale = 3),
            transactions = emptyList(),
            allocations = emptyList()
        )
        assertThrows(DomainException.CurrencyScaleMismatch::class.java) {
            AccountValidator.validate(state, today)
        }

        val overLimit = AccountLedgerState(
            account = receivable,
            transactions = listOf(tx("o1", TransactionType.LEND, MAX_TRANSACTION_MINOR + 1)),
            allocations = emptyList()
        )
        assertThrows(DomainException.TransactionLimitExceeded::class.java) {
            AccountValidator.validate(overLimit, today)
        }

        val atLimit = AccountLedgerState(
            account = receivable,
            transactions = listOf(tx("o1", TransactionType.LEND, MAX_TRANSACTION_MINOR)),
            allocations = emptyList()
        )
        assertEquals(MAX_TRANSACTION_MINOR, AccountValidator.validate(atLimit, today).closingBalanceMinor)

        val atAccountLimit = AccountLedgerState(
            account = receivable,
            transactions = (1..10).map {
                tx("o$it", TransactionType.LEND, MAX_TRANSACTION_MINOR, recordedAt = it.toLong())
            },
            allocations = emptyList()
        )
        val expectedAtLimit = MAX_ACCOUNT_BALANCE_MINOR - 9L
        assertEquals(expectedAtLimit, AccountValidator.validate(atAccountLimit, today).closingBalanceMinor)

        val balanceOverLimit = atAccountLimit.copy(
            transactions = atAccountLimit.transactions + tx(
                "o11",
                TransactionType.LEND,
                MAX_TRANSACTION_MINOR,
                recordedAt = 11L
            )
        )
        assertThrows(DomainException.BalanceLimitExceeded::class.java) {
            AccountValidator.validate(balanceOverLimit, today)
        }
    }

    @Test
    fun normalizesNamesWithoutDiacriticsAndCollapsesWhitespace() {
        assertEquals("kumara perera", PersonNameNormalizer.normalize("  Kumara  Perera  "))
        assertEquals("saman", PersonNameNormalizer.normalize("Säman"))
        assertThrows(DomainException.Validation.InvalidInput::class.java) {
            PersonNameNormalizer.normalize("   ")
        }
    }
}
