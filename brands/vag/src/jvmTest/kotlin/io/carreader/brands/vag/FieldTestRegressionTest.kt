package io.carreader.brands.vag

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.link.LinkException
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.Scenarios
import io.carreader.sim.SimTransport
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What the first field test (an Audi Q5 2020 and a Skoda Enyaq 2026 behind a Carista EVO, logs of 2026-12-20) went
 * wrong on, replayed on the simulator: units declared absent because the reply came after the driver stopped
 * waiting, the 11-bit units of a car whose OBD-II is on 29-bit never asked, the MEB units on VW's 29-bit ids not
 * known, and an engine that refuses to clear its fault memory.
 */
class FieldTestRegressionTest {
    private fun session(transport: SimTransport, enabled: Boolean = false) = DefaultVehicleSession(
        transport = transport,
        brands = BrandRegistry(listOf(VagBrandModule())),
        policy = ClearOnlyPolicy { enabled },
        confirmation = { _, _ -> true },
        audit = {},
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun q5ScanFindsTheListedUnitsAndTheUnlistedOnes() = runTest {
        val s = session(SimTransport(Scenarios.audiQ5Field()))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val present = s.scanEcus().toList().filter { it.present }.map { it.ecu.code }
        // The twelve units of the car, although the adapter holds every reply for its whole ATST time.
        for (code in listOf("01", "02", "03", "08", "09", "13", "15", "17", "19", "44", "5F", "76")) {
            assertTrue(code in present, "$code missing: $present")
        }
        assertTrue("#711" in present && "#75D" in present, "the address search finds the unlisted units: $present")
    }

    @Test
    fun q5MileageReadsTheDashboard() = runTest {
        val s = session(SimTransport(Scenarios.audiQ5Field()))
        s.connect()
        s.identify()
        val readings = s.readCounters().toList()
        val dash = readings.first { it.source.id == "vag.Q5_ODO_MILEAGE_HR" }
        assertEquals(ReadingStatus.OK, dash.status)
        assertTrue(readings.none { it.status == ReadingStatus.MODULE_ABSENT && it.module.startsWith("17") })
    }

    @Test
    fun q5EngineClearRefusedInBothSessionsIsReportedAndHandedBack() = runTest {
        val scenario = Scenarios.audiQ5Field().also { it.vehicle.engineRunning = false }
        val transport = SimTransport(scenario)
        val s = session(transport, enabled = true)
        s.connect()
        s.identify()
        val engine = VagEcus.ENGINE
        val error = assertFailsWith<LinkException> { s.clearEcuDtcs(engine) }
        assertTrue("extended session too" in error.message!!, error.message)
        assertTrue("Clear fault codes" in error.message!!, "an emission unit names the OBD-II clear: ${error.message}")
        val sent = transport.commands
        val firstClear = sent.indexOf("14FFFFFF")
        val secondClear = sent.lastIndexOf("14FFFFFF")
        assertTrue(firstClear in 0 until secondClear, "asked twice: $sent")
        assertTrue("1003" in sent.subList(firstClear, secondClear), "the second time in the extended session")
        assertTrue("1001" in sent.subList(secondClear, sent.size), "handed back in the default session")
    }

    @Test
    fun enyaqReachesElevenBitAndMebUnitsAndReadsTheDriveOdometer() = runTest {
        val transport = SimTransport(Scenarios.skodaEnyaq())
        val s = session(transport)
        assertTrue(s.connect() is ConnectionState.Connected)
        val summary = s.identify()
        assertEquals("vag", summary.brand?.id)
        val present = s.scanEcus().toList().filter { it.present }.map { it.ecu.code }
        for (code in listOf("19", "08", "17", "?0076", "?007B", "?00B9")) {
            assertTrue(code in present, "$code missing: $present")
        }
        val readings = s.readCounters().toList()
        assertEquals(12_480.0, readings.first { it.source.id == "vag.ENYAQ_ENG_ODO" }.value)
        // The MEB units answer on 17FE00xx: flow control has to go to their request id, set in full.
        assertTrue("ATFCSH17FC0076" in transport.commands, "explicit flow control for 17FC0076")
    }
}
