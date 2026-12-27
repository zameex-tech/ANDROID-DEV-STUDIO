package com.haalawallet.app.data.db

import androidx.test.core.app.ApplicationProvider
import com.haalawallet.app.data.db.entity.AccountEntity
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.db.entity.RepaymentAllocationEntity
import com.haalawallet.app.data.db.entity.TransactionEntity
import com.haalawallet.app.domain.FixedWalletClock
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_CODE
import com.haalawallet.app.domain.SUPPORTED_CURRENCY_SCALE
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HaalaDatabaseTest {

    private lateinit var db: HaalaDatabase
    private val clock = FixedWalletClock(EPOCH_DAY_2026_MILLIS)

    @Before
    fun setUp() {
        db = HaalaDatabase.inMemory(ApplicationProvider.getApplicationContext(), clock)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun freshInstallSeedsLkrAndWalletSettings(): Unit = runBlocking {
        val currencies = db.readDao().getCurrencies()
        assertEquals(1, currencies.size)
        assertEquals(SUPPORTED_CURRENCY_CODE, currencies.first().code)
        assertEquals(SUPPORTED_CURRENCY_SCALE, currencies.first().scale)

        val settings = db.readDao().getWalletSettings()
        assertNotNull(settings)
        assertEquals(SUPPORTED_CURRENCY_CODE, settings!!.defaultCurrencyCode)
        assertEquals(false, settings.allowFutureDated)
        assertEquals("FIFO", settings.defaultAllocationStrategy)
        assertEquals(1, settings.schemaMetadataVersion)
    }

    @Test
    fun foreignKeysAndUniqueConstraintsAreEnforced(): Unit = runBlocking {
        val now = clock.nowMillis()
        assertThrows(Exception::class.java) {
            runBlocking {
                db.writeDao().insertAccount(
                    AccountEntity(
                        id = "acc-orphan",
                        personId = "missing-person",
                        kind = "TO_BE_RECEIVED",
                        currencyCode = SUPPORTED_CURRENCY_CODE,
                        openedOn = 0,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }

        db.writeDao().insertPerson(
            PersonEntity(
                id = "p1",
                name = "Alice",
                normalizedName = "alice",
                createdAt = now,
                updatedAt = now
            )
        )
        val account = AccountEntity(
            id = "acc1",
            personId = "p1",
            kind = "TO_BE_RECEIVED",
            currencyCode = SUPPORTED_CURRENCY_CODE,
            openedOn = 0,
            createdAt = now,
            updatedAt = now
        )
        db.writeDao().insertAccount(account)
        assertThrows(Exception::class.java) {
            runBlocking {
                db.writeDao().insertAccount(account.copy(id = "acc2"))
            }
        }

        val obligation = TransactionEntity(
            id = "t1",
            accountId = "acc1",
            type = "LEND",
            amountMinor = 1000,
            effectiveDate = 0,
            recordedAt = now,
            updatedAt = now,
            idempotencyKey = "key-1",
            idempotencyHash = "hash-1"
        )
        val repayment = TransactionEntity(
            id = "t2",
            accountId = "acc1",
            type = "RECEIVE_REPAYMENT",
            amountMinor = 1000,
            effectiveDate = 1,
            recordedAt = now,
            updatedAt = now
        )
        db.writeDao().insertTransaction(obligation)
        db.writeDao().insertTransaction(repayment)
        assertThrows(Exception::class.java) {
            runBlocking {
                db.writeDao().insertTransaction(obligation.copy(id = "t3"))
            }
        }

        db.writeDao().insertAllocation(
            RepaymentAllocationEntity("t2", "t1", 1000, now, now)
        )
        assertThrows(Exception::class.java) {
            runBlocking {
                db.writeDao().insertAllocation(
                    RepaymentAllocationEntity("t2", "t1", 1, now, now)
                )
            }
        }
    }

    @Test
    fun exportedSchemaJsonExists() {
        val relative = "com.haalawallet.app.data.db.HaalaDatabase/1.json"
        val schemaFile = listOf(
            java.io.File("schemas", relative),
            java.io.File("app/schemas", relative)
        ).firstOrNull { it.exists() }
        assertNotNull("Room schema JSON must be exported under app/schemas", schemaFile)
    }

    private companion object {
        const val EPOCH_DAY_2026_MILLIS = 1_796_659_200_000L // 2026-12-27T00:00:00Z
    }
}
