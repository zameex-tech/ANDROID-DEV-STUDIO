package com.haalawallet.app.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "audit_log",
    indices = [
        Index(value = ["entity_type", "entity_id", "occurred_at"]),
        Index("occurred_at"),
        Index("correlation_id")
    ]
)
data class AuditLogEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "entity_type")
    val entityType: String,
    @ColumnInfo(name = "entity_id")
    val entityId: String,
    @ColumnInfo(name = "action")
    val action: String,
    @ColumnInfo(name = "occurred_at")
    val occurredAt: Long,
    @ColumnInfo(name = "actor")
    val actor: String? = null,
    @ColumnInfo(name = "correlation_id")
    val correlationId: String,
    @ColumnInfo(name = "reason")
    val reason: String? = null,
    @ColumnInfo(name = "before_json")
    val beforeJson: String? = null,
    @ColumnInfo(name = "after_json")
    val afterJson: String? = null,
    @ColumnInfo(name = "entity_version")
    val entityVersion: Long? = null
)
