package io.carreader.brands.stellantis

import io.carreader.brands.vag.VagBrandModule
import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.Scenarios
import io.carreader.sim.SimAdapterProfile
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import io.carreader.sim.StellantisScenarios
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The whole stack as the app wires it, over simulated Stellantis cars. */
class StellantisSessionTest {
    private fun session(scenario: SimScenario) = sessionOn(SimTransport(scenario))

    private fun sessionOn(transport: SimTransport) = DefaultVehicleSession(
        transport = transport,
        brands = BrandRegistry(listOf(VagBrandModule(), StellantisBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = { },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun peugeot308PsaPlatform() = runTest {
        val scenario = StellantisScenarios.peugeot308()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        val summary = s.identify()
        assertEquals("stellantis", summary.brand?.id)
        assertEquals(false, summary.context.extendedCan)

        val reports = s.scanEcus().toList()
        val present = reports.filter { it.present }.map { it.ecu.code }
        assertEquals(listOf("6A8", "752", "6A9", "6B5"), present)
        assertTrue(reports.none { it.ecu.address.extendedId }, "a PSA car must not be probed on 29-bit ids")
        val engine = reports.first { it.ecu.code == "6A8" }
        assertTrue(engine.dtcs.any { it.code == "P0420" })
        assertTrue(engine.identification.any { it.first == "Part number" && it.second == "9832451780" })
        assertTrue(reports.first { it.ecu.code == "752" }.dtcs.any { it.code == "B1A00" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")

        val items = s.brandDataItems(engine.ecu)
        val mileage = items.first { it.did == 0xD49C }
        val values = s.readBrandData(engine.ecu, listOf(mileage) + items.filter { it.did == 0xD402 || it.did == 0xD415 })
        val km = values.first { it.key == mileage.key }
        assertEquals(scenario.vehicle.odometerKm.toDouble(), km.value)
        assertEquals("km", km.unit)
        assertTrue(values.size >= 3, "decoded: $values")

        val gearbox = reports.first { it.ecu.code == "6A9" }.ecu
        val gearboxOdo = s.brandDataItems(gearbox).first { it.did == 0xD802 }
        assertEquals(scenario.vehicle.odometerKm.toDouble(), s.readBrandData(gearbox, listOf(gearboxOdo)).single().value)
    }

    @Test
    fun lanciaYpsilonOnTheFiat500Platform() = runTest {
        val scenario = StellantisScenarios.lanciaYpsilon()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        val summary = s.identify()
        assertEquals("stellantis", summary.brand?.id)
        assertEquals("Lancia", summary.context.manufacturer?.brand)
        assertTrue(summary.context.extendedCan)

        val reports = s.scanEcus().toList()
        assertEquals(listOf("10", "40"), reports.filter { it.present }.map { it.ecu.code })
        assertTrue(reports.first { it.ecu.code == "40" }.dtcs.any { it.code == "B1A01" })
        assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")

        // Coolant needs the extended session; the Fiat 500 layout decodes it.
        val engine = reports.first { it.ecu.code == "10" }.ecu
        val coolant = s.brandDataItems(engine).filter { it.did == 0x1003 }
        assertTrue(coolant.size > 1, "Fiat tables disagree on DID 1003: ${coolant.map { it.name }}")
        val value = s.readBrandData(engine, coolant.filter { it.name.endsWith("(Fiat 500)") }).singleOrNull()?.value
        assertEquals(assertNotNull(scenario.signals).coolantC, assertNotNull(value), 1.01)

        // The Fiat 500 "up to 2019" battery voltage variant matches the 2015 Ypsilon's body computer.
        val bcm = reports.first { it.ecu.code == "40" }.ecu
        val volts = s.readBrandData(bcm, s.brandDataItems(bcm).filter { it.did == 0x1004 && "up to 2019" in it.name })
        assertEquals(assertNotNull(scenario.signals).moduleVolts, assertNotNull(volts.singleOrNull()?.value), 0.17)
    }

    @Test
    fun fiat500xFcaPlatformOn29Bit() = runTest {
        val scenario = StellantisScenarios.fiat500x()
        val s = session(scenario)
        assertTrue(s.connect() is ConnectionState.Connected)
        val summary = s.identify()
        assertEquals("stellantis", summary.brand?.id)
        assertTrue(summary.context.extendedCan)

        val reports = s.scanEcus().toList()
        assertTrue(reports.all { it.ecu.address.extendedId }, "a 29-bit car is probed on 29-bit ids only")
        val present = reports.filter { it.present }.map { it.ecu.code }
        assertEquals(listOf("10", "18", "40"), present)
        assertTrue(reports.first { it.ecu.code == "10" }.dtcs.any { it.code == "P2002" })
        assertTrue(reports.first { it.ecu.code == "40" }.dtcs.any { it.code == "B1004" })
        assertTrue(s.scanNotes(reports).isEmpty())

        // RPM and battery voltage need the extended session: the base opens it.
        val engine = reports.first { it.ecu.code == "10" }.ecu
        val items = s.brandDataItems(engine).filter { it.did in setOf(0x1000, 0x1003, 0x1955) }
        val values = s.readBrandData(engine, items)
        assertEquals(setOf(0x1000, 0x1003, 0x1955), items.filter { i -> values.any { it.key == i.key } }.map { it.did }.toSet(), "decoded: $values")

        // Tables disagree on how DID 1004 is encoded: every variant is kept and named after its model.
        val bcm = reports.first { it.ecu.code == "40" }.ecu
        val variants = s.brandDataItems(bcm).filter { it.did == 0x1004 }
        assertTrue(variants.size > 1 && variants.all { it.name.endsWith(")") }, "variants: ${variants.map { it.name }}")
        val volts = s.readBrandData(bcm, variants).first { it.name.endsWith("(Fiat 500X)") }
        assertEquals(scenario.signals!!.moduleVolts, assertNotNull(volts.value), 0.051)
    }

    @Test
    fun accessDeniedIsReportedAsSecureGateway() = runTest {
        val s = session(StellantisScenarios.fiat500x(secureGateway = true))
        s.connect(); s.identify()
        val reports = s.scanEcus().toList()
        val refused = reports.filter { it.accessDenied }.map { it.ecu.code }
        assertEquals(listOf("40"), refused)
        val bcmReport = reports.first { it.ecu.code == "40" }
        assertTrue(bcmReport.present && bcmReport.identification.any { it.first == "Part number" }, "values read before the refusal stay")
        assertEquals(listOf(StellantisBrandModule.GATEWAY_DENIED_NOTE), s.scanNotes(reports))
        val bcm = reports.first { it.ecu.code == "40" }.ecu
        assertTrue(s.readBrandData(bcm, s.brandDataItems(bcm).filter { it.did == 0x1004 }).isEmpty())
    }

    @Test
    fun silentBrandUnitsRaiseTheGatewaySuspicion() = runTest {
        val s = session(StellantisScenarios.citroenGatewayBlocked())
        s.connect()
        assertEquals("stellantis", s.identify().brand?.id)
        val reports = s.scanEcus().toList()
        assertTrue(reports.none { it.present })
        assertEquals(listOf(StellantisBrandModule.GATEWAY_SILENT_NOTE), s.scanNotes(reports))
    }

    @Test
    fun europeanFiatBehindAGatewayIsAskedOnBothPlatforms() = runTest {
        // Fiat VIN, 11-bit OBD protocol, no unasked traffic on pins 6/14: the connector is behind a gateway, so the
        // FCA 29-bit units and the PSA units (a PSA-based model) are both asked. Nothing answers in this scenario.
        val transport = SimTransport(Scenarios.genericPetrol())
        val s = sessionOn(transport)
        s.connect()
        val summary = s.identify()
        assertEquals("stellantis", summary.brand?.id)
        assertEquals(true, summary.context.obdBusIsolated)
        val reports = s.scanEcus().toList()
        assertEquals(FcaPlatform.extended.map { it.code } + PsaPlatform.all.map { it.code }, reports.map { it.ecu.code })
        assertEquals(0, transport.idCollisions)
        // An older FCA-platform car: its units are unknown, so the silence is not blamed on a gateway alone.
        assertEquals(listOf(StellantisBrandModule.UNKNOWN_UNITS_NOTE), s.scanNotes(reports))
    }

    @Test
    fun fiatOnAProductionBusGetsNoPsaIdAndItsUnitsAreFoundOn29Bit() = runTest {
        for (adapter in listOf(SimAdapterProfile.SIMULATOR, SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.CLONE_V21, SimAdapterProfile.CLONE_V15)) {
            val transport = SimTransport(StellantisScenarios.fiatPandaOnProductionBus(adapter))
            val s = sessionOn(transport)
            assertTrue(s.connect() is ConnectionState.Connected, adapter.ati)
            val summary = s.identify()
            assertEquals("stellantis", summary.brand?.id)
            assertEquals(false, summary.context.obdBusIsolated, "the car's own traffic was heard (${adapter.ati})")
            val reports = s.scanEcus().toList()
            // The OBD protocol is 11-bit, the body computer is found on its 29-bit id all the same.
            assertEquals(listOf("40"), reports.filter { it.present }.map { it.ecu.code }, adapter.ati)
            assertTrue(reports.first { it.ecu.code == "40" }.dtcs.any { it.code == "B1A01" })
            assertTrue(s.scanNotes(reports).isEmpty(), "notes: ${s.scanNotes(reports)}")
            s.readCounters().toList()
            // No PSA request id, nor any other id the car uses for its own messages, was put on its bus.
            val psa = PsaPlatform.all.map { it.address.requestId }.toSet()
            assertTrue(transport.transmissions.none { it.second in psa }, "PSA ids sent: ${transport.transmissions}")
            assertEquals(0, transport.idCollisions, adapter.ati)
            // Standard OBD-II still works after the 29-bit requests: the adapter is back on the 11-bit preset.
            assertTrue(s.readDtcs(io.carreader.core.obd2.DtcSource.STORED).any { it.code == "P0135" })
            s.disconnect()
            assertEquals(io.carreader.core.link.BusProtocol.CAN_11_500, transport.adapterProtocol, adapter.ati)
        }
    }

    @Test
    fun gmPlatformOpelWithAStellantisEraVinGetsNoBrandId() = runTest {
        val transport = SimTransport(StellantisScenarios.opelAstraKOnProductionBus())
        val s = sessionOn(transport)
        s.connect()
        assertEquals("stellantis", s.identify().brand?.id)
        val reports = s.scanEcus().toList()
        assertTrue(reports.isEmpty(), "probed: ${reports.map { it.ecu.code }}")
        assertEquals(0, transport.idCollisions)
        assertTrue(transport.transmissions.all { it.second in setOf(0x7DF, 0x7E0) }, "sent: ${transport.transmissions}")
        assertEquals(listOf(StellantisBrandModule.PRODUCTION_BUS_NOTE), s.scanNotes(reports))
    }

    @Test
    fun extendedSessionIsOpenedOncePerRefreshAndHandedBack() = runTest {
        val scenario = StellantisScenarios.fiat500x()
        val transport = SimTransport(scenario)
        val s = sessionOn(transport)
        s.connect(); s.identify()
        val reports = s.scanEcus().toList()
        // Units that lack an identification DID answer 0x31: that is not a reason to change their session.
        assertEquals(0, transport.commands.count { it == "1003" }, "a scan opened the extended session")
        assertEquals(0, transport.commands.count { it == "1001" })

        val engine = reports.first { it.ecu.code == "10" }.ecu
        val items = s.brandDataItems(engine).filter { it.did in setOf(0x1000, 0x1003, 0x1955) }
        assertTrue(items.size >= 3)
        repeat(2) { s.readBrandData(engine, items) }
        // Rows that declare the extended session: one 10 03 per refresh for the unit, not one per row, and the
        // unit is handed back in the default session each time.
        assertEquals(2, transport.commands.count { it == "1003" }, "commands: ${transport.commands.takeLast(30)}")
        assertEquals(2, transport.commands.count { it == "1001" })
        assertEquals(0x01, scenario.behavior<io.carreader.sim.UdsEcu>(0x18DA10F1)!!.session)
    }

    @Test
    fun gmEraOpelIsNotClaimed() = runTest {
        val s = session(Scenarios.kLineLegacy())
        s.connect()
        assertEquals(null, s.identify().brand)
    }
}
