package com.haalawallet.app.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.AuditLogEntity
import com.haalawallet.app.data.db.entity.CurrencyEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.db.entity.RepaymentAllocationEntity
import com.haalawallet.app.data.db.entity.ReportExportEntity
import com.haalawallet.app.data.db.entity.TransactionEntity
import com.haalawallet.app.data.db.entity.WalletSettingsEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LedgerReadDao {
    @Query("SELECT * FROM currencies ORDER BY code")
    suspend fun getCurrencies(): List<CurrencyEntity>

    @Query("SELECT * FROM currencies WHERE code = :code")
    suspend fun getCurrency(code: String): CurrencyEntity?

    @Query("SELECT * FROM wallet_settings WHERE id = 1")
    suspend fun getWalletSettings(): WalletSettingsEntity?

    @Query("SELECT * FROM wallet_settings WHERE id = 1")
    fun observeWalletSettings(): Flow<WalletSettingsEntity?>

    @Query("SELECT * FROM people WHERE id = :id")
    suspend fun getPerson(id: String): PersonEntity?

    @Query("SELECT * FROM people WHERE deleted_at IS NULL ORDER BY normalized_name, id")
    suspend fun getActivePeople(): List<PersonEntity>

    @Query("SELECT * FROM people WHERE deleted_at IS NULL ORDER BY normalized_name, id")
    fun observeActivePeople(): Flow<List<PersonEntity>>

    @Query(
        "SELECT * FROM people WHERE deleted_at IS NULL AND " +
            "(normalized_name LIKE '%' || :query || '%' OR phone LIKE '%' || :query || '%') " +
            "ORDER BY normalized_name, id"
    )
    suspend fun searchPeople(query: String): List<PersonEntity>

    @Query("SELECT COUNT(*) FROM accounts WHERE person_id = :personId")
    suspend fun countAccountsForPerson(personId: String): Int

    @Query(
        "SELECT COUNT(*) FROM transactions t " +
            "INNER JOIN accounts a ON a.id = t.account_id WHERE a.person_id = :personId"
    )
    suspend fun countTransactionsForPerson(personId: String): Int

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun getAccount(id: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE person_id = :personId AND kind = :kind AND currency_code = :currencyCode")
    suspend fun findAccount(personId: String, kind: String, currencyCode: String): AccountEntity?

    @Query("SELECT * FROM accounts ORDER BY person_id, kind")
    suspend fun getAccounts(): List<AccountEntity>

    @Query("SELECT * FROM accounts ORDER BY person_id, kind")
    fun observeAccounts(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM transactions WHERE id = :id")
    suspend fun getTransaction(id: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE idempotency_key = :key")
    suspend fun getTransactionByIdempotencyKey(key: String): TransactionEntity?

    @Query(
        "SELECT * FROM transactions WHERE account_id = :accountId AND deleted_at IS NULL " +
            "ORDER BY effective_date, recorded_at, id"
    )
    suspend fun getActiveTransactions(accountId: String): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE deleted_at IS NULL ORDER BY effective_date, recorded_at, id")
    suspend fun getAllActiveTransactions(): List<TransactionEntity>

    @Query("SELECT * FROM transactions ORDER BY effective_date, recorded_at, id")
    suspend fun getAllTransactionsIncludingDeleted(): List<TransactionEntity>

    @Query(
        "SELECT * FROM transactions WHERE account_id = :accountId AND deleted_at IS NULL " +
            "ORDER BY effective_date, recorded_at, id"
    )
    fun observeActiveTransactions(accountId: String): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE account_id = :accountId AND deleted_at IS NULL " +
            "AND effective_date < :fromDate ORDER BY effective_date, recorded_at, id")
    suspend fun getTransactionsBeforeDate(accountId: String, fromDate: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE account_id = :accountId AND deleted_at IS NULL " +
            "AND effective_date >= :fromDate AND effective_date <= :toDate " +
            "ORDER BY effective_date, recorded_at, id")
    suspend fun getTransactionsInDateRange(accountId: String, fromDate: Long, toDate: Long): List<TransactionEntity>

    @Query("SELECT * FROM accounts WHERE person_id = :personId AND kind = :kind AND currency_code = 'LKR'")
    suspend fun getPersonAccount(personId: String, kind: String): AccountEntity?

    @Query("SELECT * FROM repayment_allocations ORDER BY repayment_id, obligation_id")
    suspend fun getAllAllocations(): List<RepaymentAllocationEntity>

    @Query(
        "SELECT a.* FROM repayment_allocations a " +
            "INNER JOIN transactions r ON r.id = a.repayment_id " +
            "WHERE r.deleted_at IS NULL ORDER BY a.repayment_id, a.obligation_id"
    )
    suspend fun getActiveRepaymentAllocations(): List<RepaymentAllocationEntity>

    @Query("SELECT * FROM repayment_allocations WHERE repayment_id = :repaymentId ORDER BY obligation_id")
    suspend fun getAllocationsForRepayment(repaymentId: String): List<RepaymentAllocationEntity>

    @Query("SELECT * FROM repayment_allocations WHERE obligation_id = :obligationId ORDER BY repayment_id")
    suspend fun getAllocationsForObligation(obligationId: String): List<RepaymentAllocationEntity>

    @Query("SELECT * FROM audit_log ORDER BY occurred_at DESC, id DESC LIMIT :limit")
    suspend fun getRecentAudit(limit: Int): List<AuditLogEntity>

    @Query("SELECT * FROM audit_log ORDER BY occurred_at, id")
    suspend fun getAllAudit(): List<AuditLogEntity>

    @Query("SELECT COUNT(*) FROM audit_log WHERE correlation_id = :correlationId")
    suspend fun countAuditByCorrelation(correlationId: String): Int

    @Query("SELECT * FROM report_exports ORDER BY generated_at, id")
    suspend fun getReportExports(): List<ReportExportEntity>

    @Query("SELECT * FROM report_exports WHERE id = :id")
    suspend fun getReportExport(id: String): ReportExportEntity?
}
