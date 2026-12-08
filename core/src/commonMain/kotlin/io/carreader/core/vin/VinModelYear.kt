package io.carreader.core.vin

/**
 * The model year a VIN carries in position 10, for the manufacturers that put it there. ISO 3779 leaves the
 * position to the manufacturer; it is binding only for cars built for North America (49 CFR 565) and is used by
 * some European makers (the Volkswagen group). A brand module says whether its VINs carry it
 * ([io.carreader.core.brand.BrandModule.vinCarriesModelYear]); for every other car the year stays unknown rather
 * than guessed.
 *
 * The code repeats every 30 years (A = 1980 or 2010 ... Y = 2000 or 2030, 1-9 = 2001-2009 or 2031-2039). What the
 * app measured about the car settles which cycle applies: a car that diagnoses on CAN is from 2003 or later (the
 * first model year ISO 15765-4 was allowed for OBD), a car on an older bus from 2010 or earlier. When both cycles
 * remain possible the result is null.
 */
object VinModelYear {
    private const val CODES = "ABCDEFGHJKLMNPRSTVWXY123456789"
    private const val FIRST_CYCLE = 1980
    private const val CYCLE = 30

    /** First model year of OBD on CAN. */
    const val FIRST_CAN_YEAR = 2003

    /** OBD-II and EOBD cars exist from the early 1990s; nothing older answers this app. */
    const val FIRST_OBD_YEAR = 1991

    /** Last model year a new car could still diagnose on K-line or J1850 only. */
    const val LAST_NON_CAN_YEAR = 2010

    /** North American plants (United States, Canada, Mexico): their VINs follow 49 CFR 565. */
    fun northAmerican(vin: Vin): Boolean = vin.value[0] in '1'..'5'

    /**
     * @param canBus the car diagnoses on CAN
     * @param currentYear the year the app runs in; next year's models may already be on the road
     */
    fun decode(vin: Vin, canBus: Boolean, currentYear: Int): Int? {
        val index = CODES.indexOf(vin.value[9])
        if (index < 0) return null // 0, Z and the letters VINs never use: not a model year
        val possible = if (canBus) FIRST_CAN_YEAR..currentYear + 1 else FIRST_OBD_YEAR..LAST_NON_CAN_YEAR
        val candidates = generateSequence(FIRST_CYCLE + index) { it + CYCLE }
            .takeWhile { it <= possible.last }
            .filter { it in possible }
            .toList()
        return candidates.singleOrNull()
    }

    /** Year of a millisecond timestamp, good to the day at year boundaries, never before [notBefore]. */
    fun yearOf(epochMs: Long, notBefore: Int): Int {
        val days = epochMs / 86_400_000L
        // 400-year Gregorian cycle = 146097 days; average year 365.2425 days.
        val year = 1970 + ((days * 10_000L) / 3_652_425L).toInt()
        return maxOf(year, notBefore)
    }
}
