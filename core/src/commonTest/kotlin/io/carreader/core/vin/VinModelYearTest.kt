package io.carreader.core.vin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VinModelYearTest {
    private fun vin(code: Char, first: Char = 'W') = Vin("${first}VWZZZ3CZ${code}E512345")

    @Test
    fun decodesTheCycleThatFitsACanCar() {
        assertEquals(2016, VinModelYear.decode(vin('G'), canBus = true, currentYear = 2026))
        assertEquals(2010, VinModelYear.decode(vin('A'), canBus = true, currentYear = 2026))
        assertEquals(2009, VinModelYear.decode(vin('9'), canBus = true, currentYear = 2026))
        assertEquals(2003, VinModelYear.decode(vin('3'), canBus = true, currentYear = 2026))
        // Next year's models are on sale before the year starts.
        assertEquals(2027, VinModelYear.decode(vin('V'), canBus = true, currentYear = 2026))
    }

    @Test
    fun aYearTheMeasuredBusRulesOutStaysUnknown() {
        // 'W' is 1998 or 2028: neither fits a CAN car seen in 2026.
        assertNull(VinModelYear.decode(vin('W'), canBus = true, currentYear = 2026))
        // '2' is 2002 or 2032: before OBD on CAN existed.
        assertNull(VinModelYear.decode(vin('2'), canBus = true, currentYear = 2026))
        // The same codes on a K-line car are the 1990s and 2000s.
        assertEquals(1998, VinModelYear.decode(vin('W'), canBus = false, currentYear = 2026))
        assertEquals(2002, VinModelYear.decode(vin('2'), canBus = false, currentYear = 2026))
        assertEquals(2008, VinModelYear.decode(vin('8'), canBus = false, currentYear = 2026))
        // 'G' is 1986 or 2016: no K-line car of this app's range.
        assertNull(VinModelYear.decode(vin('G'), canBus = false, currentYear = 2026))
    }

    @Test
    fun charactersThatAreNotAYearCodeGiveNothing() {
        assertNull(VinModelYear.decode(vin('0'), canBus = true, currentYear = 2026))
        assertNull(VinModelYear.decode(vin('Z'), canBus = true, currentYear = 2026))
        assertNull(VinModelYear.decode(vin('U'), canBus = true, currentYear = 2026))
    }

    @Test
    fun onceBothCyclesFitTheAnswerIsUnknown() {
        // In 2033 a CAN car coded '3' can be 2003 or 2033.
        assertNull(VinModelYear.decode(vin('3'), canBus = true, currentYear = 2033))
        assertEquals(2004, VinModelYear.decode(vin('4'), canBus = true, currentYear = 2032))
    }

    @Test
    fun northAmericanVinsAndTheClock() {
        assertTrue(VinModelYear.northAmerican(vin('G', first = '1')))
        assertTrue(VinModelYear.northAmerican(vin('G', first = '3')))
        assertFalse(VinModelYear.northAmerican(vin('G')))
        assertEquals(2026, VinModelYear.yearOf(1_796_000_000_000L, notBefore = 2026)) // December 2026
        assertEquals(2027, VinModelYear.yearOf(1_800_000_000_000L, notBefore = 2026)) // January 2027
        assertEquals(2026, VinModelYear.yearOf(0L, notBefore = 2026)) // a phone clock that was never set
    }
}
