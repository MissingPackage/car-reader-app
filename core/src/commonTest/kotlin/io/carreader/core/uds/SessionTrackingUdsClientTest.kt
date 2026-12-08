package io.carreader.core.uds

import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.IdentificationDid
import io.carreader.core.brand.ScaledDataItem
import io.carreader.core.brand.SignalFormat
import io.carreader.core.brand.UdsBrandModule
import io.carreader.core.brand.VehicleContext
import io.carreader.core.link.EcuAddress
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The extended session is opened for a stated reason only, once per unit, and closed only where it was opened. */
class SessionTrackingUdsClientTest {
    private val engine = EcuDescriptor("01", "Engine", EcuAddress(0x7E0, 0x7E8))
    private val gearbox = EcuDescriptor("02", "Gearbox", EcuAddress(0x7E1, 0x7E9))
    private val plain = ScaledDataItem("P", "Plain", 0x2613, SignalFormat(bitLength = 8, max = 255.0))
    private val ext1 = ScaledDataItem("X1", "Ext 1", 0x2614, SignalFormat(bitLength = 8, max = 255.0), requiredSession = 0x03)
    private val ext2 = ScaledDataItem("X2", "Ext 2", 0x2615, SignalFormat(bitLength = 8, max = 255.0), requiredSession = 0x03)

    private inner class Brand : UdsBrandModule(GenericDtcText.None) {
        override val id = "t"
        override val displayName = "t"
        override fun supports(vehicle: VehicleContext) = true
        override fun ecuCatalog(vehicle: VehicleContext) = listOf(engine, gearbox)
        override val identificationDids = listOf(IdentificationDid("Part number", 0xF187), IdentificationDid("Software version", 0xF189))
        override fun dataCatalog(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> = listOf(plain, ext1, ext2)
    }

    private var now = 0L
    private val reasons = ArrayList<Pair<Int, SessionReason>>()

    private fun client(link: ScriptedLink) = SessionTrackingUdsClient(
        DefaultUdsClient(link),
        ExtendedSessions(permit = { target, reason -> reasons += target.requestId to reason }, clock = { now }),
    )

    private fun car() = ScriptedLink()
        .on(0x7E0, "22 F1 87", "62 F1 87 41 42")
        .on(0x7E0, "19 02 FF", "59 02 FF")
        .on(0x7E0, "10 03", "50 03 00 32 01 F4")
        .on(0x7E0, "10 01", "50 01 00 32 01 F4")
        .on(0x7E0, "22 26 13", "62 26 13 05")
        .on(0x7E0, "22 26 14", "62 26 14 07")
        .on(0x7E0, "22 26 15", "62 26 15 09")

    @Test
    fun anIdentifierTheUnitDoesNotHaveNeverOpensASession() = runTest {
        // 0x31 requestOutOfRange and 0x22 conditionsNotCorrect are ordinary answers, not a request for a session.
        for (nrc in listOf("31", "22", "11", "12", "33")) {
            val link = car().on(0x7E0, "22 F1 89", "7F 22 $nrc")
            val report = Brand().scan(engine, client(link))
            assertTrue(report.present)
            assertEquals(0, link.count(0x7E0, "1003"), "NRC $nrc opened the extended session")
            assertEquals(0, link.count(0x7E0, "1001"), "NRC $nrc: nothing to hand back")
        }
        assertTrue(reasons.isEmpty())
    }

    @Test
    fun theUnitAskingForAnotherSessionGetsItOnceAndIsHandedBack() = runTest {
        for (nrc in listOf("7F", "7E")) {
            reasons.clear()
            val link = car().on(0x7E0, "22 F1 89", "7F 22 $nrc", "62 F1 89 30 31")
            val report = Brand().scan(engine, client(link))
            assertEquals(listOf("Part number" to "AB", "Software version" to "01"), report.identification)
            assertEquals(1, link.count(0x7E0, "1003"))
            assertEquals(1, link.count(0x7E0, "1001"))
            assertEquals(listOf(0x7E0 to SessionReason.REQUESTED_BY_UNIT), reasons)
        }
    }

    @Test
    fun declaredRowsOpenTheSessionOncePerUnitNotOncePerRow() = runTest {
        val link = car()
        val uds = client(link)
        val brand = Brand()
        repeat(3) {
            assertNotNull(brand.readData(engine, plain, uds))
            assertEquals(7.0, brand.readData(engine, ext1, uds)!!.value)
            assertEquals(9.0, brand.readData(engine, ext2, uds)!!.value)
        }
        assertEquals(1, link.count(0x7E0, "1003"), "sent: ${link.sent.map { it.second }}")
        assertEquals(listOf(0x7E0 to SessionReason.DECLARED_BY_TABLE), reasons)
        assertEquals(0, link.count(0x7E0, "1001"))
        uds.leaveAllExtendedSessions()
        assertEquals(1, link.count(0x7E0, "1001"))
        uds.leaveAllExtendedSessions()
        assertEquals(1, link.count(0x7E0, "1001"), "handed back once")
    }

    @Test
    fun aRowWithoutTheDeclarationNeverOpensTheSession() = runTest {
        val link = car()
        val uds = client(link)
        assertNotNull(Brand().readData(engine, plain, uds))
        uds.leaveAllExtendedSessions()
        assertEquals(0, link.count(0x7E0, "1003"))
        assertEquals(0, link.count(0x7E0, "1001"))
    }

    @Test
    fun theDefaultSessionIsRequestedOnlyWhereTheExtendedOneWasOpened() = runTest {
        val link = car().on(0x7E1, "10 01", "50 01 00 32 01 F4")
        val uds = client(link)
        uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        uds.leaveExtendedSession(gearbox.address)
        uds.startSession(gearbox.address, UdsSession.DEFAULT)
        assertEquals(0, link.count(0x7E1, "1001"), "the gearbox was never taken out of its default session")
        uds.leaveExtendedSession(engine.address)
        assertEquals(1, link.count(0x7E0, "1001"))
    }

    @Test
    fun anOldSessionIsOpenedAgainForReadingAndStillHandedBack() = runTest {
        val link = car()
        val uds = client(link)
        uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        now += 2_000
        uds.readDataByIdentifier(engine.address, 0x2614) // any answer restarts the unit's S3 timer
        now += 3_000
        uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        assertEquals(1, link.count(0x7E0, "1003"), "still open: 3 s since the last request")
        now += 6_000 // by now the unit may have gone back to its default session by itself (S3 = 5 s)
        uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        assertEquals(2, link.count(0x7E0, "1003"), "not relied on for reading: opened again")
        // ... or it may not: requests this client does not see (functional OBD-II ones) restart its timer too.
        now += 60_000
        uds.leaveExtendedSession(engine.address)
        assertEquals(1, link.count(0x7E0, "1001"), "a unit that was sent 10 03 is handed back, however long ago")
        uds.leaveExtendedSession(engine.address)
        uds.leaveAllExtendedSessions()
        assertEquals(1, link.count(0x7E0, "1001"), "and only once")
    }

    @Test
    fun aSessionRequestWhoseAnswerWasLostIsStillHandedBack() = runTest {
        // 10 03 reaches the unit, the answer does not reach the phone.
        val link = car().on(0x7E0, "10 03", "")
        val uds = client(link)
        assertFailsWith<NoResponseException> { uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE) }
        uds.leaveAllExtendedSessions()
        assertEquals(1, link.count(0x7E0, "1001"), "the unit may be in the extended session: it gets 10 01")
    }

    @Test
    fun aRefusedSessionIsNotHandedBackAndNotRepeated() = runTest {
        // "Busy, repeat request": a read would be repeated, a session change is not (the gate passes it once).
        val link = car().on(0x7E0, "10 03", "7F 10 21")
        val uds = client(link)
        assertFailsWith<NegativeResponseException> { uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE) }
        assertEquals(1, link.count(0x7E0, "1003"))
        uds.leaveAllExtendedSessions()
        assertEquals(0, link.count(0x7E0, "1001"), "the unit refused: it never left its default session")
    }

    @Test
    fun theShortTimeoutCopySharesTheSessionState() = runTest {
        val link = car()
        val uds = client(link)
        uds.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        val probe = uds.withTimeout(500)
        probe.enterExtendedSession(engine.address, SessionReason.DECLARED_BY_TABLE)
        assertEquals(1, link.count(0x7E0, "1003"))
        probe.leaveExtendedSession(engine.address)
        assertEquals(1, link.count(0x7E0, "1001"))
        uds.leaveAllExtendedSessions()
        assertEquals(1, link.count(0x7E0, "1001"))
    }
}
