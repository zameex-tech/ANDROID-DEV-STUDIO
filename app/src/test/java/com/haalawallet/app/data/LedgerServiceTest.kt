package com.haalawallet.app.data

import androidx.test.core.app.ApplicationProvider
import com.haalawallet.app.data.db.HaalaDatabase
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.EpochDates
import com.haalawallet.app.domain.FixedWalletClock
import com.haalawallet.app.domain.TransactionType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LedgerServiceTest {

    private lateinit var db: HaalaDatabase
    private lateinit var service: LedgerService
    private val clock = FixedWalletClock(TODAY_MILLIS)

    @Before
    fun setUp() {
        db = HaalaDatabase.inMemory(ApplicationProvider.getApplicationContext(), clock)
        service = LedgerService(db, clock)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun personLifecycleAuditAndVersionChecks(): Unit = runBlocking {
        val id = service.createPerson(
            CreatePersonCommand("  Kumara  Perera ", "+94 77 123 4567", "Friend", "c1")
        )
        val person = db.readDao().getPerson(id)
        assertNotNull(person)
        assertEquals("Kumara Perera", person!!.name)
        assertEquals("kumara perera", person.normalizedName)
        assertEquals("+94 77 123 4567", person.phone)
        assertEquals("Friend", person.note)
        assertEquals(1, db.readDao().getAllAudit().size)
        assertEquals("c1", db.readDao().getAllAudit().first().correlationId)

        assertThrows(DomainException.VersionConflict::class.java) {
            runBlocking {
                service.updatePerson(
                    UpdatePersonCommand(id, 99L, "Wrong", null, null, false, "c2")
                )
            }
        }
        service.updatePerson(UpdatePersonCommand(id, 1L, "Kumara P", null, null, false, "c2"))
        assertEquals(2L, db.readDao().getPerson(id)!!.version)
        service.archivePerson(ArchivePersonCommand(id, 2L, true, "c3"))
        assertTrue(db.readDao().getPerson(id)!!.isArchived)
        assertEquals(3, db.readDao().getAllAudit().size)

        assertThrows(DomainException.Validation.ConfirmationRequired::class.java) {
            runBlocking {
                service.deleteEmptyPerson(DeleteEmptyPersonCommand(id, 3L, false, "c4"))
            }
        }
        service.deleteEmptyPerson(DeleteEmptyPersonCommand(id, 3L, true, "c4"))
        assertNotNull(db.readDao().getPerson(id)!!.deletedAt)
        assertEquals(4, db.readDao().getAllAudit().size)
    }

    @Test
    fun samePersonHasSeparateReceivableAndPayableLedgers(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Alice", correlationId = "c1"))
        val lend = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 10_000L, TODAY - 3, "Lent", correlationId = "c2")
        )
        val borrow = service.recordTransaction(
            RecordTransactionCommand(
                personId,
                TransactionType.BORROW,
                4_000L,
                TODAY - 2,
                "Borrowed",
                correlationId = "c3"
            )
        )
        assertFalse(lend.accountId == borrow.accountId)
        assertEquals(10_000L, lend.closingBalanceMinor)
        assertEquals(4_000L, borrow.closingBalanceMinor)
        assertEquals(2, db.readDao().getAccounts().size)
        assertEquals(3, db.readDao().getAllAudit().size)
    }

    @Test
    fun fifoAutoAllocationPartialAndSplitRepayments(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Bob", correlationId = "c1"))
        service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 6_000L, TODAY - 10, correlationId = "c2")
        )
        service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 4_000L, TODAY - 5, correlationId = "c3")
        )
        val partial = service.recordTransaction(
            RecordTransactionCommand(
                personId,
                TransactionType.RECEIVE_REPAYMENT,
                3_000L,
                TODAY - 2,
                correlationId = "c4"
            )
        )
        assertEquals(7_000L, partial.closingBalanceMinor)
        val obligations = db.readDao().getActiveTransactions(partial.accountId)
            .filter { it.type == TransactionType.LEND.code }
            .sortedBy { it.effectiveDate }
        val split = service.recordTransaction(
            RecordTransactionCommand(
                personId = personId,
                type = TransactionType.RECEIVE_REPAYMENT,
                amountMinor = 7_000L,
                effectiveDate = TODAY,
                allocations = listOf(
                    AllocationInput(obligations[0].id, 3_000L),
                    AllocationInput(obligations[1].id, 4_000L)
                ),
                correlationId = "c5"
            )
        )
        assertEquals(0L, split.closingBalanceMinor)
        assertEquals(0L, service.validateAccount(partial.accountId).closingBalanceMinor)
    }

    @Test
    fun explicitAllocationPlanCanSplitAcrossObligationsAndMustSumToAmount(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Cara", correlationId = "c1"))
        val obligation = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 5_000L, TODAY - 4, correlationId = "c2")
        )
        val earlier = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 3_000L, TODAY - 2, correlationId = "c3")
        )
        val repayment = service.recordTransaction(
            RecordTransactionCommand(
                personId = personId,
                type = TransactionType.RECEIVE_REPAYMENT,
                amountMinor = 4_000L,
                effectiveDate = TODAY,
                allocations = listOf(
                    AllocationInput(obligation.transactionId, 1_000L),
                    AllocationInput(earlier.transactionId, 3_000L)
                ),
                correlationId = "c4"
            )
        )
        assertEquals(4_000L, repayment.closingBalanceMinor)
        assertEquals(2, db.readDao().getAllocationsForRepayment(repayment.transactionId).size)
        assertThrows(DomainException.AllocationError.SumMismatch::class.java) {
            runBlocking {
                service.recordTransaction(
                    RecordTransactionCommand(
                        personId = personId,
                        type = TransactionType.RECEIVE_REPAYMENT,
                        amountMinor = 2_000L,
                        effectiveDate = TODAY,
                        allocations = listOf(AllocationInput(obligation.transactionId, 1_000L)),
                        correlationId = "c5"
                    )
                )
            }
        }
    }

    @Test
    fun overpaymentAndInvalidPlansRollbackAtomically(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Dan", correlationId = "c1"))
        service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 2_000L, TODAY - 2, correlationId = "c2")
        )
        val beforeAudit = db.readDao().getAllAudit().size
        val beforeTx = db.readDao().getAllTransactionsIncludingDeleted().size
        val error = assertThrows(DomainException.Overpayment::class.java) {
            runBlocking {
                service.recordTransaction(
                    RecordTransactionCommand(
                        personId,
                        TransactionType.RECEIVE_REPAYMENT,
                        2_001L,
                        TODAY,
                        correlationId = "c3"
                    )
                )
            }
        }
        assertEquals(2_000L, error.availableMinor)
        assertEquals(2_001L, error.requestedMinor)
        assertEquals(beforeAudit, db.readDao().getAllAudit().size)
        assertEquals(beforeTx, db.readDao().getAllTransactionsIncludingDeleted().size)

        assertThrows(DomainException.AllocationError.SumMismatch::class.java) {
            runBlocking {
                service.recordTransaction(
                    RecordTransactionCommand(
                        personId = personId,
                        type = TransactionType.RECEIVE_REPAYMENT,
                        amountMinor = 1_000L,
                        effectiveDate = TODAY,
                        allocations = listOf(AllocationInput("o1", 999L)),
                        correlationId = "c4"
                    )
                )
            }
        }
        assertEquals(beforeAudit, db.readDao().getAllAudit().size)
    }

    @Test
    fun backdatedAndSameDayObligationsBeforeRepayments(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Eva", correlationId = "c1"))
        val todayLend = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 1_000L, TODAY, correlationId = "c2")
        )
        val repayment = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.RECEIVE_REPAYMENT, 1_000L, TODAY, correlationId = "c3")
        )
        assertEquals(0L, repayment.closingBalanceMinor)
        val backdated = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 500L, TODAY - 30, correlationId = "c4")
        )
        assertEquals(500L, backdated.closingBalanceMinor)
        assertEquals(2, db.readDao().getAllocationsForRepayment(repayment.transactionId).size)
        assertEquals(500L, service.validateAccount(todayLend.accountId).closingBalanceMinor)
    }

    @Test
    fun futureDatesAreRejected(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Fay", correlationId = "c1"))
        assertThrows(DomainException.Validation.FutureDateNotAllowed::class.java) {
            runBlocking {
                service.recordTransaction(
                    RecordTransactionCommand(personId, TransactionType.LEND, 100L, TODAY + 1, correlationId = "c2")
                )
            }
        }
    }

    @Test
    fun editTransactionChecksVersionAndRevalidatesAllocations(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Gus", correlationId = "c1"))
        val lend = service.recordTransaction(
            RecordTransactionCommand(
                personId,
                TransactionType.LEND,
                5_000L,
                TODAY - 4,
                "Original",
                correlationId = "c2"
            )
        )
        val repay = service.recordTransaction(
            RecordTransactionCommand(
                personId,
                TransactionType.RECEIVE_REPAYMENT,
                2_000L,
                TODAY - 2,
                correlationId = "c3"
            )
        )
        assertThrows(DomainException.VersionConflict::class.java) {
            runBlocking {
                service.editTransaction(
                    EditTransactionCommand(lend.transactionId, 99L, 5_000L, TODAY - 4, "Bad", correlationId = "c4")
                )
            }
        }
        assertThrows(DomainException.AllocationError.ExceedsObligation::class.java) {
            runBlocking {
                service.editTransaction(
                    EditTransactionCommand(lend.transactionId, 1L, 1_000L, TODAY - 4, "Too small", correlationId = "c4")
                )
            }
        }
        assertThrows(DomainException.AllocationError.DateInvalid::class.java) {
            runBlocking {
                service.editTransaction(
                    EditTransactionCommand(lend.transactionId, 1L, 5_000L, TODAY - 1, "Too late", correlationId = "c4")
                )
            }
        }
        service.editTransaction(
            EditTransactionCommand(lend.transactionId, 1L, 6_000L, TODAY - 4, "Corrected", correlationId = "c5")
        )
        assertEquals(4_000L, service.validateAccount(lend.accountId).closingBalanceMinor)

        val repayTx = db.readDao().getTransaction(repay.transactionId)!!
        service.editTransaction(
            EditTransactionCommand(
                id = repay.transactionId,
                expectedVersion = repayTx.version,
                amountMinor = 3_000L,
                effectiveDate = TODAY,
                note = "Updated repayment",
                allocations = listOf(AllocationInput(lend.transactionId, 3_000L)),
                correlationId = "c6"
            )
        )
        assertEquals(3_000L, service.validateAccount(lend.accountId).closingBalanceMinor)
    }

    @Test
    fun deleteRepaymentAndAllocatedObligationWithReplacementPlan(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Hana", correlationId = "c1"))
        val o1 = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 3_000L, TODAY - 6, correlationId = "c2")
        )
        val o2 = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 4_000L, TODAY - 4, correlationId = "c3")
        )
        val r1 = service.recordTransaction(
            RecordTransactionCommand(
                personId,
                TransactionType.RECEIVE_REPAYMENT,
                1_000L,
                TODAY - 2,
                correlationId = "c4"
            )
        )
        assertThrows(DomainException.Validation.ConfirmationRequired::class.java) {
            runBlocking {
                service.deleteTransaction(DeleteTransactionCommand(r1.transactionId, 1L, false, correlationId = "c5"))
            }
        }
        service.deleteTransaction(DeleteTransactionCommand(r1.transactionId, 1L, true, "Mistake", correlationId = "c5"))
        assertEquals(7_000L, service.validateAccount(o1.accountId).closingBalanceMinor)
        assertEquals(0, db.readDao().getAllocationsForRepayment(r1.transactionId).size)

        val r2 = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.RECEIVE_REPAYMENT, 2_000L, TODAY, correlationId = "c6")
        )
        val r2Version = db.readDao().getTransaction(r2.transactionId)!!.version
        assertThrows(DomainException.ObligationHasAllocations::class.java) {
            runBlocking {
                service.deleteTransaction(DeleteTransactionCommand(o1.transactionId, 1L, true, correlationId = "c7"))
            }
        }
        service.deleteTransaction(
            DeleteTransactionCommand(
                id = o1.transactionId,
                expectedVersion = 1L,
                confirmed = true,
                reason = "Duplicate obligation",
                replacementAllocations = listOf(AllocationInput(o2.transactionId, 2_000L)),
                correlationId = "c7"
            )
        )
        assertEquals(2_000L, service.validateAccount(o1.accountId).closingBalanceMinor)
        assertNotNull(db.readDao().getTransaction(o1.transactionId)!!.deletedAt)
        assertEquals(1, db.readDao().getAllocationsForRepayment(r2.transactionId).size)
        assertEquals(o2.transactionId, db.readDao().getAllocationsForRepayment(r2.transactionId).first().obligationId)
        assertEquals(r2Version, db.readDao().getTransaction(r2.transactionId)!!.version)
    }

    @Test
    fun accountClosureRequiresZeroBalanceAndBlocksNewTransactions(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Ian", correlationId = "c1"))
        val lend = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 1_000L, TODAY - 2, correlationId = "c2")
        )
        val account = db.readDao().getAccount(lend.accountId)!!
        assertThrows(DomainException.AccountHasOutstandingBalance::class.java) {
            runBlocking {
                service.closeAccount(CloseAccountCommand(account.id, account.version, "c3"))
            }
        }
        service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.RECEIVE_REPAYMENT, 1_000L, TODAY, correlationId = "c4")
        )
        val updatedAccount = db.readDao().getAccount(account.id)!!
        service.closeAccount(CloseAccountCommand(account.id, updatedAccount.version, "c5"))
        val closed = db.readDao().getAccount(account.id)!!
        assertNotNull(closed.closedAt)
        assertThrows(DomainException.ClosedAccount::class.java) {
            runBlocking {
                service.recordTransaction(
                    RecordTransactionCommand(personId, TransactionType.LEND, 100L, TODAY, correlationId = "c6")
                )
            }
        }
        service.reopenAccount(ReopenAccountCommand(account.id, closed.version, "c7"))
        assertEquals(null, db.readDao().getAccount(account.id)!!.closedAt)
    }

    @Test
    fun idempotentReplayReturnsOriginalAndConflictingHashIsRejected(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Jo", correlationId = "c1"))
        val command = RecordTransactionCommand(
            personId = personId,
            type = TransactionType.LEND,
            amountMinor = 1_500L,
            effectiveDate = TODAY,
            note = "Rent",
            idempotencyKey = "key-1",
            idempotencyHash = "hash-1",
            correlationId = "c2"
        )
        val first = service.recordTransaction(command)
        assertFalse(first.idempotentReplay)
        val replay = service.recordTransaction(command)
        assertEquals(first.transactionId, replay.transactionId)
        assertTrue(replay.idempotentReplay)
        assertEquals(1_500L, replay.closingBalanceMinor)
        assertThrows(DomainException.IdempotencyConflict::class.java) {
            runBlocking {
                service.recordTransaction(command.copy(idempotencyHash = "different", correlationId = "c3"))
            }
        }
        assertEquals(2, db.readDao().getAllAudit().size)
    }

    @Test
    fun everySuccessfulWriteEmitsExactlyOneAggregateAuditEvent(): Unit = runBlocking {
        val personId = service.createPerson(CreatePersonCommand("Kim", correlationId = "c1"))
        service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.LEND, 900L, TODAY - 1, correlationId = "c2")
        )
        val repayment = service.recordTransaction(
            RecordTransactionCommand(personId, TransactionType.RECEIVE_REPAYMENT, 400L, TODAY, correlationId = "c3")
        )
        service.deleteTransaction(
            DeleteTransactionCommand(repayment.transactionId, 1L, true, "Void", correlationId = "c4")
        )
        val audit = db.readDao().getAllAudit()
        assertEquals(4, audit.size)
        assertEquals(listOf("c1", "c2", "c3", "c4"), audit.map { it.correlationId })
        assertTrue(audit[2].afterJson!!.contains("allocationIds"))
        assertTrue(audit.last().afterJson!!.contains("affectedAllocationIds"))
    }

    private companion object {
        val TODAY_MILLIS = EpochDates.parseIsoDate("2026-12-27") * EpochDates.MILLIS_PER_DAY
        val TODAY = EpochDates.parseIsoDate("2026-12-27")
    }
}
