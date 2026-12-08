package io.carreader.brands.toyota

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.DataServices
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The whole stack as the app wires it, over simulated Toyota cars. */
class ToyotaSessionTest {
    private fun session(scenario: SimScenario) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(ToyotaBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun yarisHybridReadsLocalIdentifiers() = runTest {
        val scenario = ToyotaFordScenarios.toyotaYarisHybrid()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        assertEquals("toyota", s.identify().brand?.id)

        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E2", "7B0", "7C0", "750/2A"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "7E0" }.dtcs.any { it.code == "P0171" })
        assertTrue(reports.first { it.ecu.code == "7C0" }.dtcs.any { it.code == "B1499" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")

        val engine = ToyotaBrandModule.ENGINE
        val odo = s.brandDataItems(engine).first { it.service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER && it.did == 0x28 }
        assertEquals(scenario.vehicle.odometerKm.toDouble(), s.readBrandData(engine, listOf(odo)).single().value)

        // Block 01 is read once and decoded with each model's layout; the 2017-2021 coolant matches the car.
        val coolant = s.brandDataItems(engine).filter { it.did == 0x01 && it.name.startsWith("Coolant temperature") }
        assertTrue(coolant.size > 1, "variants: ${coolant.map { it.name }}")
        val values = s.readBrandData(engine, coolant)
        val signals = assertNotNull(scenario.signals)
        assertTrue(values.any { v -> v.value?.let { kotlin.math.abs(it - signals.coolantC) < 1.01 } == true }, "values: $values")

        val wheels = s.readBrandData(ToyotaBrandModule.ABS, s.brandDataItems(ToyotaBrandModule.ABS).filter { it.did == 0x03 && it.service == 0x21 })
        assertTrue(wheels.size >= 4, "wheels: $wheels")

        val readings = s.readCounters().toList()
        val engineCopy = readings.first { it.source.id == "toyota.7E0.28" }
        assertEquals(ReadingStatus.OK, engineCopy.status)
        assertEquals(scenario.vehicle.odometerKm.toDouble(), engineCopy.value)
    }

    @Test
    fun corollaMilesAreConvertedAndCompared() = runTest {
        val scenario = ToyotaFordScenarios.toyotaCorollaUk()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val readings = s.readCounters().toList()
        val copies = readings.filter { it.source.id.endsWith(".0103") && it.status == ReadingStatus.OK }
        assertEquals(setOf("toyota.700.0103", "toyota.7D2.0103", "toyota.747.0103"), copies.map { it.source.id }.toSet())
        copies.forEach { assertEquals(scenario.vehicle.odometerKm.toDouble(), assertNotNull(it.value), 1.0) }
        val hours = readings.first { it.source.id == "toyota.700.15E8" }
        assertEquals(1312.0, hours.value)
        // DID 0103 is the cluster's total as each unit receives it: three units returning it are one value read
        // three times, and this car gives nothing else to compare it with. No finding, and no "all clear" either.
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertTrue(check.findings.isEmpty(), "findings: ${check.findings}")
        assertEquals(2, check.copies.size)
        assertEquals(0, check.independentUnits)
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
        // Engine and transmission on the 2019+ ids are the units that answer OBD-II on 7E8 and 7E9.
        val analyzer = MileageAnalyzer()
        assertEquals("7E8", analyzer.unitKey(copies.first { it.source.id == "toyota.700.0103" }))
    }

    @Test
    fun corollaOneUnitBehindIsADifference() = runTest {
        val s = session(ToyotaFordScenarios.toyotaCorollaUk(odometerOffsetMiles = -6_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val check = MileageAnalyzer().analyze(s.readCounters().toList())
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
    }

    /** LID 30 of the tire pressure monitor behind 750/2A: five pressures, a multi-frame answer under extended addressing. */
    private suspend fun readTirePressures(s: DefaultVehicleSession): Map<String, Double?> {
        val tpms = ToyotaBrandModule.TIRE_PRESSURE
        val wanted = listOf("YARIS_TP_FL", "YARIS_TP_FR", "YARIS_TP_RL", "YARIS_TP_RR")
        val items = s.brandDataItems(tpms).filter { it.key in wanted }
        assertEquals(wanted.size, items.size, "pressure items: ${s.brandDataItems(tpms).map { it.key }}")
        return s.readBrandData(tpms, items).associate { it.key to it.value }
    }

    @Test
    fun tirePressuresThroughExtendedAddressingOnEveryAdapterKind() = runTest {
        for (adapter in listOf(SimAdapterProfile.SIMULATOR, SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.CLONE_V21)) {
            val s = session(ToyotaFordScenarios.toyotaYarisHybrid(adapter))
            assertTrue(s.connect() is ConnectionState.Connected)
            s.identify()
            val values = readTirePressures(s)
            assertEquals(2.3, values["YARIS_TP_FL"]!!, 0.02, "${adapter.ati}: $values")
            assertEquals(1.6, values["YARIS_TP_RR"]!!, 0.02, "${adapter.ati}: $values")
            // The sub-unit 0x40 on the same CAN ids answers 0x11 bytes: its frames must not be taken.
            assertFalse(values.values.any { it != null && it > 3.0 }, "${adapter.ati}: $values")

            // Back to normal addressing: the engine still answers.
            val odo = s.brandDataItems(ToyotaBrandModule.ENGINE).first { it.service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER && it.did == 0x28 }
            assertNotNull(s.readBrandData(ToyotaBrandModule.ENGINE, listOf(odo)).single().value, adapter.ati)
        }
    }

    @Test
    fun adapterWithoutExtendedAddressingSkipsOnlyTheTirePressureMonitor() = runTest {
        val noCea = SimAdapterProfile.CLONE_V21.copy(unsupported = setOf("ATCEA", "ATCER"))
        val s = session(ToyotaFordScenarios.toyotaYarisHybrid(noCea))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val reports = s.scanEcus().toList()
        assertEquals(listOf("7E0", "7E2", "7B0", "7C0"), reports.filter { it.present }.map { it.ecu.code })
        val tpms = reports.first { it.ecu.code == "750/2A" }
        assertTrue(tpms.error?.contains("extended addressing") == true, "error: ${tpms.error}")
    }
}
