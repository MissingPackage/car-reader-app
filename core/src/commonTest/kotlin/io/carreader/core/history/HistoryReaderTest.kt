package io.carreader.core.history

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.link.EcuAddress
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcSource
import io.carreader.core.uds.KwpDtcRecord
import io.carreader.core.uds.NegativeResponseException
import io.carreader.core.uds.SessionReason
import io.carreader.core.uds.UdsClient
import io.carreader.core.uds.UdsDtcRecord
import io.carreader.core.uds.UdsSession
import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryReaderTest {
    private val ecu = EcuDescriptor("01", "Engine", EcuAddress(0x7E0, 0x7E8))
    private val vehicle = VehicleContext(vin = null, manufacturer = null, canBus = true)
    private val today = CalendarDate(2026, 12, 21)
    private val dtc = Dtc("P0401", DtcSource.ECU, failureType = 0x00, statusByte = 0x28)
    private val report = EcuReport(ecu, present = true, dtcs = listOf(dtc))

    /** A unit with fault P0401 (04 01 00): its records, its live identifiers, and what it refuses. */
    private class FakeUnit(
        val all: String,
        val single: Map<Int, String> = emptyMap(),
        val live: Map<Int, String> = emptyMap(),
        val identification: List<Pair<Int, Int>>? = null,
        val extendedOnly: Boolean = false,
    ) : UdsClient {
        var extended = false
        val asked = ArrayList<String>()
        val reasons = ArrayList<SessionReason>()

        override suspend fun startSession(target: EcuAddress, session: UdsSession) {
            extended = session == UdsSession.EXTENDED
        }

        override suspend fun enterExtendedSession(target: EcuAddress, reason: SessionReason) {
            reasons += reason
            extended = true
        }

        override suspend fun testerPresent(target: EcuAddress) {}

        override suspend fun readDataByIdentifier(target: EcuAddress, did: Int): ByteArray {
            asked += "22 ${did.toString(16)}"
            return live[did]?.hexToBytes() ?: throw NegativeResponseException(0x22, 0x31)
        }

        override suspend fun readDtcsByStatus(target: EcuAddress, statusMask: Int): List<UdsDtcRecord> = emptyList()
        override suspend fun readKwpDtcs(target: EcuAddress): List<KwpDtcRecord> = emptyList()
        override suspend fun clearDiagnosticInformation(target: EcuAddress, group: Int) = error("never cleared")

        override suspend fun readDtcSnapshotIdentification(target: EcuAddress): List<Pair<Int, Int>> {
            asked += "19 03"
            return identification ?: throw NegativeResponseException(0x19, 0x12)
        }

        override suspend fun readDtcSnapshotRecords(target: EcuAddress, dtc: Int, record: Int): ByteArray {
            asked += "19 04 ${record.toString(16)}"
            if (extendedOnly && !extended) throw NegativeResponseException(0x19, 0x7E)
            val body = if (record == 0xFF) all else single[record] ?: throw NegativeResponseException(0x19, 0x31)
            return body.hexToBytes()
        }

        override suspend fun readDtcExtendedData(target: EcuAddress, dtc: Int, record: Int): ByteArray =
            "04 01 00 28 01 03".hexToBytes()
    }

    @Test
    fun aLastIdentifierWithoutLiveValueIsReadRecordByRecord() = runTest {
        // D003 cannot be read live, so its length is unknown: the answer for all records cannot be split, one record
        // at a time can (the last identifier takes the rest).
        val unit = FakeUnit(
            all = "04 01 00 28 01 02 D0 01 02 4F 3E D0 03 AA BB 02 02 D0 01 02 55 4C D0 03 CC DD",
            single = mapOf(
                1 to "04 01 00 28 01 02 D0 01 02 4F 3E D0 03 AA BB",
                2 to "04 01 00 28 02 02 D0 01 02 55 4C D0 03 CC DD",
            ),
            live = mapOf(0xD001 to "01 80 60"),
            identification = listOf(0x040100 to 1, 0x040100 to 2, 0x123400 to 1),
        )
        val history = HistoryReader(unit, brand = null, today = today).read(vehicle, listOf(report), currentKm = 98_400.0)
        val fault = history.faults.single()
        assertNull(fault.problem)
        assertEquals(listOf(1, 2), fault.occurrences.map { it.record })
        assertEquals(listOf(151_358.0, 152_908.0), fault.occurrences.map { it.km })
        assertEquals("CC DD", fault.occurrences[1].fields[1].data.toHex())
        assertEquals("01 03", fault.extendedData!!.toHex())
        assertEquals(0xD001, fault.mileageDid)
        assertEquals(2, history.stamps.size)
        // Each identifier is read live once for the whole unit.
        assertEquals(1, unit.asked.count { it == "22 d003" })
    }

    @Test
    fun aRecordAskedAloneTeachesTheLengthForTheWholeAnswer() = runTest {
        val unit = FakeUnit(
            all = "04 01 00 28 01 02 D0 01 02 4F 3E D0 03 AA BB 02 02 D0 01 02 55 4C D0 03 CC DD",
            single = mapOf(1 to "04 01 00 28 01 02 D0 01 02 4F 3E D0 03 AA BB"),
            live = mapOf(0xD001 to "01 80 60"),
        )
        val fault = HistoryReader(unit, brand = null, today = today).read(vehicle, listOf(report), currentKm = 98_400.0).faults.single()
        // Record 1 alone shows D003 is two bytes long; with that, the answer for all records splits whole.
        assertNull(fault.problem)
        assertEquals(listOf(1, 2), fault.occurrences.map { it.record })
        assertEquals(listOf(151_358.0, 152_908.0), fault.occurrences.map { it.km })
        assertTrue("19 03" !in unit.asked, "no record list needed")
    }

    @Test
    fun whatCannotBeSplitIsKeptRawAndNamed() = runTest {
        val unit = FakeUnit(
            all = "04 01 00 28 01 02 D0 01 02 4F 3E D0 03 AA BB 02 02 D0 01 02 55 4C D0 03 CC DD",
            live = mapOf(0xD001 to "01 80 60"),
        )
        val fault = HistoryReader(unit, brand = null, today = today).read(vehicle, listOf(report), currentKm = 98_400.0).faults.single()
        assertTrue(fault.problem!!.contains("D003"), fault.problem)
        assertEquals("D0 03 AA BB 02 02 D0 01 02 55 4C D0 03 CC DD", fault.unparsed!!.toHex())
        // The part before the unknown identifier is still read.
        assertEquals(151_358.0, fault.occurrences.single().km)
        assertTrue(!fault.occurrences.single().complete)
    }

    @Test
    fun aUnitThatWantsTheExtendedSessionGetsItWithTheReasonAndIsHandedBack() = runTest {
        val unit = FakeUnit(all = "04 01 00 28 01 01 D0 01 02 4F 3E", live = mapOf(0xD001 to "01 80 60"), extendedOnly = true)
        val fault = HistoryReader(unit, brand = null, today = today).read(vehicle, listOf(report), currentKm = 98_400.0).faults.single()
        assertEquals(151_358.0, fault.occurrences.single().km)
        assertEquals(listOf(SessionReason.REQUESTED_BY_UNIT), unit.reasons)
        assertTrue(!unit.extended, "handed back in the default session")
    }

    @Test
    fun aRefusedSnapshotIsNamed() = runTest {
        val unit = FakeUnit(all = "")
        val absent = object : UdsClient by unit {
            override suspend fun readDtcSnapshotRecords(target: EcuAddress, dtc: Int, record: Int): ByteArray =
                throw NegativeResponseException(0x19, 0x12)
        }
        val fault = HistoryReader(absent, brand = null, today = today).read(vehicle, listOf(report), currentKm = 98_400.0).faults.single()
        assertTrue(fault.occurrences.isEmpty())
        assertTrue(fault.problem!!.contains("0x12") || fault.problem!!.contains("12"), fault.problem)
    }
}
