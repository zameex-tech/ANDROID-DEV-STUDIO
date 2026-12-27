package com.haalawallet.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.AuditLogEntity
import com.haalawallet.app.data.db.entity.CurrencyEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.db.entity.RepaymentAllocationEntity
import com.haalawallet.app.data.db.entity.ReportExportEntity
import com.haalawallet.app.data.db.entity.TransactionEntity
import com.haalawallet.app.data.db.entity.WalletSettingsEntity

/** Internal write DAO. UI code must never access this; all writes go through LedgerService. */
@Dao
internal interface LedgerWriteDao {
    @Insert
    suspend fun insertCurrency(entity: CurrencyEntity)

    @Insert
    suspend fun insertCurrencies(entities: List<CurrencyEntity>)

    @Insert
    suspend fun insertWalletSettings(entity: WalletSettingsEntity)

    @Update
    suspend fun updateWalletSettings(entity: WalletSettingsEntity)

    @Insert
    suspend fun insertPerson(entity: PersonEntity)

    @Update
    suspend fun updatePerson(entity: PersonEntity)

    @Query(
        "UPDATE people SET name = :name, normalized_name = :normalizedName, phone = :phone, note = :note, " +
            "is_archived = :isArchived, updated_at = :updatedAt, version = version + 1 " +
            "WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL"
    )
    suspend fun updatePersonChecked(
        id: String,
        expectedVersion: Long,
        name: String,
        normalizedName: String,
        phone: String?,
        note: String?,
        isArchived: Boolean,
        updatedAt: Long
    ): Int

    @Query(
        "UPDATE people SET deleted_at = :deletedAt, updated_at = :updatedAt, version = version + 1 " +
            "WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL"
    )
    suspend fun softDeletePerson(id: String, expectedVersion: Long, deletedAt: Long, updatedAt: Long): Int

    @Insert
    suspend fun insertAccount(entity: AccountEntity)

    @Query(
        "UPDATE accounts SET closed_at = :closedAt, updated_at = :updatedAt, version = version + 1 " +
            "WHERE id = :id AND version = :expectedVersion AND closed_at IS NULL"
    )
    suspend fun setAccountClosedAt(id: String, expectedVersion: Long, closedAt: Long?, updatedAt: Long): Int

    @Insert
    suspend fun insertTransaction(entity: TransactionEntity)

    @Query(
        "UPDATE transactions SET amount_minor = :amountMinor, effective_date = :effectiveDate, " +
            "note = :note, updated_at = :updatedAt, version = version + 1 " +
            "WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL"
    )
    suspend fun updateTransactionChecked(
        id: String,
        expectedVersion: Long,
        amountMinor: Long,
        effectiveDate: Long,
        note: String,
        updatedAt: Long
    ): Int

    @Query(
        "UPDATE transactions SET deleted_at = :deletedAt, deleted_reason = :reason, " +
            "updated_at = :updatedAt, version = version + 1 " +
            "WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL"
    )
    suspend fun softDeleteTransaction(
        id: String,
        expectedVersion: Long,
        deletedAt: Long,
        reason: String?,
        updatedAt: Long
    ): Int

    @Insert
    suspend fun insertAllocation(entity: RepaymentAllocationEntity)

    @Insert
    suspend fun insertAllocations(entities: List<RepaymentAllocationEntity>)

    @Query("DELETE FROM repayment_allocations WHERE repayment_id = :repaymentId")
    suspend fun deleteAllocationsForRepayment(repaymentId: String)

    @Query("DELETE FROM repayment_allocations WHERE obligation_id = :obligationId")
    suspend fun deleteAllocationsForObligation(obligationId: String)

    @Query("DELETE FROM repayment_allocations")
    suspend fun deleteAllAllocations()

    @Insert
    suspend fun insertAudit(entity: AuditLogEntity)

    @Insert
    suspend fun insertReportExport(entity: ReportExportEntity)

    // Replace-only restore helpers (called only inside LedgerService within a single transaction).
    @Query("DELETE FROM report_exports")
    suspend fun deleteAllReportExports()

    @Query("DELETE FROM transactions")
    suspend fun deleteAllTransactions()

    @Query("DELETE FROM accounts")
    suspend fun deleteAllAccounts()

    @Query("DELETE FROM people")
    suspend fun deleteAllPeople()

    @Query("DELETE FROM wallet_settings")
    suspend fun deleteAllWalletSettings()

    @Query("DELETE FROM currencies")
    suspend fun deleteAllCurrencies()

    @Query("DELETE FROM audit_log")
    suspend fun deleteAllAudit()

    @Insert
    suspend fun insertPeople(entities: List<PersonEntity>)

    @Insert
    suspend fun insertAccounts(entities: List<AccountEntity>)

    @Insert
    suspend fun insertTransactions(entities: List<TransactionEntity>)

    @Insert
    suspend fun insertAuditLog(entities: List<AuditLogEntity>)

    @Insert
    suspend fun insertReportExports(entities: List<ReportExportEntity>)
}
