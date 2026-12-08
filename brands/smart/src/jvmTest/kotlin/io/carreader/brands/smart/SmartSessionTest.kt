package io.carreader.brands.smart

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.FaultMemory
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.guard.GuardDenied
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.ComposedEcu
import io.carreader.sim.MercedesSmartScenarios
import io.carreader.sim.SimUdsDtc
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import io.carreader.sim.UdsEcu
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The whole stack as the app wires it, over a simulated smart fortwo 453. */
class SmartSessionTest {
    private val audit = ArrayList<String>()

    private fun session(scenario: SimScenario, clearing: Boolean = false, transport: SimTransport = SimTransport(scenario)) = DefaultVehicleSession(
        transport = transport,
        brands = BrandRegistry(listOf(SmartBrandModule())),
        policy = ClearOnlyPolicy { clearing },
        confirmation = { _, _ -> clearing },
        audit = { audit += it.outcome },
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

    /** The 453 with a cluster that keeps its fault memory the KWP2000 way: no UDS service 19, service 18 instead. */
    private fun withKwpCluster(statusRequest: Int): SimScenario {
        val base = MercedesSmartScenarios.smartFortwo453().also { it.vehicle.engineRunning = false }
        val cluster = ComposedEcu(
            "Instrument cluster", 0x743, 0x763,
            UdsEcu(dtcs = listOf(SimUdsDtc("U0140", 0x00, 0xE1), SimUdsDtc("B1004", 0x00, 0xA0)), kwpStatusRequest = statusRequest),
        )
        return SimScenario(
            base.name, base.description, base.protocol, base.adapter,
            base.ecus.map { if (it.requestId == 0x743) cluster else it }, base.vehicle, base.canPadding, base.signals,
        )
    }

    @Test
    fun kwpFaultMemoryIsReadWhenTheUnitDoesNotKnowTheUdsService() = runTest {
        for (statusRequest in listOf(0x00, 0x02)) {
            val s = session(withKwpCluster(statusRequest))
            s.connect(); s.identify()
            val cluster = s.scanEcus().toList().first { it.ecu.code == "743" }
            assertTrue(cluster.present && cluster.dtcError == null, "status request $statusRequest: $cluster")
            assertEquals(FaultMemory.KWP2000, cluster.faultMemory)
            assertEquals(listOf("U0140", "B1004"), cluster.dtcs.map { it.code })
            assertTrue(cluster.dtcs.all { it.state == null })
        }
    }

    @Test
    fun kwpFaultMemoryIsNeverCleared() = runTest {
        val scenario = withKwpCluster(0x00)
        val transport = SimTransport(scenario)
        val s = session(scenario, clearing = true, transport = transport)
        s.connect(); s.identify()
        val cluster = s.scanEcus().toList().first { it.ecu.code == "743" }
        val sentBefore = transport.commands.size

        val refusal = assertFailsWith<GuardDenied> { s.clearEcuDtcs(cluster.ecu) }
        assertTrue("KWP2000" in refusal.reasons.single(), refusal.reasons.toString())
        val after = transport.commands.drop(sentBefore).map { it.replace(" ", "") }
        assertTrue(after.none { it.startsWith("14") }, "a clear was sent: $after")
        assertTrue("executed" !in audit && "saved before clearing" !in audit, "audit: $audit")
    }
}
