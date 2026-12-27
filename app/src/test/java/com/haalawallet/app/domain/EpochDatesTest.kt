package com.haalawallet.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class EpochDatesTest {
    @Test
    fun epochDayRoundTripAcrossCenturies() {
        val dates =
            listOf(
                "1970-01-01" to 0L,
                "1969-12-31" to -1L,
                "2000-02-29" to 11016L,
                "1900-03-01" to -25508L,
                "2026-12-27" to 20814L,
                "0001-01-01" to -719162L,
                "9999-12-31" to 2932896L
            )
        for ((iso, expectedDay) in dates) {
            assertEquals("parse $iso", expectedDay, EpochDates.parseIsoDate(iso))
            assertEquals("format $expectedDay", iso, EpochDates.formatIsoDate(expectedDay))
        }
    }

    @Test
    fun invalidDatesAreRejected() {
        assertThrows(DomainException.Validation.InvalidDate::class.java) { EpochDates.parseIsoDate("2026-02-29") }
        assertThrows(DomainException.Validation.InvalidDate::class.java) { EpochDates.parseIsoDate("2026-13-01") }
        assertThrows(DomainException.Validation.InvalidDate::class.java) { EpochDates.parseIsoDate("20260101") }
    }

    @Test
    fun utcTimestampRoundTrip() {
        val timestamp = "2026-12-26T10:15:30Z"
        val millis = EpochDates.parseUtcTimestamp(timestamp)
        assertEquals(timestamp, EpochDates.formatUtcTimestamp(millis))
        assertEquals("1970-01-01T00:00:00Z", EpochDates.formatUtcTimestamp(0L))
        assertThrows(DomainException.BackupError.Format::class.java) { EpochDates.parseUtcTimestamp("2026-12-26") }
        assertThrows(DomainException.BackupError.Format::class.java) {
            EpochDates.parseUtcTimestamp("2026-12-26T25:00:00Z")
        }
    }
}
