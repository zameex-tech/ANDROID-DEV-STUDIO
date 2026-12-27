package com.haalawallet.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.haalawallet.app.data.db.dao.LedgerReadDao
import com.haalawallet.app.data.db.dao.LedgerWriteDao
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.AuditLogEntity
import com.haalawallet.app.data.db.entity.CurrencyEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.db.entity.RepaymentAllocationEntity
import com.haalawallet.app.data.db.entity.ReportExportEntity
import com.haalawallet.app.data.db.entity.TransactionEntity
import com.haalawallet.app.data.db.entity.WalletSettingsEntity
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_CODE
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_SCALE
import com.haalawallet.app.domain.WalletClock

/**
 * Room database for HAALA WALLET.
 *
 * Version 1 baseline follows docs/HAALA_DATABASE_DESIGN.md §3. Production builds have no
 * destructive migration fallback: an unsupported downgrade or failed migration throws rather
 * than risking data loss. Repository/domain validation is authoritative (D16); SQLite FK,
 * unique, primary-key and NOT NULL constraints provide additional hardening.
 */
@Database(
    entities = [
        CurrencyEntity::class,
        PersonEntity::class,
        AccountEntity::class,
        TransactionEntity::class,
        RepaymentAllocationEntity::class,
        AuditLogEntity::class,
        WalletSettingsEntity::class,
        ReportExportEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class HaalaDatabase : RoomDatabase() {
    abstract fun readDao(): LedgerReadDao

    internal abstract fun writeDao(): LedgerWriteDao

    companion object {
        const val DATABASE_NAME = "haala_wallet.db"

        fun create(context: Context, name: String = DATABASE_NAME, clock: WalletClock): HaalaDatabase =
            Room.databaseBuilder(context, HaalaDatabase::class.java, name)
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(SeedCallback(clock))
                .build()

        fun inMemory(context: Context, clock: WalletClock): HaalaDatabase =
            Room.inMemoryDatabaseBuilder(context, HaalaDatabase::class.java)
                .allowMainThreadQueries()
                .addCallback(SeedCallback(clock))
                .build()
    }

    private class SeedCallback(
        private val clock: WalletClock
    ) : Callback() {
        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            val now = clock.nowMillis()
            db.execSQL(
                "INSERT OR IGNORE INTO currencies (code, scale, name) VALUES (?, ?, ?)",
                arrayOf<Any>(SUPPORTED_CURRENCY_CODE, SUPPORTED_CURRENCY_SCALE, "Sri Lankan Rupee")
            )
            db.execSQL(
                "INSERT OR IGNORE INTO wallet_settings " +
                    "(id, wallet_id, default_currency_code, allow_future_dated, default_allocation_strategy, " +
                    "created_at, updated_at, last_backup_at, last_restore_at, schema_metadata_version) " +
                    "VALUES (1, ?, ?, 0, 'FIFO', ?, ?, NULL, NULL, 1)",
                arrayOf<Any>(clock.newId(), SUPPORTED_CURRENCY_CODE, now, now)
            )
        }

        override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            db.execSQL("PRAGMA foreign_keys = ON")
        }
    }
}
