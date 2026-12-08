package io.carreader.core.brand.obdb

import io.carreader.core.brand.DataFit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObdbSignalTableTest {
    // hdr|rax|did|din|fyFrom|fyTo|fyYears|id|path|name|bix|len|sign|blsb|mul|div|add|min|max|nullmin|nullmax|unit|map
    private fun row(id: String, name: String, bix: Int, len: Int, div: String = "", unit: String = "volts", from: String = "", to: String = "", did: String = "1004") =
        "18DA40F1|18DAF140|$did||$from|$to||$id|Battery|$name|$bix|$len|0|0||$div|||||| $unit|".replace("| $unit|", "|$unit|")

    private fun set(source: String, vararg rows: String) = rows.map { ObdbSignalTable.parseLine(it, source) }

    private fun names(vararg sets: List<ObdbSignal>) = ObdbSignalTable.merged(sets.toList(), 0x18DA40F1, null).map { it.name }

    @Test
    fun parsesFullIds() {
        val s = ObdbSignalTable.parseLine(row("A", "V", 0, 8), "OBDb X-1")
        assertEquals(0x18DA40F1, s.header)
        assertEquals(0x18DAF140, s.responseId)
        assertEquals(true, s.extendedId)
    }

    @Test
    fun identicalLayoutsCollapseAndKeepTheirName() {
        assertEquals(listOf("Battery voltage"), names(set("OBDb Fiat-500X", row("A", "Battery voltage", 0, 8, "10")), set("OBDb Jeep-Renegade", row("B", "Battery voltage, BCM", 0, 8, "10"))))
    }

    @Test
    fun conflictingLayoutsAreTaggedWithModelAndYears() {
        val fiat500 = set("OBDb Fiat-500", row("A", "Battery voltage", 0, 8, "10", to = "2019"), row("B", "Battery voltage", 0, 16, "1000", from = "2020"))
        val x = set("OBDb Fiat-500X", row("C", "Battery voltage", 0, 8, "20"))
        assertEquals(
            listOf("Battery voltage (Fiat 500, up to 2019)", "Battery voltage (Fiat 500, from 2020)", "Battery voltage (Fiat 500X)"),
            names(fiat500, x),
        )
    }

    @Test
    fun sameLayoutButOtherUnitIsAConflict() {
        assertEquals(
            listOf("Speed (Jeep Renegade)", "Speed (Jeep Compass)"),
            names(set("OBDb Jeep-Renegade", row("A", "Speed", 0, 8, unit = "kilometersPerHour")), set("OBDb Jeep-Compass", row("B", "Speed", 0, 8, unit = "scalar"))),
        )
    }

    @Test
    fun fieldsOfOneDidAreNotConflicts() {
        val tires = set("OBDb Jeep-Wrangler", row("A", "Front left", 0, 8, unit = "kilopascal"), row("B", "Front right", 8, 8, unit = "kilopascal"))
        assertEquals(listOf("Front left", "Front right"), names(tires))
    }

    @Test
    fun duplicateNamesGetTheirDid() {
        val t = set("OBDb Peugeot-308", row("A", "Same", 0, 8, did = "D604"), row("B", "Same", 0, 8, did = "D605"))
        assertEquals(listOf("Same (DID D604)", "Same (DID D605)"), names(t))
    }

    /** A format 5 row: format 4 (service, extended address) plus the model years the row is not verified for. */
    private fun row5(id: String, name: String, bix: Int = 0, from: String = "", to: String = "", dyFrom: String = "", dyTo: String = "", dyYears: String = "") =
        row(id, name, bix, 8, "10", from = from, to = to) + "|22||$dyFrom|$dyTo|$dyYears"

    private fun fits(sets: List<List<ObdbSignal>>, year: Int?, modelKnown: Boolean = false) =
        ObdbSignalTable.merged(sets, 0x18DA40F1, year, modelKnown = modelKnown).associate { it.key to it.fit }

    @Test
    fun parsesTheYearsARowIsNotVerifiedFor() {
        // OBDb dbgfilter {"to": 2019, "years": [2021], "from": 2027}: verified for 2020 and 2022-2026 only.
        val s = ObdbSignalTable.parseLine(row5("A", "V", dyFrom = "2027", dyTo = "2019", dyYears = "2021"), "OBDb X-1")
        assertTrue(s.hasUnverifiedYears)
        assertEquals(listOf(2015, 2019, 2021, 2027, 2030), (2015..2030).filter(s::unverifiedFor).let { u -> listOf(2015, 2019, 2021, 2027, 2030).filter { it in u } })
        assertEquals(listOf(2020, 2022, 2023, 2024, 2025, 2026), (2015..2030).filterNot(s::unverifiedFor))
        // Older formats have no such columns: nothing is marked.
        val old = ObdbSignalTable.parseLine(row("A", "V", 0, 8), "OBDb X-1")
        assertFalse(old.hasUnverifiedYears)
        assertNull(old.yearDoubt(null))
    }

    @Test
    fun aKnownModelMatchesUnlessTheYearRaisesADoubt() {
        val table = listOf(set("OBDb Fiat-500X", row5("PLAIN", "Plain"), row5("DBG", "Checked for 2020 on", bix = 8, dyTo = "2019"), row5("FROM", "From 2020", bix = 16, from = "2020")))
        assertEquals(
            mapOf("PLAIN" to DataFit.MATCHED, "DBG" to DataFit.MATCHED, "FROM" to DataFit.MATCHED),
            fits(table, 2021, modelKnown = true),
        )
        // 2018: the row for 2020 on does not apply at all, the unverified one is kept and marked.
        assertEquals(mapOf("PLAIN" to DataFit.MATCHED, "DBG" to DataFit.YEAR_UNVERIFIED), fits(table, 2018, modelKnown = true))
        // No year: rows that depend on it say so.
        assertEquals(
            mapOf("PLAIN" to DataFit.MATCHED, "DBG" to DataFit.YEAR_UNKNOWN, "FROM" to DataFit.YEAR_UNKNOWN),
            fits(table, null, modelKnown = true),
        )
    }

    @Test
    fun anUnknownModelTrustsOnlyWhatTheTablesAgreeOn() {
        val a = set("OBDb Jeep-Renegade", row5("A_BOTH", "In both"), row5("A_ONLY", "Renegade only", bix = 8), row5("A_CLASH", "Voltage", bix = 16))
        val b = set(
            "OBDb Jeep-Compass", row5("B_BOTH", "In both"),
            row("B_CLASH", "Temperature", 16, 8, "", unit = "celsius") + "|22||||",
        )
        val merged = ObdbSignalTable.merged(listOf(a, b), 0x18DA40F1, 2020)
        assertEquals(
            mapOf("A_BOTH" to DataFit.COMMON, "A_ONLY" to DataFit.SINGLE_MODEL, "A_CLASH" to DataFit.MODEL_CONFLICT, "B_CLASH" to DataFit.MODEL_CONFLICT),
            merged.associate { it.key to it.fit },
        )
        // The model of the table is there for the texts, and conflicting variants carry it in their name.
        assertEquals("Jeep Renegade", merged.first { it.key == "A_ONLY" }.origin)
        assertEquals(listOf("Voltage (Jeep Renegade)", "Temperature (Jeep Compass)"), merged.filter { it.fit == DataFit.MODEL_CONFLICT }.map { it.name })
        assertFalse(DataFit.SINGLE_MODEL.verified || DataFit.MODEL_CONFLICT.verified || DataFit.YEAR_UNKNOWN.verified || DataFit.YEAR_UNVERIFIED.verified)
        assertTrue(DataFit.COMMON.verified && DataFit.MATCHED.verified)
        // A brand with one table has nothing to compare with.
        assertEquals(setOf(DataFit.SINGLE_MODEL), ObdbSignalTable.merged(listOf(a), 0x18DA40F1, 2020).map { it.fit }.toSet())
    }
}
