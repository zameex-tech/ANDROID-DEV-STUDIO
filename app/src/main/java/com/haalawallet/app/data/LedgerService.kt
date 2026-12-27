package com.haalawallet.app.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.haalawallet.app.data.db.HaalaDatabase
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.db.entity.RepaymentAllocationEntity
import com.haalawallet.app.data.db.entity.TransactionEntity
import com.haalawallet.app.domain.AccountKind
import com.haalawallet.app.domain.AllocationStrategy
import com.haalawallet.app.domain.AuditEntityType
import com.haalawallet.app.domain.DomainException
import com.haalawallet.app.domain.EpochDates
import com.haalawallet.app.domain.MoneyMath
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_CODE
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_SCALE
import com.haalawallet.app.domain.TransactionOrigin
import com.haalawallet.app.domain.TransactionType
import com.haalawallet.app.domain.WalletClock
import com.haalawallet.app.domain.causedBy
import com.haalawallet.app.domain.ledger.AccountInfo
import com.haalawallet.app.domain.ledger.AccountLedgerState
import com.haalawallet.app.domain.ledger.AccountValidator
import com.haalawallet.app.domain.ledger.AllocationLink
import com.haalawallet.app.domain.ledger.LedgerTransaction
import com.haalawallet.app.domain.ledger.PersonNameNormalizer

private const val MAX_NOTE_LENGTH = 1000

/**
 * Single public write facade for the wallet (§5.1). Every command validates and writes inside one
 * Room transaction and emits exactly one aggregate audit event. Read DAOs may be used by the UI,
 * but write DAOs are never exposed outside this service.
 */
class LedgerService(
    private val db: HaalaDatabase,
    private val clock: WalletClock
) {
    private val read get() = db.readDao()
    private val write get() = db.writeDao()
    private val auditor = LedgerAuditWriter(db, clock)

    suspend fun createPerson(command: CreatePersonCommand): String = db.withTransaction {
        val now = clock.nowMillis()
        val id = clock.newId()
        val entity = PersonEntity(
            id = id,
            name = PersonNameNormalizer.cleanDisplay(command.name),
            normalizedName = PersonNameNormalizer.normalize(command.name),
            phone = normalizeOptionalText(command.phone, "phone"),
            note = normalizeOptionalText(command.note, "note"),
            isArchived = false,
            createdAt = now,
            updatedAt = now
        )
        write.insertPerson(entity)
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.PERSON,
                entityId = id,
                action = "CREATE_PERSON",
                occurredAt = now,
                correlationId = command.correlationId,
                after = personSnapshot(entity),
                entityVersion = entity.version
            )
        )
        id
    }

    suspend fun updatePerson(command: UpdatePersonCommand): Unit = db.withTransaction {
        val now = clock.nowMillis()
        val existing = requireActivePerson(command.id)
        val updated = write.updatePersonChecked(
            id = command.id,
            expectedVersion = command.expectedVersion,
            name = PersonNameNormalizer.cleanDisplay(command.name),
            normalizedName = PersonNameNormalizer.normalize(command.name),
            phone = normalizeOptionalText(command.phone, "phone"),
            note = normalizeOptionalText(command.note, "note"),
            isArchived = command.isArchived,
            updatedAt = now
        )
        if (updated != 1) throw DomainException.VersionConflict("Person")
        val after = existing.copy(
            name = PersonNameNormalizer.cleanDisplay(command.name),
            normalizedName = PersonNameNormalizer.normalize(command.name),
            phone = normalizeOptionalText(command.phone, "phone"),
            note = normalizeOptionalText(command.note, "note"),
            isArchived = command.isArchived,
            updatedAt = now,
            version = MoneyMath.add(existing.version, 1L)
        )
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.PERSON,
                entityId = command.id,
                action = "UPDATE_PERSON",
                occurredAt = now,
                correlationId = command.correlationId,
                before = personSnapshot(existing),
                after = personSnapshot(after),
                entityVersion = after.version
            )
        )
    }

    suspend fun archivePerson(command: ArchivePersonCommand): Unit = db.withTransaction {
        val now = clock.nowMillis()
        val existing = requireActivePerson(command.id)
        val updated = write.updatePersonChecked(
            id = command.id,
            expectedVersion = command.expectedVersion,
            name = existing.name,
            normalizedName = existing.normalizedName,
            phone = existing.phone,
            note = existing.note,
            isArchived = command.isArchived,
            updatedAt = now
        )
        if (updated != 1) throw DomainException.VersionConflict("Person")
        val after = existing.copy(
            isArchived = command.isArchived,
            updatedAt = now,
            version = MoneyMath.add(existing.version, 1L)
        )
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.PERSON,
                entityId = command.id,
                action = if (command.isArchived) "ARCHIVE_PERSON" else "UNARCHIVE_PERSON",
                occurredAt = now,
                correlationId = command.correlationId,
                before = personSnapshot(existing),
                after = personSnapshot(after),
                entityVersion = after.version
            )
        )
    }

    suspend fun deleteEmptyPerson(command: DeleteEmptyPersonCommand): Unit = db.withTransaction {
        if (!command.confirmed) {
            throw DomainException.Validation.ConfirmationRequired("Person deletion requires confirmation")
        }
        val now = clock.nowMillis()
        val existing = requireActivePerson(command.id)
        if (read.countAccountsForPerson(command.id) > 0 || read.countTransactionsForPerson(command.id) > 0) {
            throw DomainException.Validation.InvalidInput("Person has accounts or transaction history; archive instead")
        }
        val deleted = write.softDeletePerson(
            id = command.id,
            expectedVersion = command.expectedVersion,
            deletedAt = now,
            updatedAt = now
        )
        if (deleted != 1) throw DomainException.VersionConflict("Person")
        val after = existing.copy(
            deletedAt = now,
            updatedAt = now,
            version = MoneyMath.add(existing.version, 1L)
        )
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.PERSON,
                entityId = command.id,
                action = "SOFT_DELETE_PERSON",
                occurredAt = now,
                correlationId = command.correlationId,
                before = personSnapshot(existing),
                after = personSnapshot(after),
                entityVersion = after.version
            )
        )
    }

    suspend fun recordTransaction(command: RecordTransactionCommand): RecordTransactionResult {
        if (command.idempotencyKey != null) {
            val existing = read.getTransactionByIdempotencyKey(command.idempotencyKey)
            if (existing != null) return idempotentReplay(existing, command)
        }
        return try {
            db.withTransaction { insertTransaction(command) }
        } catch (e: SQLiteConstraintException) {
            if (command.idempotencyKey == null) throw e
            val existing = read.getTransactionByIdempotencyKey(command.idempotencyKey) ?: throw e
            idempotentReplay(existing, command)
        }
    }

    suspend fun editTransaction(command: EditTransactionCommand): Unit = db.withTransaction {
        val now = clock.nowMillis()
        val existing = requireActiveTransaction(command.id)
        if (existing.version != command.expectedVersion) {
            throw DomainException.VersionConflict("Transaction")
        }
        val settings = requireSettings()
        val today = clock.todayEpochDay()
        validateAmountAndDate(command.amountMinor, command.effectiveDate, today, settings.allowFutureDated)
        val account = read.getAccount(existing.accountId) ?: throw DomainException.NotFound.Account(existing.accountId)
        val state = loadAccountState(account)
        val updated = existing.toDomain().copy(
            amountMinor = command.amountMinor,
            effectiveDate = command.effectiveDate,
            note = normalizeNote(command.note),
            updatedAt = now,
            version = MoneyMath.add(existing.version, 1L)
        )
        val existingLinks = LedgerAllocationPlanner.existingLinksFor(state, updated)
        val newLinks = LedgerAllocationPlanner.resolveForEdit(updated, existingLinks, command.allocations, state, now)
        val candidate = LedgerAllocationPlanner.replaceTransactionAndLinks(state, updated, newLinks)
        AccountValidator.validate(candidate, today, settings.allowFutureDated)

        val affected = write.updateTransactionChecked(
            id = command.id,
            expectedVersion = command.expectedVersion,
            amountMinor = updated.amountMinor,
            effectiveDate = updated.effectiveDate,
            note = updated.note,
            updatedAt = now
        )
        if (affected != 1) throw DomainException.VersionConflict("Transaction")
        if (updated.type.isRepayment && command.allocations != null) {
            write.deleteAllocationsForRepayment(command.id)
            write.insertAllocations(newLinks.map { it.toEntity() })
        }
        validateAccount(account.id)
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.TRANSACTION,
                entityId = command.id,
                action = "EDIT_TRANSACTION",
                occurredAt = now,
                correlationId = command.correlationId,
                before = transactionSnapshot(existing.toDomain(), existingLinks),
                after = transactionSnapshot(updated, newLinks),
                entityVersion = updated.version
            )
        )
    }

    suspend fun deleteTransaction(command: DeleteTransactionCommand): Unit = db.withTransaction {
        if (!command.confirmed) {
            throw DomainException.Validation.ConfirmationRequired("Transaction deletion requires confirmation")
        }
        val now = clock.nowMillis()
        val existing = requireActiveTransaction(command.id)
        if (existing.version != command.expectedVersion) {
            throw DomainException.VersionConflict("Transaction")
        }
        val settings = requireSettings()
        val today = clock.todayEpochDay()
        val account = read.getAccount(existing.accountId) ?: throw DomainException.NotFound.Account(existing.accountId)
        val state = loadAccountState(account)
        val domainTx = existing.toDomain()
        val affectedLinks = if (domainTx.type.isObligation) {
            deleteObligation(domainTx, state, command, today, settings.allowFutureDated, now)
        } else {
            deleteRepayment(domainTx, command, now)
        }
        validateAccount(account.id)
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.TRANSACTION,
                entityId = command.id,
                action = "SOFT_DELETE_TRANSACTION",
                occurredAt = now,
                correlationId = command.correlationId,
                reason = command.reason,
                before = transactionSnapshot(domainTx, LedgerAllocationPlanner.existingLinksFor(state, domainTx)),
                after = mapOf(
                    "id" to command.id,
                    "accountId" to account.id,
                    "type" to existing.type,
                    "deletedAt" to now,
                    "deletedReason" to command.reason,
                    "version" to MoneyMath.add(existing.version, 1L)
                ),
                entityVersion = MoneyMath.add(existing.version, 1L),
                allocationIds = affectedLinks
            )
        )
    }

    suspend fun closeAccount(command: CloseAccountCommand): Unit = db.withTransaction {
        val now = clock.nowMillis()
        val account = read.getAccount(command.accountId) ?: throw DomainException.NotFound.Account(command.accountId)
        if (account.version != command.expectedVersion) {
            throw DomainException.VersionConflict("Account")
        }
        if (validateAccount(account.id).closingBalanceMinor != 0L) {
            throw DomainException.AccountHasOutstandingBalance(account.id)
        }
        val updated = write.setAccountClosedAt(command.accountId, command.expectedVersion, now, now)
        if (updated != 1) throw DomainException.VersionConflict("Account")
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.ACCOUNT,
                entityId = command.accountId,
                action = "CLOSE_ACCOUNT",
                occurredAt = now,
                correlationId = command.correlationId,
                before = accountSnapshot(account),
                after = accountSnapshot(account.copy(closedAt = now, updatedAt = now, version = account.version + 1)),
                entityVersion = account.version + 1
            )
        )
    }

    suspend fun reopenAccount(command: ReopenAccountCommand): Unit = db.withTransaction {
        val now = clock.nowMillis()
        val account = read.getAccount(command.accountId) ?: throw DomainException.NotFound.Account(command.accountId)
        if (account.version != command.expectedVersion) {
            throw DomainException.VersionConflict("Account")
        }
        if (account.closedAt == null) {
            throw DomainException.Validation.InvalidInput("Account is not closed: ${command.accountId}")
        }
        val updated = write.setAccountClosedAt(command.accountId, command.expectedVersion, null, now)
        if (updated != 1) throw DomainException.VersionConflict("Account")
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.ACCOUNT,
                entityId = command.accountId,
                action = "REOPEN_ACCOUNT",
                occurredAt = now,
                correlationId = command.correlationId,
                before = accountSnapshot(account),
                after = accountSnapshot(account.copy(closedAt = null, updatedAt = now, version = account.version + 1)),
                entityVersion = account.version + 1
            )
        )
    }

    /** Full-account replay assertion used after mutations (§5.4). */
    suspend fun validateAccount(accountId: String) = AccountValidator.validate(
        state = loadAccountState(read.getAccount(accountId) ?: throw DomainException.NotFound.Account(accountId)),
        todayEpochDay = clock.todayEpochDay(),
        allowFutureDated = requireSettings().allowFutureDated
    )

    private suspend fun insertTransaction(command: RecordTransactionCommand): RecordTransactionResult {
        val now = clock.nowMillis()
        val today = clock.todayEpochDay()
        val settings = requireSettings()
        validateAmountAndDate(command.amountMinor, command.effectiveDate, today, settings.allowFutureDated)
        if ((command.idempotencyKey == null) != (command.idempotencyHash == null)) {
            throw DomainException.Validation.InvalidInput("Idempotency key and hash must both be null or both set")
        }
        val person = requireActivePerson(command.personId)
        if (person.isArchived) throw DomainException.ArchivedPerson(person.id)
        val account = ensureAccount(person.id, command.type.accountKind, today, now)
        if (account.closedAt != null) throw DomainException.ClosedAccount(account.id)

        val state = loadAccountState(account)
        val tx = LedgerTransaction(
            id = clock.newId(),
            accountId = account.id,
            type = command.type,
            amountMinor = command.amountMinor,
            effectiveDate = command.effectiveDate,
            note = normalizeNote(command.note),
            recordedAt = now,
            updatedAt = now,
            idempotencyKey = command.idempotencyKey,
            idempotencyHash = command.idempotencyHash,
            origin = TransactionOrigin.MANUAL
        )
        val allocations = LedgerAllocationPlanner.propose(state, tx, command.allocations, now)
        val candidate = state.copy(
            transactions = state.transactions + tx,
            allocations = state.allocations + allocations
        )
        val validation = AccountValidator.validate(candidate, today, settings.allowFutureDated)

        write.insertTransaction(tx.toEntity())
        if (allocations.isNotEmpty()) write.insertAllocations(allocations.map { it.toEntity() })
        auditor.record(
            AuditEvent(
                entityType = AuditEntityType.TRANSACTION,
                entityId = tx.id,
                action = "RECORD_${tx.type.code}",
                occurredAt = now,
                correlationId = command.correlationId,
                before = mapOf("accountId" to account.id, "personId" to person.id),
                after = transactionSnapshot(tx, allocations) + mapOf(
                    "closingBalanceMinor" to validation.closingBalanceMinor
                ),
                entityVersion = 1L
            )
        )
        return RecordTransactionResult(tx.id, account.id, validation.closingBalanceMinor)
    }

    private suspend fun deleteRepayment(
        tx: LedgerTransaction,
        command: DeleteTransactionCommand,
        now: Long
    ): List<Pair<String, String>> {
        val links = read.getAllocationsForRepayment(tx.id)
        val affected = write.softDeleteTransaction(
            id = tx.id,
            expectedVersion = command.expectedVersion,
            deletedAt = now,
            reason = command.reason,
            updatedAt = now
        )
        if (affected != 1) throw DomainException.VersionConflict("Transaction")
        write.deleteAllocationsForRepayment(tx.id)
        return links.map { it.repaymentId to it.obligationId }
    }

    private suspend fun deleteObligation(
        tx: LedgerTransaction,
        state: AccountLedgerState,
        command: DeleteTransactionCommand,
        today: Long,
        allowFutureDated: Boolean,
        now: Long
    ): List<Pair<String, String>> {
        val links = read.getAllocationsForObligation(tx.id)
        val affectedRepayments = links.map { it.repaymentId }.toSet()
        val replacement = if (links.isEmpty()) {
            emptyList()
        } else {
            command.replacementAllocations ?: throw DomainException.ObligationHasAllocations(tx.id)
        }
        val replacementLinks = if (affectedRepayments.isEmpty()) {
            emptyList()
        } else {
            LedgerAllocationPlanner.normalizeReplacement(replacement, affectedRepayments, tx.id, now)
        }
        val candidate = state.copy(
            transactions = state.transactions.filter { it.id != tx.id },
            allocations = state.allocations.filter {
                it.obligationId != tx.id && it.repaymentId !in affectedRepayments
            } + replacementLinks
        )
        AccountValidator.validate(candidate, today, allowFutureDated)
        val affected = write.softDeleteTransaction(
            id = tx.id,
            expectedVersion = command.expectedVersion,
            deletedAt = now,
            reason = command.reason,
            updatedAt = now
        )
        if (affected != 1) throw DomainException.VersionConflict("Transaction")
        write.deleteAllocationsForObligation(tx.id)
        for (repaymentId in affectedRepayments) {
            write.deleteAllocationsForRepayment(repaymentId)
        }
        if (replacementLinks.isNotEmpty()) write.insertAllocations(replacementLinks.map { it.toEntity() })
        return links.map { it.repaymentId to it.obligationId } + replacementLinks.map {
            it.repaymentId to it.obligationId
        }
    }

    private suspend fun ensureAccount(personId: String, kind: AccountKind, today: Long, now: Long): AccountEntity {
        val existing = read.findAccount(personId, kind.code, SUPPORTED_CURRENCY_CODE)
        if (existing != null) return existing
        val entity = AccountEntity(
            id = clock.newId(),
            personId = personId,
            kind = kind.code,
            currencyCode = SUPPORTED_CURRENCY_CODE,
            openedOn = today,
            createdAt = now,
            updatedAt = now
        )
        write.insertAccount(entity)
        return entity
    }

    private suspend fun requireActivePerson(id: String): PersonEntity {
        val person = read.getPerson(id) ?: throw DomainException.NotFound.Person(id)
        if (person.deletedAt != null) throw DomainException.AlreadyDeleted(id)
        return person
    }

    private suspend fun requireActiveTransaction(id: String): TransactionEntity {
        val tx = read.getTransaction(id) ?: throw DomainException.NotFound.Transaction(id)
        if (tx.deletedAt != null) throw DomainException.AlreadyDeleted(id)
        return tx
    }

    private suspend fun requireSettings() = read.getWalletSettings()
        ?: throw DomainException.Validation.InvalidInput("Wallet settings are missing")

    private suspend fun loadAccountState(account: AccountEntity): AccountLedgerState {
        val transactions = read.getActiveTransactions(account.id).map { it.toDomain() }
        val ids = transactions.map { it.id }.toSet()
        val allocations = read.getActiveRepaymentAllocations()
            .filter { it.repaymentId in ids && it.obligationId in ids }
            .map { it.toDomain() }
        return AccountLedgerState(account.toInfo(), transactions, allocations)
    }

    private suspend fun idempotentReplay(
        existing: TransactionEntity,
        command: RecordTransactionCommand
    ): RecordTransactionResult {
        if (existing.idempotencyHash != command.idempotencyHash) {
            throw DomainException.IdempotencyConflict(command.idempotencyKey.orEmpty())
        }
        return RecordTransactionResult(
            transactionId = existing.id,
            accountId = existing.accountId,
            closingBalanceMinor = validateAccount(existing.accountId).closingBalanceMinor,
            idempotentReplay = true
        )
    }

    private fun validateAmountAndDate(amountMinor: Long, effectiveDate: Long, today: Long, allowFutureDated: Boolean) {
        MoneyMath.enforceTransactionLimit(amountMinor)
        try {
            EpochDates.formatIsoDate(effectiveDate)
        } catch (e: IllegalArgumentException) {
            throw DomainException.Validation.InvalidDate("Invalid effective date: $effectiveDate").causedBy(e)
        }
        if (!allowFutureDated && effectiveDate > today) {
            throw DomainException.Validation.FutureDateNotAllowed(
                "Effective date $effectiveDate is after today $today"
            )
        }
        AccountValidator.validateSettingsFlags(allowFutureDated, AllocationStrategy.FIFO)
    }

    private fun normalizeNote(note: String): String {
        val trimmed = note.trim()
        if (trimmed.length > MAX_NOTE_LENGTH) {
            throw DomainException.Validation.InvalidInput("Note exceeds $MAX_NOTE_LENGTH characters")
        }
        return trimmed
    }

    private fun normalizeOptionalText(value: String?, field: String): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.length > MAX_NOTE_LENGTH) {
            throw DomainException.Validation.InvalidInput("$field exceeds $MAX_NOTE_LENGTH characters")
        }
        return trimmed
    }
}

private fun AccountEntity.toInfo(): AccountInfo = AccountInfo(
    id = id,
    personId = personId,
    kind = AccountKind.fromCode(kind),
    currencyCode = currencyCode,
    scale = SUPPORTED_CURRENCY_SCALE,
    closedAt = closedAt
)

private fun TransactionEntity.toDomain(): LedgerTransaction = LedgerTransaction(
    id = id,
    accountId = accountId,
    type = TransactionType.fromCode(type),
    amountMinor = amountMinor,
    effectiveDate = effectiveDate,
    note = note,
    recordedAt = recordedAt,
    updatedAt = updatedAt,
    deletedAt = deletedAt,
    deletedReason = deletedReason,
    idempotencyKey = idempotencyKey,
    idempotencyHash = idempotencyHash,
    origin = TransactionOrigin.fromCode(origin),
    version = version
)

private fun LedgerTransaction.toEntity(): TransactionEntity = TransactionEntity(
    id = id,
    accountId = accountId,
    type = type.code,
    amountMinor = amountMinor,
    effectiveDate = effectiveDate,
    note = note,
    recordedAt = recordedAt,
    updatedAt = updatedAt,
    deletedAt = deletedAt,
    deletedReason = deletedReason,
    idempotencyKey = idempotencyKey,
    idempotencyHash = idempotencyHash,
    origin = origin.code,
    version = version
)

private fun RepaymentAllocationEntity.toDomain(): AllocationLink = AllocationLink(
    repaymentId = repaymentId,
    obligationId = obligationId,
    amountMinor = amountMinor,
    createdAt = createdAt,
    updatedAt = updatedAt
)

private fun AllocationLink.toEntity(): RepaymentAllocationEntity = RepaymentAllocationEntity(
    repaymentId = repaymentId,
    obligationId = obligationId,
    amountMinor = amountMinor,
    createdAt = createdAt,
    updatedAt = updatedAt
)
