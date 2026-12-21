package io.carreader.brands.stellantis

import io.carreader.brands.vag.VagBrandModule
import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.LinkException
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.session.BrandChoice
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.core.text.CoreMessages
import io.carreader.sim.SimAdapterProfile
import io.carreader.sim.SimTransport
import io.carreader.sim.StellantisScenarios
import io.carreader.sim.StellantisScenarios.VinOnUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The 2008 Fiat 500 1.4 of the field log of 2026-12-21 (app 0.1.5, an ELM327 v1.5 clone and a Carista EVO): one
 * responder on CAN 29-bit, no VIN in service 09, and with the clone a connection made before the ignition was on,
 * after which every OBD-II request ran its own 5-second protocol search.
 */
class Fiat500FieldTest {
    private class Rig(val transport: SimTransport, val session: DefaultVehicleSession)

    private fun TestScope.rig(
        adapter: SimAdapterProfile = SimAdapterProfile.CLONE_V15_FIELD,
        vinOnUnit: VinOnUnit = VinOnUnit.KWP,
        ignitionOn: Boolean = true,
        clearsEnabled: Boolean = false,
    ): Rig {
        val transport = SimTransport(StellantisScenarios.fiat500of2008(adapter, vinOnUnit, ignitionOn))
        val session = DefaultVehicleSession(
            transport = transport,
            brands = BrandRegistry(listOf(VagBrandModule(), StellantisBrandModule())),
            policy = ClearOnlyPolicy { clearsEnabled },
            confirmation = { _, _ -> true },
            audit = { },
            traffic = RingTrafficLog(clock = { testScheduler.currentTime }),
            clock = { testScheduler.currentTime },
        )
        return Rig(transport, session)
    }

    @Test
    fun ignitionOffCostsOneSearchAndNoIdentificationRequests() = runTest {
        val r = rig(ignitionOn = false)
        val connected = r.session.connect() as ConnectionState.Connected
        assertNull(connected.protocol)
        val sentBefore = r.transport.commands.size
        val started = testScheduler.currentTime
        val summary = r.session.identify()
        val took = testScheduler.currentTime - started
        assertFalse(summary.busFound)
        assertEquals(2, r.transport.failedSearches, "the search at connection and one more, not one per request")
        val sent = r.transport.commands.drop(sentBefore)
        assertTrue(sent.none { it.startsWith("09") }, "no service 09 request without a bus: $sent")
        assertTrue(took < 7_000, "identify took $took ms (0.2.1: about 27 s)")
        assertTrue(summary.batteryVoltage != null)
    }

    @Test
    fun ignitionTurnedOnLaterIsFoundByTheNextIdentify() = runTest {
        val r = rig(ignitionOn = false)
        r.session.connect()
        assertFalse(r.session.identify().busFound)
        r.transport.scenario.vehicle.ignitionOn = true
        val summary = r.session.identify()
        assertTrue(summary.busFound)
        val state = r.session.state.value as ConnectionState.Connected
        assertEquals(BusProtocol.CAN_29_500, state.protocol, "the vehicle screen shows the protocol found later")
        assertTrue(ElmLink.NO_BUS_NOTE !in state.adapter.notes, "the no-bus note of the connection is gone")
        assertEquals("ZFA31200000123456", summary.identification.vin)
        assertEquals("stellantis", summary.brand?.id)
    }

    @Test
    fun vinReadFromTheEngineWithKwp() = runTest {
        val r = rig(vinOnUnit = VinOnUnit.KWP)
        r.session.connect()
        val summary = r.session.identify()
        assertEquals("ZFA31200000123456", summary.identification.vin)
        assertEquals("1A 90", summary.identification.vinSource?.request)
        assertEquals(0x18DAF110, summary.identification.vinSource?.responseId)
        assertEquals(listOf(0x18DAF110), summary.identification.responders)
        assertEquals("stellantis", summary.brand?.id)
        assertEquals(BrandChoice.BY_VIN, summary.brandChoice)
        assertEquals("Fiat", summary.context.manufacturer?.brand)
    }

    @Test
    fun vinReadFromTheEngineWithUds() = runTest {
        val r = rig(vinOnUnit = VinOnUnit.UDS)
        r.session.connect()
        val summary = r.session.identify()
        assertEquals("ZFA31200000123456", summary.identification.vin)
        assertEquals("22 F190", summary.identification.vinSource?.request)
        assertEquals(BrandChoice.BY_VIN, summary.brandChoice)
    }

    @Test
    fun noVinAnywhereAssumesFcaReadsOnlyAndSaysSo() = runTest {
        val r = rig(vinOnUnit = VinOnUnit.NONE, clearsEnabled = true)
        r.session.connect()
        val summary = r.session.identify()
        assertNull(summary.identification.vin)
        assertEquals("stellantis", summary.brand?.id)
        assertEquals(BrandChoice.ASSUMED, summary.brandChoice)

        val reports = r.session.scanEcus().toList()
        assertTrue(reports.any { it.present && it.ecu.code == "10" }, "the engine is found: $reports")
        assertTrue(reports.all { it.ecu.address.extendedId }, "only FCA 29-bit ids, reserved for diagnostics")
        val notes = r.session.scanNotes(reports)
        assertEquals(listOf(StellantisBrandModule.NO_VIN_FCA_NOTE, StellantisBrandModule.OLD_FCA_NOTE), notes)

        // An assumed brand gets reads only.
        val error = assertFailsWith<LinkException> { r.session.clearEcuDtcs(FcaPlatform.ENGINE_29) }
        assertEquals(CoreMessages.BRAND_NOT_CONFIRMED.text(), error.message)
        assertTrue(r.transport.commands.none { it.startsWith("14") }, "nothing cleared")
    }

    @Test
    fun theUserCanChooseAnotherBrandOrNone() = runTest {
        val r = rig(vinOnUnit = VinOnUnit.NONE)
        r.session.connect()
        r.session.identify()
        assertEquals(listOf("vag", "stellantis"), r.session.availableBrands.map { it.id })
        val none = r.session.chooseBrand(null)
        assertNull(none.brand)
        assertEquals(BrandChoice.NONE, none.brandChoice)
        assertTrue(r.session.scanEcus().toList().isEmpty())
        val vag = r.session.chooseBrand("vag")
        assertEquals("vag", vag.brand?.id)
        assertEquals(BrandChoice.BY_USER, vag.brandChoice)
        assertFalse(r.session.codingSupported(io.carreader.brands.vag.VagEcus.ENGINE), "no coding on a brand the VIN did not confirm")
    }

    @Test
    fun caristaFindsTheBusAtOnce() = runTest {
        val r = rig(adapter = SimAdapterProfile.CARISTA_EVO)
        val connected = r.session.connect() as ConnectionState.Connected
        assertEquals(BusProtocol.CAN_29_500, connected.protocol)
        val summary = r.session.identify()
        assertEquals("ZFA31200000123456", summary.identification.vin)
        assertEquals(0, r.transport.failedSearches)
    }
}
