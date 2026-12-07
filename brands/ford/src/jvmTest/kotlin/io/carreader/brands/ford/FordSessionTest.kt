package io.carreader.brands.ford

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.MileageAnalyzer
import io.carreader.core.mileage.MileageVerdict
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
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
}
