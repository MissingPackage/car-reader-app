package io.carreader.core.util

/** A calendar date (proleptic Gregorian, UTC), computed without a date library. */
data class CivilDate(val year: Int, val month: Int, val day: Int) {
    /** "2026-12-21". */
    override fun toString(): String = "$year-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    companion object {
        /** The UTC date of [epochMs] (days-from-civil inverse, H. Hinnant's algorithm). */
        fun fromEpochMs(epochMs: Long): CivilDate {
            val days = epochMs.floorDiv(86_400_000L)
            val z = days + 719_468
            val era = z.floorDiv(146_097L)
            val doe = z - era * 146_097
            val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val y = (yoe + era * 400 + if (m <= 2) 1 else 0).toInt()
            return CivilDate(y, m, d)
        }
    }
}
