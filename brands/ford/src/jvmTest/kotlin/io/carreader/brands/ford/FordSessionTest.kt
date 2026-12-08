package io.carreader.brands.ford

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.MileageAnalyzer
import io.carreader.core.mileage.MileageVerdict
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.SimAdapterProfile
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import io.carreader.sim.ToyotaFordScenarios
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The whole stack as the app wires it, over simulated Ford cars. */
class FordSessionTest {
    private fun session(scenario: SimScenario) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(FordBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun focusScanAndConsistentMileage() = runTest {
        val scenario = ToyotaFordScenarios.fordFocus()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        assertEquals("ford", s.identify().brand?.id)

        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1", "720", "726", "760"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "7E0" }.dtcs.any { it.code == "P0299" })
        assertTrue(reports.first { it.ecu.code == "726" }.dtcs.any { it.code == "B1352" })
        assertTrue(reports.first { it.ecu.code == "720" }.identification.any { it.first == "Part number" && it.second == "JX7T-10849-AFL" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")

        val readings = s.readCounters().toList()
        val ok = readings.filter { it.status == ReadingStatus.OK }.associate { it.source.id to it.value }
        val km = scenario.vehicle.odometerKm.toDouble()
        for (id in listOf("ford.720.404C", "ford.726.DD01", "ford.7E0.DD01", "ford.7E0.F4A6", "ford.7E1.DD01", "ford.760.DD01")) {
            assertEquals(km, ok[id], "$id in $ok")
        }
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertEquals(km, check.dashboardKm)
        assertEquals(MileageVerdict.CONSISTENT, check.verdict, "findings: ${check.findings}")
    }

    @Test
    fun rolledBackClusterIsSuspicious() = runTest {
        val s = session(ToyotaFordScenarios.fordFocus(clusterRollbackKm = 40_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val check = MileageAnalyzer().analyze(s.readCounters().toList())
        assertEquals(MileageVerdict.SUSPICIOUS, check.verdict, "findings: ${check.findings}")
    }

    @Test
    fun olderFiestaExplainsMsCan() = runTest {
        val s = session(ToyotaFordScenarios.fordFiestaMsCan())
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1"), reports.filter { it.present }.map { it.ecu.code })
        assertEquals(listOf(FordBrandModule.MS_CAN_NOTE), s.scanNotes(reports))
    }

    @Test
    fun obdLinkReachesTheMsCanClusterAndComesBack() = runTest {
        val scenario = ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX)
        val transport = SimTransport(scenario)
        val s = DefaultVehicleSession(
            transport = transport,
            brands = BrandRegistry(listOf(FordBrandModule())),
            policy = ClearOnlyPolicy { false },
            confirmation = { _, _ -> false },
            audit = { },
            traffic = RingTrafficLog(clock = { 0L }),
            clock = { 0L },
        )
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1", "720-MS", "726-MS"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "726-MS" }.dtcs.any { it.code == "B1318" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")
        assertTrue("STP53" in transport.commands, "commands: ${transport.commands}")

        val readings = s.readCounters().toList()
        val ok = readings.filter { it.status == ReadingStatus.OK }.associate { it.source.id to it.value }
        val km = scenario.vehicle.odometerKm.toDouble()
        for (id in listOf("ford.720-MS.404C", "ford.726-MS.DD01", "ford.7E0.DD01", "ford.7E1.DD01")) assertEquals(km, ok[id], "$id in $ok")
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertEquals(km, check.dashboardKm)
        assertEquals(MileageVerdict.CONSISTENT, check.verdict, "findings: ${check.findings}")
        assertEquals(listOf(FordBrandModule.MS_CAN_COUNTER_READ_NOTE), s.counterNotes())
        // The counters on the high-speed bus were read after the MS-CAN scan: the adapter switched back.
        assertTrue("STP33" in transport.commands, "commands: ${transport.commands}")
    }

    @Test
    fun rolledBackMsCanClusterIsSuspicious() = runTest {
        val s = session(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX, clusterRollbackKm = 50_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val readings = s.readCounters().toList()
        val check = MileageAnalyzer().analyze(readings)
        assertEquals(MileageVerdict.SUSPICIOUS, check.verdict, "findings: ${check.findings}; readings: ${readings.map { "${it.source.id}=${it.status}/${it.value}" }}")
    }

    @Test
    fun stnWithoutMsCanIsNotAskedToSwitch() = runTest {
        val lx = SimAdapterProfile.OBDLINK_MX.copy(at1 = "OBDLink LX", stdi = "OBDLink LX BT r1.1", msCan = false)
        val scenario = ToyotaFordScenarios.fordFiestaMsCan(lx)
        val transport = SimTransport(scenario)
        val s = DefaultVehicleSession(
            transport = transport,
            brands = BrandRegistry(listOf(FordBrandModule())),
            policy = ClearOnlyPolicy { false },
            confirmation = { _, _ -> false },
            audit = { },
            traffic = RingTrafficLog(clock = { 0L }),
            clock = { 0L },
        )
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(listOf(FordBrandModule.MS_CAN_NOTE), s.scanNotes(reports))
        assertTrue(transport.commands.none { it.startsWith("STP") }, "commands: ${transport.commands}")
    }

    @Test
    fun adapterRejectingTheMsCanPresetKeepsTheHighSpeedScan() = runTest {
        val claimsMx = SimAdapterProfile.OBDLINK_MX.copy(msCan = false)
        val s = session(ToyotaFordScenarios.fordFiestaMsCan(claimsMx))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "720-MS" }.error?.contains("STP 53") == true, "error: ${reports.first { it.ecu.code == "720-MS" }.error}")
        val readings = s.readCounters().toList().filter { it.status == ReadingStatus.OK }.map { it.source.id }
        assertEquals(listOf("ford.7E0.DD01", "ford.7E1.DD01"), readings)
    }
}
