package com.haalawallet.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerTypesTest {
    @Test
    fun fourTypesMapToSeparateAccountSidesAndEffects() {
        assertEquals(AccountKind.TO_BE_RECEIVED, TransactionType.LEND.accountKind)
        assertEquals(AccountKind.TO_BE_RECEIVED, TransactionType.RECEIVE_REPAYMENT.accountKind)
        assertEquals(AccountKind.TO_BE_PAID, TransactionType.BORROW.accountKind)
        assertEquals(AccountKind.TO_BE_PAID, TransactionType.PAY_REPAYMENT.accountKind)
        assertEquals(4, TransactionType.entries.size)
        assertEquals(500L, TransactionType.LEND.signedEffect(500L))
        assertEquals(-500L, TransactionType.RECEIVE_REPAYMENT.signedEffect(500L))
        assertEquals(500L, TransactionType.BORROW.signedEffect(500L))
        assertEquals(-500L, TransactionType.PAY_REPAYMENT.signedEffect(500L))
        assertFalse(TransactionType.LEND.compatibleWith(AccountKind.TO_BE_PAID))
        assertTrue(TransactionType.PAY_REPAYMENT.compatibleWith(AccountKind.TO_BE_PAID))
    }

    @Test
    fun deterministicOrderingPutsObligationsBeforeSameDayRepayments() {
        val keys =
            listOf(
                LedgerOrderKey(100, TransactionType.RECEIVE_REPAYMENT.sameDayOrder, 10, "b"),
                LedgerOrderKey(100, TransactionType.LEND.sameDayOrder, 20, "a"),
                LedgerOrderKey(100, TransactionType.LEND.sameDayOrder, 10, "z"),
                LedgerOrderKey(99, TransactionType.RECEIVE_REPAYMENT.sameDayOrder, 1, "c")
            ).sorted()
        assertEquals(listOf("c", "z", "a", "b"), keys.map { it.id })
    }
}
