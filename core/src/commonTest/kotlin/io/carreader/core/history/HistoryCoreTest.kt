package io.carreader.core.history

import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarDateTest {
    @Test
    fun epochDaysRoundTrip() {
        assertEquals(0L, CalendarDate(1970, 1, 1).epochDay)
        assertEquals(20_808L, CalendarDate(2026, 12, 21).epochDay)
        assertEquals(CalendarDate(2024, 2, 29), CalendarDate.ofEpochDay(CalendarDate(2024, 2, 29).epochDay))
        assertEquals(CalendarDate(1969, 12, 31), CalendarDate.ofEpochDay(-1))
        assertEquals(CalendarDate(2026, 8, 3), CalendarDate(2026, 12, 21).plusDays(-140))
        assertEquals(CalendarDate(1969, 12, 31), CalendarDate.ofEpochMillis(-1))
        assertEquals(CalendarDate(2026, 12, 21), CalendarDate.ofEpochMillis(20_808L * 86_400_000L + 86_399_999L))
    }

    @Test
    fun invalidDaysAreRefused() {
        assertNull(CalendarDate.of(2023, 2, 29))
        assertNull(CalendarDate.of(2024, 13, 1))
        assertEquals("2024-02-29", CalendarDate.of(2024, 2, 29).toString())
        assertFailsWith<IllegalArgumentException> { CalendarDate(2100, 2, 29) }
    }
}

class SnapshotParserTest {
    // 59 04 is stripped by the client: DTC 04 01 00, status 28, then records.
    private val twoRecords = "04 01 00 28  01 02 D0 01 02 4F 3E D0 02 26 12 21  02 02 D0 01 02 55 4C D0 02 26 12 22".hexToBytes()

    @Test
    fun splitsRecordsWithKnownLengths() {
        val p = SnapshotParser.parse(twoRecords, mapOf(0xD001 to 3, 0xD002 to 3))
        assertEquals(0x040100, p.dtc)
        assertEquals(0x28, p.status)
        assertNull(p.missingLength)
        assertEquals(listOf(1, 2), p.records.map { it.number })
        assertEquals("02 55 4C", p.records[1].fields[0].data.toHex())
        assertTrue(p.records.all { it.complete })
    }

    @Test
    fun stopsWhereALengthIsUnknownInsteadOfGuessing() {
        val p = SnapshotParser.parse(twoRecords, mapOf(0xD001 to 3))
        assertEquals(0xD002, p.missingLength)
        assertEquals(1, p.stuckRecord)
        val partial = p.records.single()
        assertEquals(1, partial.number)
        assertTrue(!partial.complete)
        assertEquals("D0 02 26 12 21 02 02 D0 01 02 55 4C D0 02 26 12 22", p.rest.toHex())
    }

    @Test
    fun aSingleRecordGivesItsLastIdentifierWhatIsLeft() {
        val one = "04 01 00 28  02 02 D0 01 02 55 4C D0 02 26 12 22 08 15 00".hexToBytes()
        val p = SnapshotParser.parse(one, mapOf(0xD001 to 3), singleRecord = true)
        assertNull(p.missingLength)
        assertEquals("26 12 22 08 15 00", p.records.single().fields[1].data.toHex())
        // An unknown identifier that is not the last one still stops the parse.
        val stuck = SnapshotParser.parse(one, emptyMap(), singleRecord = true)
        assertEquals(0xD001, stuck.missingLength)
    }

    @Test
    fun aFaultWithoutRecordsHasNone() {
        val p = SnapshotParser.parse("04 01 00 28".hexToBytes(), emptyMap())
        assertTrue(p.records.isEmpty())
        assertNull(p.missingLength)
    }

    @Test
    fun aTruncatedFieldIsNotRead() {
        val p = SnapshotParser.parse("04 01 00 28 01 01 D0 01 02 4F".hexToBytes(), mapOf(0xD001 to 3))
        assertTrue(p.records.isEmpty())
        assertNull(p.missingLength, "the length is known, the answer is short")
    }
}

class FieldIdentifierTest {
    @Test
    fun findsTheMileageWindowAndScale() {
        assertEquals(MileageLayout(0, 3, 1.0), FieldIdentifier.mileage("01 80 60".hexToBytes(), 98_400.3))
        // A 4-byte field with a leading zero is one field, not two.
        assertEquals(MileageLayout(0, 4, 1.0), FieldIdentifier.mileage("00 01 80 60".hexToBytes(), 98_400.0))
        // Counted in 0.1 km, after a status byte.
        assertEquals(MileageLayout(1, 3, 0.1), FieldIdentifier.mileage("07 0F 03 C0".hexToBytes(), 98_400.0))
        assertEquals(98_400.0, MileageLayout(1, 3, 0.1).decode("07 0F 03 C0".hexToBytes())!!, 1e-6)
    }

    @Test
    fun noMatchNoGuess() {
        assertNull(FieldIdentifier.mileage("01 80 60".hexToBytes(), 120_000.0))
        assertNull(FieldIdentifier.mileage("01 80 60".hexToBytes(), null))
        // Too few km to tell a mileage from any small number.
        assertNull(FieldIdentifier.mileage("00 01 F4".hexToBytes(), 500.0))
        // Two separate fields that both read as today's mileage: ambiguous.
        assertNull(FieldIdentifier.mileage("01 80 60 01 80 60".hexToBytes(), 98_400.0))
        // Every bit set is "no value".
        assertNull(MileageLayout(0, 3, 1.0).decode("FF FF FF".hexToBytes()))
    }

    @Test
    fun findsTheDate() {
        val today = CalendarDate(2026, 12, 21)
        assertEquals(DateLayout(0, DateEncoding.BCD_YYMMDD), FieldIdentifier.date("26 12 21 10 30 00".hexToBytes(), today))
        assertEquals(DateLayout(0, DateEncoding.BCD_CCYYMMDD), FieldIdentifier.date("20 26 12 21".hexToBytes(), today))
        assertEquals(DateLayout(2, DateEncoding.BINARY_YYMMDD), FieldIdentifier.date("00 00 1A 0C 13".hexToBytes(), today)) // two days slow
        assertEquals(DateLayout(0, DateEncoding.BINARY_YYYYMMDD), FieldIdentifier.date("07 EA 0C 15".hexToBytes(), today))
        assertNull(FieldIdentifier.date("26 12 21".hexToBytes(), CalendarDate(2027, 3, 1)), "a clock months off is no match")
        assertNull(FieldIdentifier.date("26 12 21".hexToBytes(), null))
        assertEquals(CalendarDate(2023, 9, 2), DateLayout(0, DateEncoding.BCD_YYMMDD).decode("23 09 02".hexToBytes()))
        assertNull(DateLayout(0, DateEncoding.BCD_YYMMDD).decode("23 0A 02".hexToBytes()), "not BCD")
    }
}

class MileageTimelineTest {
    private val today = CalendarDate(2026, 12, 21)
    private fun p(y: Int, m: Int, d: Int, km: Double, code: String, verified: Boolean = true) =
        TimelinePoint(CalendarDate(y, m, d), km, TimelineEvent.Fault("01 Engine", code, 1), verified)

    @Test
    fun aLaterLowerMileageIsADecrease() {
        val check = MileageTimeline().check(
            listOf(p(2024, 6, 1, 93_050.0, "B"), p(2023, 3, 14, 151_230.0, "A"), p(2024, 1, 10, 155_410.0, "C")),
            today,
        )
        assertEquals(listOf("A", "C", "B"), check.points.map { (it.event as TimelineEvent.Fault).code })
        val d = check.decreases.single()
        assertEquals("C", (d.earlier.event as TimelineEvent.Fault).code)
        assertEquals("B", (d.later.event as TimelineEvent.Fault).code)
    }

    @Test
    fun smallLagsAndUnverifiedPointsAreNoDecrease() {
        val lag = MileageTimeline().check(listOf(p(2024, 1, 1, 50_000.0, "A"), p(2024, 2, 1, 49_950.0, "B")), today)
        assertTrue(lag.decreases.isEmpty(), "within max(100 km, 1 %)")
        val unverified = MileageTimeline().check(
            listOf(p(2024, 1, 1, 150_000.0, "A", verified = false), p(2024, 2, 1, 90_000.0, "B")), today,
        )
        assertTrue(unverified.decreases.isEmpty())
        // The same day: the order of the records is not known.
        val sameDay = MileageTimeline().check(listOf(p(2024, 1, 1, 150_000.0, "A"), p(2024, 1, 1, 90_000.0, "B")), today)
        assertTrue(sameDay.decreases.isEmpty())
    }

    @Test
    fun impossibleDatesAreSetAside() {
        val check = MileageTimeline().check(
            listOf(p(2030, 1, 1, 200_000.0, "future"), p(2000, 1, 1, 180_000.0, "unset clock"), p(2024, 2, 1, 90_000.0, "B")),
            today, earliest = CalendarDate(2018, 1, 1),
        )
        assertEquals(2, check.ignored.size)
        assertTrue(check.decreases.isEmpty())
    }
}
