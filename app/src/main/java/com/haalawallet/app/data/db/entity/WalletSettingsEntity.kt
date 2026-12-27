package com.haalawallet.app.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "wallet_settings",
    indices = [Index("default_currency_code")],
    foreignKeys = [
        ForeignKey(
            entity = CurrencyEntity::class,
            parentColumns = ["code"],
            childColumns = ["default_currency_code"],
            onDelete = ForeignKey.RESTRICT
        )
    ]
)
data class WalletSettingsEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = 1,
    @ColumnInfo(name = "wallet_id")
    val walletId: String,
    @ColumnInfo(name = "default_currency_code")
    val defaultCurrencyCode: String = "LKR",
    @ColumnInfo(name = "allow_future_dated", defaultValue = "0")
    val allowFutureDated: Boolean = false,
    @ColumnInfo(name = "default_allocation_strategy", defaultValue = "FIFO")
    val defaultAllocationStrategy: String = "FIFO",
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
    @ColumnInfo(name = "last_backup_at")
    val lastBackupAt: Long? = null,
    @ColumnInfo(name = "last_restore_at")
    val lastRestoreAt: Long? = null,
    @ColumnInfo(name = "schema_metadata_version", defaultValue = "1")
    val schemaMetadataVersion: Int = 1
)
