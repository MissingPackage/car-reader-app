package io.carreader.brands.smart

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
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

/** The whole stack as the app wires it, over a simulated smart fortwo 453. */
class SmartSessionTest {
    private fun session(scenario: SimScenario) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(SmartBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun fortwo453ScanReadsIdentificationAndDtcs() = runTest {
        val s = session(MercedesSmartScenarios.smartFortwo453())
        assertTrue(s.connect() is ConnectionState.Connected)
        assertEquals("smart", s.identify().brand?.id)
        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "743", "745"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "743" }.dtcs.any { it.code == "U0140" })
        assertTrue(reports.first { it.ecu.code == "745" }.identification.any { it.first == "Part number" && it.second == "A4539001804" })
        assertEquals(listOf(SmartBrandModule.NO_LIVE_DATA_NOTE), s.scanNotes(reports))
        assertTrue(s.readCounters().toList().none { it.status == ReadingStatus.OK && it.source.id.startsWith("smart.") })
    }
}
