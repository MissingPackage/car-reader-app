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
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import io.carreader.sim.ToyotaFordScenarios
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
        assertEquals(listOf("7E0", "7E2", "7B0", "7C0"), reports.filter { it.present }.map { it.ecu.code })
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
        val check = MileageAnalyzer().analyze(readings, s.counterNotes())
        assertEquals(MileageVerdict.CONSISTENT, check.verdict, "findings: ${check.findings}")
    }

    @Test
    fun corollaOneUnitBehindIsADifference() = runTest {
        val s = session(ToyotaFordScenarios.toyotaCorollaUk(odometerOffsetMiles = -6_000))
        assertTrue(s.connect() is ConnectionState.Connected)
        s.identify()
        val check = MileageAnalyzer().analyze(s.readCounters().toList())
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
    }
}
