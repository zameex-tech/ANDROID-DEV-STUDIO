package com.haalawallet.app.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "transactions",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.RESTRICT
        )
    ],
    indices = [
        Index(value = ["idempotency_key"], unique = true),
        Index(value = ["account_id", "deleted_at", "effective_date", "recorded_at", "id"]),
        Index(value = ["account_id", "type", "deleted_at"]),
        Index(value = ["deleted_at", "effective_date"])
    ]
)
data class TransactionEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "amount_minor")
    val amountMinor: Long,
    @ColumnInfo(name = "effective_date")
    val effectiveDate: Long,
    @ColumnInfo(name = "note", defaultValue = "")
    val note: String = "",
    @ColumnInfo(name = "recorded_at")
    val recordedAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
    @ColumnInfo(name = "deleted_at")
    val deletedAt: Long? = null,
    @ColumnInfo(name = "deleted_reason")
    val deletedReason: String? = null,
    @ColumnInfo(name = "idempotency_key")
    val idempotencyKey: String? = null,
    @ColumnInfo(name = "idempotency_hash")
    val idempotencyHash: String? = null,
    @ColumnInfo(name = "origin", defaultValue = "MANUAL")
    val origin: String = "MANUAL",
    @ColumnInfo(name = "version", defaultValue = "1")
    val version: Long = 1L
)
