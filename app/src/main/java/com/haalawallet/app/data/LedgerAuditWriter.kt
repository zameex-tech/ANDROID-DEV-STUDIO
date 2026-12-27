package com.haalawallet.app.data

import com.haalawallet.app.data.db.HaalaDatabase
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.AuditLogEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.domain.AuditEntityType
import com.haalawallet.app.domain.CanonicalJson
import com.haalawallet.app.domain.WalletClock
import com.haalawallet.app.domain.ledger.AllocationLink
import com.haalawallet.app.domain.ledger.LedgerTransaction

internal data class AuditEvent(
    val entityType: AuditEntityType,
    val entityId: String,
    val action: String,
    val occurredAt: Long,
    val correlationId: String,
    val before: Map<String, Any?>? = null,
    val after: Map<String, Any?>? = null,
    val entityVersion: Long,
    val reason: String? = null,
    val allocationIds: List<Pair<String, String>> = emptyList()
)

/** Writes exactly one aggregate audit event per command, inside the caller's transaction. */
internal class LedgerAuditWriter(
    db: HaalaDatabase,
    private val clock: WalletClock
) {
    private val write = db.writeDao()

    suspend fun record(event: AuditEvent) {
        val afterPayload = if (event.allocationIds.isEmpty()) {
            event.after
        } else {
            (event.after ?: emptyMap()) +
                ("affectedAllocationIds" to event.allocationIds.map { listOf(it.first, it.second) })
        }
        write.insertAudit(
            AuditLogEntity(
                id = clock.newId(),
                entityType = event.entityType.code,
                entityId = event.entityId,
                action = event.action,
                occurredAt = event.occurredAt,
                actor = clock.actor(),
                correlationId = event.correlationId,
                reason = event.reason,
                beforeJson = event.before?.let { CanonicalJson.stringify(it) },
                afterJson = afterPayload?.let { CanonicalJson.stringify(it) },
                entityVersion = event.entityVersion
            )
        )
    }
}

internal fun personSnapshot(entity: PersonEntity): Map<String, Any?> = mapOf(
    "id" to entity.id,
    "name" to entity.name,
    "normalizedName" to entity.normalizedName,
    "phone" to entity.phone,
    "note" to entity.note,
    "isArchived" to entity.isArchived,
    "createdAt" to entity.createdAt,
    "updatedAt" to entity.updatedAt,
    "deletedAt" to entity.deletedAt,
    "version" to entity.version
)

internal fun accountSnapshot(entity: AccountEntity): Map<String, Any?> = mapOf(
    "id" to entity.id,
    "personId" to entity.personId,
    "kind" to entity.kind,
    "currencyCode" to entity.currencyCode,
    "openedOn" to entity.openedOn,
    "closedAt" to entity.closedAt,
    "createdAt" to entity.createdAt,
    "updatedAt" to entity.updatedAt,
    "version" to entity.version
)

internal fun transactionSnapshot(tx: LedgerTransaction, links: List<AllocationLink>): Map<String, Any?> = mapOf(
    "id" to tx.id,
    "accountId" to tx.accountId,
    "type" to tx.type.code,
    "amountMinor" to tx.amountMinor,
    "effectiveDate" to tx.effectiveDate,
    "note" to tx.note,
    "recordedAt" to tx.recordedAt,
    "updatedAt" to tx.updatedAt,
    "deletedAt" to tx.deletedAt,
    "deletedReason" to tx.deletedReason,
    "idempotencyKey" to tx.idempotencyKey,
    "idempotencyHash" to tx.idempotencyHash,
    "origin" to tx.origin.code,
    "version" to tx.version,
    "allocationIds" to links.map { listOf(it.repaymentId, it.obligationId, it.amountMinor) }
)
