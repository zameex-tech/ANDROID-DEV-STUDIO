package com.haalawallet.app.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "report_exports",
    foreignKeys = [
        ForeignKey(
            entity = PersonEntity::class,
            parentColumns = ["id"],
            childColumns = ["person_id"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = CurrencyEntity::class,
            parentColumns = ["code"],
            childColumns = ["currency_code"],
            onDelete = ForeignKey.RESTRICT
        )
    ],
    indices = [
        Index(value = ["report_type", "generated_at"]),
        Index(value = ["person_id", "generated_at"]),
        Index(value = ["account_id", "generated_at"]),
        Index("currency_code")
    ]
)
data class ReportExportEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "report_type")
    val reportType: String,
    @ColumnInfo(name = "generated_at")
    val generatedAt: Long,
    @ColumnInfo(name = "as_of_date")
    val asOfDate: Long? = null,
    @ColumnInfo(name = "from_date")
    val fromDate: Long? = null,
    @ColumnInfo(name = "person_id")
    val personId: String? = null,
    @ColumnInfo(name = "account_id")
    val accountId: String? = null,
    @ColumnInfo(name = "currency_code")
    val currencyCode: String? = null,
    @ColumnInfo(name = "parameters_json")
    val parametersJson: String,
    @ColumnInfo(name = "model_json")
    val modelJson: String,
    @ColumnInfo(name = "file_uri")
    val fileUri: String? = null,
    @ColumnInfo(name = "file_sha256")
    val fileSha256: String? = null,
    @ColumnInfo(name = "model_schema_version", defaultValue = "1")
    val modelSchemaVersion: Int = 1
)
