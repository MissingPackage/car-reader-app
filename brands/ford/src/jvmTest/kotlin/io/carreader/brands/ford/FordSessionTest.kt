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
        assertEquals("ford.720.404C", check.reference?.source?.id)
        // Four DD01 values agree with the cluster, but they are one network value, not four witnesses: the only
        // unit with a count of its own is the PCM (F4A6, also behind OBD-II PID A6). Too little for a verdict.
        assertEquals(listOf("ford.726.DD01", "ford.7E0.DD01", "ford.7E1.DD01", "ford.760.DD01"), check.copies.map { it.source.id })
        // The Ford rows are verified for some model years only, and a European Ford VIN does not carry the model
        // year. The cluster's 404C (0.1 km steps), the DD01 values (whole km) and the PCM's F4A6 are decoded in
        // different ways and give one value, so the car bears them out and the PCM counts as the one witness.
        assertEquals(io.carreader.core.brand.DataFit.YEAR_UNKNOWN, readings.first { it.source.id == "ford.7E0.F4A6" }.source.fit)
        assertTrue(check.unconfirmed.isEmpty(), "unconfirmed: ${check.unconfirmed.map { it.source.id }}")
        assertEquals(1, check.independentUnits)
        assertTrue(check.findings.isEmpty())
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
    }

    @Test
    fun rolledBackClusterShowsOnlyWhereAUnitKeepsItsOwnCount() = runTest {
        // The copies follow the rolled-back cluster, as network values do. Before, the scenario made them keep the
        // true value, and the check passed because the scenario shared the code's assumption.
        val s = session(ToyotaFordScenarios.fordFocus(clusterRollbackKm = 40_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val check = MileageAnalyzer().analyze(s.readCounters().toList())
        assertEquals(57_640.0, check.dashboardKm)
        assertEquals(4, check.copies.size, "the DD01 copies agree with the rolled-back cluster")
        val above = check.findings.filterIsInstance<io.carreader.core.mileage.MileageFinding.TotalAboveDashboard>()
        assertEquals(setOf("ford.7E0.F4A6"), above.map { it.reading.source.id }.toSet() - "obd.A6", "findings: ${check.findings}")
        assertTrue(above.all { it.deltaKm == 40_000.0 })
        // One unit above the dashboard: a difference to look into, not the two-unit pattern of a rollback.
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertTrue(check.suspiciousUnits <= 1)
        assertTrue(check.reference in MileageAnalyzer().confirmed(check.readings), "the cluster value is one the check can rely on")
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
        assertEquals(listOf("7E0", "7E1", "720-B2", "726-B2"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "726-B2" }.dtcs.any { it.code == "B1318" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")
        assertTrue("STP53" in transport.commands, "commands: ${transport.commands}")

        val readings = s.readCounters().toList()
        val ok = readings.filter { it.status == ReadingStatus.OK }.associate { it.source.id to it.value }
        val km = scenario.vehicle.odometerKm.toDouble()
        for (id in listOf("ford.720-B2.404C", "ford.726-B2.DD01", "ford.7E0.DD01", "ford.7E1.DD01")) assertEquals(km, ok[id], "$id in $ok")
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertEquals(km, check.dashboardKm)
        assertTrue(check.findings.isEmpty(), "findings: ${check.findings}")
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict, "copies of the cluster value are not witnesses")
        assertEquals(listOf(FordBrandModule.MS_CAN_COUNTER_READ_NOTE), s.counterNotes())
        // The counters on the high-speed bus were read after the MS-CAN scan: the adapter switched back.
        assertTrue("STP33" in transport.commands, "commands: ${transport.commands}")
    }

    @Test
    fun rolledBackMsCanClusterDiffersFromThePcmCount() = runTest {
        val s = session(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX, clusterRollbackKm = 50_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val readings = s.readCounters().toList()
        val check = MileageAnalyzer().analyze(readings)
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict, "findings: ${check.findings}; readings: ${readings.map { "${it.source.id}=${it.status}/${it.value}" }}")
        assertTrue(check.findings.all { it.reading.source.id in setOf("ford.7E0.F4A6", "obd.A6") }, "findings: ${check.findings}")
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
        assertTrue(reports.first { it.ecu.code == "720-B2" }.error?.contains("STP 53") == true, "error: ${reports.first { it.ecu.code == "720-B2" }.error}")
        val readings = s.readCounters().toList().filter { it.status == ReadingStatus.OK }.map { it.source.id }
        assertEquals(listOf("ford.7E0.DD01", "ford.7E0.F4A6", "ford.7E1.DD01"), readings)
    }

    private fun sessionOn(transport: SimTransport) = DefaultVehicleSession(
        transport = transport,
        brands = BrandRegistry(listOf(FordBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun secondHighSpeedBusIsMeasuredNotAssumed() = runTest {
        // Pins 3/11 at 500 kbit/s: a frame at the MS-CAN rate would be a bus error for every unit there.
        val transport = SimTransport(ToyotaFordScenarios.fordSecondHighSpeedBus())
        val s = sessionOn(transport)
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(0, transport.wrongRateTransmissions, "frames sent at a bit rate the bus does not run at")
        assertEquals(0, transport.wrongRateAcknowledges)
        assertEquals(listOf("7E0", "7E1", "720-B2", "726-B2"), reports.filter { it.present }.map { it.ecu.code })
        assertEquals(listOf(FordBrandModule.secondHighSpeedNote(500_000, answered = true)), s.scanNotes(reports))
        s.readCounters().toList()
        assertEquals(0, transport.wrongRateTransmissions)
        s.disconnect()
        assertEquals(io.carreader.sim.SimBus.HS_CAN, transport.adapterBus, "left on the diagnostic bus")
    }

    @Test
    fun carWithoutASecondBusGetsNoFrameOnPins3And11() = runTest {
        // A Focus keeps everything on pins 6/14; the OBDLink could switch to pins 3/11, where nothing is connected.
        val transport = SimTransport(ToyotaFordScenarios.fordFocus(SimAdapterProfile.OBDLINK_MX))
        val s = sessionOn(transport)
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertTrue(transport.transmissions.none { it.first == io.carreader.sim.SimBus.SECOND_CAN }, "sent on pins 3/11: ${transport.transmissions}")
        assertEquals(0, transport.wrongRateTransmissions)
        assertEquals(listOf("7E0", "7E1", "720", "726", "760"), reports.filter { it.present }.map { it.ecu.code })
        val second = reports.first { it.ecu.code == "720-B2" }
        assertEquals(false, second.present)
        assertTrue(second.error!!.contains("nothing was transmitted"), second.error)
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")
        val readings = s.readCounters().toList()
        assertTrue(transport.transmissions.none { it.first == io.carreader.sim.SimBus.SECOND_CAN })
        assertEquals(ReadingStatus.MODULE_ABSENT, readings.first { it.source.id == "ford.720-B2.404C" }.status)
        assertEquals(listOf(FordBrandModule.SECOND_BUS_QUIET_COUNTER_NOTE), s.counterNotes())
    }

    @Test
    fun sleepingSecondBusIsExplained() = runTest {
        val scenario = ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX)
        val transport = SimTransport(scenario)
        val s = sessionOn(transport)
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        // The body bus is asleep (no broadcast traffic) while the powertrain answers: modelled by a car without it.
        val quiet = SimTransport(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX).let {
            SimScenario(it.name, it.description, it.protocol, it.adapter, it.ecus.filter { e -> e.bus == io.carreader.sim.SimBus.HS_CAN }, it.vehicle, signals = it.signals)
        })
        val q = sessionOn(quiet)
        assertTrue(q.connect() is ConnectionState.Connected)
        q.identify()
        val reports = q.scanEcus().toList()
        assertEquals(listOf("7E0", "7E1"), reports.filter { it.present }.map { it.ecu.code })
        assertEquals(listOf(FordBrandModule.SECOND_BUS_QUIET_NOTE), q.scanNotes(reports))
        assertTrue(quiet.transmissions.none { it.first == io.carreader.sim.SimBus.SECOND_CAN })
    }
}
