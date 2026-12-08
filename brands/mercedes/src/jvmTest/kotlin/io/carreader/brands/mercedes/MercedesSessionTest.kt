package io.carreader.brands.mercedes

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.MileageAnalyzer
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.MercedesSmartScenarios
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The whole stack as the app wires it, over a simulated Mercedes-Benz C-Class. */
class MercedesSessionTest {
    private fun session(scenario: SimScenario) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(MercedesBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun cClassScanReadsAndMileage() = runTest {
        val scenario = MercedesSmartScenarios.mercedesCClass()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        assertEquals("mercedes", s.identify().brand?.id)

        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1", "7E2", "60A"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "7E0" }.dtcs.any { it.code == "P2459" })
        val cluster = reports.first { it.ecu.code == "60A" }
        assertTrue(cluster.dtcs.any { it.code == "B1476" })
        assertTrue(cluster.identification.any { it.first == "Part number" && it.second == "A2059006105" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")

        val readings = s.readCounters().toList()
        val ok = readings.filter { it.status == ReadingStatus.OK }.associate { it.source.id to it.value }
        assertEquals(scenario.vehicle.odometerKm.toDouble(), ok["mercedes.60A.0001"], ok.toString())
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertEquals(scenario.vehicle.odometerKm.toDouble(), check.dashboardKm)
        assertTrue(MercedesBrandModule.COUNTER_NOTE in check.notes, check.notes.toString())
    }
}
