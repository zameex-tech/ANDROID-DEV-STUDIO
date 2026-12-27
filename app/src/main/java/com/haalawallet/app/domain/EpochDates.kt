package com.haalawallet.app.domain

/**
 * Pure integer calendar conversions (civil date <-> epoch day) with no java.time or
 * timezone conversions. Epoch day is a user-facing calendar date; UTC epoch millis are
 * used only for audit timestamps and tie-breaking.
 */
object EpochDates {
    const val MILLIS_PER_DAY = 86_400_000L

    fun epochDay(year: Int, month: Int, day: Int): Long {
        require(year in 1..9999) { "Year out of range: $year" }
        require(month in 1..12) { "Month out of range: $month" }
        require(day in 1..daysInMonth(year, month)) { "Day out of range: $day" }
        return daysFromCivil(year, month, day)
    }

    fun parseIsoDate(iso: String): Long {
        val match =
            Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").matchEntire(iso.trim())
                ?: throw DomainException.Validation.InvalidDate("Expected YYYY-MM-DD: $iso")
        val year = match.groupValues[1].toInt()
        val month = match.groupValues[2].toInt()
        val day = match.groupValues[3].toInt()
        return try {
            epochDay(year, month, day)
        } catch (e: IllegalArgumentException) {
            throw DomainException.Validation.InvalidDate("Invalid date: $iso").causedBy(e)
        }
    }

    fun formatIsoDate(epochDay: Long): String {
        val (year, month, day) = civilFromDays(epochDay)
        return "%04d-%02d-%02d".format(year, month, day)
    }

    fun isLeapYear(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

    fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> throw IllegalArgumentException("Month out of range: $month")
    }

    /** Howard Hinnant's days_from_civil algorithm, exact for proleptic Gregorian calendar. */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = year.toLong() - if (month <= 2) 1 else 0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = month.toLong() + if (month > 2) -3 else 9
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    /** Inverse of days_from_civil. */
    private fun civilFromDays(z: Long): Triple<Int, Int, Int> {
        val shifted = z + 719468
        val era = (if (shifted >= 0) shifted else shifted - 146096) / 146097
        val doe = shifted - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = mp + if (mp < 10) 3 else -9
        val year = y + if (month <= 2) 1 else 0
        return Triple(year.toInt(), month.toInt(), day.toInt())
    }

    /** Formats UTC epoch millis as ISO-8601 UTC with second precision (backup convention). */
    fun formatUtcTimestamp(epochMillis: Long): String {
        val days = Math.floorDiv(epochMillis, MILLIS_PER_DAY)
        val millisOfDay = Math.floorMod(epochMillis, MILLIS_PER_DAY)
        val secondsOfDay = millisOfDay / 1000
        val (year, month, day) = civilFromDays(days)
        val hour = secondsOfDay / 3600
        val minute = (secondsOfDay % 3600) / 60
        val second = secondsOfDay % 60
        return "%04d-%02d-%02dT%02d:%02d:%02dZ".format(year, month, day, hour, minute, second)
    }

    /** Parses ISO-8601 UTC timestamp with second precision (backup convention). */
    fun parseUtcTimestamp(iso: String): Long {
        val match =
            Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})Z$").matchEntire(iso.trim())
                ?: throw DomainException.BackupError.Format("Expected UTC ISO-8601 timestamp: $iso")
        val day = epochDay(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
        val hour = match.groupValues[4].toInt()
        val minute = match.groupValues[5].toInt()
        val second = match.groupValues[6].toInt()
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            throw DomainException.BackupError.Format("Invalid time: $iso")
        }
        return MoneyMath.add(MoneyMath.multiply(day, MILLIS_PER_DAY), (hour * 3600 + minute * 60 + second) * 1000L)
    }
}
