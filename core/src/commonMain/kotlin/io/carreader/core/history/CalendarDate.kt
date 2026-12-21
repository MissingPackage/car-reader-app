package io.carreader.core.history

/**
 * A day of the proleptic Gregorian calendar, without a time zone: what a control unit stores next to a fault, and
 * what the phone's clock says today. Common code has no date library, so the conversion to and from a day count
 * is done here (days since 1970-01-01, the civil-calendar algorithm of H. Hinnant, "chrono-compatible low-level
 * date algorithms").
 */
data class CalendarDate(val year: Int, val month: Int, val day: Int) : Comparable<CalendarDate> {
    init {
        require(month in 1..12) { "Month out of range: $month" }
        require(day in 1..daysIn(year, month)) { "Day out of range: $year-$month-$day" }
    }

    /** Days since 1970-01-01. */
    val epochDay: Long
        get() {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val m = month.toLong()
            val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146097 + doe - 719468
        }

    fun plusDays(days: Long): CalendarDate = ofEpochDay(epochDay + days)

    /** Whole days from this date to [other]; negative when [other] is earlier. */
    fun daysUntil(other: CalendarDate): Long = other.epochDay - epochDay

    override fun compareTo(other: CalendarDate): Int = epochDay.compareTo(other.epochDay)

    /** ISO 8601, "2026-12-21". */
    override fun toString(): String =
        "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    companion object {
        private const val MILLIS_PER_DAY = 86_400_000L

        fun isLeap(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

        fun daysIn(year: Int, month: Int): Int = when (month) {
            2 -> if (isLeap(year)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        /** The date, or null when the numbers are not a day of the calendar. */
        fun of(year: Int, month: Int, day: Int): CalendarDate? =
            if (month in 1..12 && day in 1..daysIn(year, month)) CalendarDate(year, month, day) else null

        fun ofEpochDay(epochDay: Long): CalendarDate {
            val z = epochDay + 719468
            val era = (if (z >= 0) z else z - 146096) / 146097
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val y = (yoe + era * 400 + if (m <= 2) 1 else 0).toInt()
            return CalendarDate(y, m, d)
        }

        /** The UTC day of [epochMillis] (a clock reading). */
        fun ofEpochMillis(epochMillis: Long): CalendarDate {
            val days = epochMillis / MILLIS_PER_DAY
            return ofEpochDay(if (epochMillis < 0 && epochMillis % MILLIS_PER_DAY != 0L) days - 1 else days)
        }
    }
}
