package io.carreader.brands.vag

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.guard.GuardDenied
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.obd2.DtcSource
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.Scenarios
import io.carreader.sim.SimEcu
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The whole stack as the app wires it: session → gate → ELM driver → simulated adapter and car. */
class SessionEndToEndTest {
    private val audit = mutableListOf<String>()
    private val saved = mutableListOf<String>()

    private fun session(scenario: SimScenario, enabled: Boolean = false, confirm: Boolean = true) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(VagBrandModule())),
        policy = ClearOnlyPolicy { enabled },
        confirmation = { _, _ -> confirm },
        audit = { audit += it.outcome; if (it.outcome == "saved before clearing") saved += it.details.orEmpty() },
        traffic = RingTrafficLog(clock = { 0L }),
        clock = { 0L },
    )

    @Test
    fun passatPhaseOneAndTwo() = runTest {
        val s = session(Scenarios.passatB8())
        assertTrue(s.connect() is ConnectionState.Connected)
        val summary = s.identify()
        assertEquals("WVWZZZ3CZGE512345", summary.identification.vin)
        assertEquals("vag", summary.brand?.id)
        assertTrue(s.readAllEmissionDtcs().any { it.code == "P0401" })
        val pids = s.supportedPids()
        assertTrue(pids.any { it.pid == 0x0C })
        assertTrue(s.liveData(pids.take(3), 100).first().isNotEmpty())
        assertTrue(s.readiness() != null)

        val reports = s.scanEcus().toList()
        val present = reports.filter { it.present }.map { it.ecu.code }
        assertTrue("01" in present && "19" in present && "15" in present, "present: $present")
        assertTrue(reports.first { it.ecu.code == "19" }.dtcs.any { it.code == "U0121" })
        assertTrue(reports.first { it.ecu.code == "15" }.dtcs.any { it.code == "B1001" })
        assertTrue(reports.first { it.ecu.code == "01" }.identification.isNotEmpty())
        assertTrue(s.scanNotes(reports).none { "TP2.0" in it }, "MQB car must not get the TP2.0 note")

        val engine = reports.first { it.ecu.code == "01" }.ecu
        val items = s.brandDataItems(engine)
        assertTrue(items.isNotEmpty())
        val values = s.readBrandData(engine, items.take(40))
        assertTrue(values.isNotEmpty(), "no VAG engine value decoded from the simulator")
    }

    @Test
    fun clearsBlockedByDefaultAndWorkWhenEnabled() = runTest {
        val off = session(Scenarios.passatB8())
        off.connect(); off.identify()
        assertFailsWith<GuardDenied> { off.clearEmissionDtcs() }
        assertTrue(off.readDtcs(DtcSource.STORED).isNotEmpty())

        val running = session(Scenarios.passatB8(), enabled = true)
        running.connect(); running.identify()
        val denied = assertFailsWith<GuardDenied> { running.clearEmissionDtcs() }
        assertTrue(denied.reasons.any { "Engine running" in it })

        val car = Scenarios.passatB8().also { it.vehicle.engineRunning = false }
        val on = session(car, enabled = true)
        on.connect(); on.identify()
        assertTrue(on.clearEmissionDtcs())
        assertTrue(on.readDtcs(DtcSource.STORED).isEmpty())
        val gateway = on.scanEcus().toList().first { it.ecu.code == "19" }.ecu
        on.clearEcuDtcs(gateway)
        assertTrue(on.scanEcus().toList().first { it.ecu.code == "19" }.dtcs.isEmpty())
        assertTrue(audit.count { it == "executed" } == 2, "audit: $audit")
        // What the car held was read and written down before each clear, and read again afterwards.
        assertEquals(2, saved.size, "audit: $audit")
        assertTrue("stored: P0401" in saved[0] && "MIL on" in saved[0] && "freeze frame: P0401" in saved[0], saved[0])
        assertTrue("U0121" in saved[1], saved[1])
        assertEquals(2, audit.count { it == "read back after clearing" }, "audit: $audit")
    }

    /** The unit keeps reporting a stored code in PID 01 but never answers service 03 or 19. */
    private class MuteFaultMemory(private val inner: SimEcu) : SimEcu by inner {
        override fun handle(request: ByteArray): List<ByteArray> =
            if (request[0].toInt() == 0x03 || request[0].toInt() == 0x19) emptyList() else inner.handle(request)
    }

    @Test
    fun nothingIsClearedWhenTheFaultCodesCannotBeReadFirst() = runTest {
        val base = Scenarios.passatB8().also { it.vehicle.engineRunning = false }
        val muted = SimScenario(
            base.name, base.description, base.protocol, base.adapter, base.ecus.map(::MuteFaultMemory),
            base.vehicle, base.canPadding, base.signals,
        )
        val transport = SimTransport(muted)
        val s = DefaultVehicleSession(
            transport = transport,
            brands = BrandRegistry(listOf(VagBrandModule())),
            policy = ClearOnlyPolicy { true },
            confirmation = { _, _ -> true },
            audit = { audit += it.outcome },
            traffic = RingTrafficLog(clock = { 0L }),
            clock = { 0L },
        )
        s.connect(); s.identify()
        val gateway = s.scanEcus().toList().first { it.ecu.code == "19" }
        assertTrue(gateway.present && gateway.dtcError != null, "gateway: $gateway")
        val sentBefore = transport.commands.size

        val emission = assertFailsWith<GuardDenied> { s.clearEmissionDtcs() }
        assertTrue("could not be read" in emission.reasons.single(), emission.reasons.toString())
        val unit = assertFailsWith<GuardDenied> { s.clearEcuDtcs(gateway.ecu) }
        assertTrue("could not be read" in unit.reasons.single(), unit.reasons.toString())
        val after = transport.commands.drop(sentBefore).map { it.replace(" ", "") }
        assertTrue(after.none { it == "04" || it.startsWith("14FF") }, "a clear was sent: $after")
        assertTrue("executed" !in audit && "saved before clearing" !in audit, "audit: $audit")
    }

    @Test
    fun userCancelBlocksClear() = runTest {
        val s = session(Scenarios.passatB8().also { it.vehicle.engineRunning = false }, enabled = true, confirm = false)
        s.connect(); s.identify()
        assertFailsWith<GuardDenied> { s.clearEmissionDtcs() }
        assertTrue(s.readDtcs(DtcSource.STORED).isNotEmpty())
    }

    @Test
    fun audiQ5Scan() = runTest {
        val s = session(Scenarios.audiQ5())
        s.connect()
        assertEquals("vag", s.identify().brand?.id)
        val reports = s.scanEcus().toList()
        assertTrue(reports.count { it.present } >= 5, reports.joinToString { "${it.ecu.code}:${it.present}:${it.error}" })
    }

    @Test
    fun nonVagCarHasNoBrandModuleAndClonesAreNotCertified() = runTest {
        val s = session(Scenarios.cloneAdapter())
        val state = s.connect() as ConnectionState.Connected
        assertFalse(state.adapter.certified)
        assertEquals(null, s.identify().brand)
        assertTrue(s.scanEcus().toList().isEmpty())
    }

    @Test
    fun legacyKLineCar() = runTest {
        val s = session(Scenarios.kLineLegacy())
        s.connect()
        assertEquals("W0L0TGF4835012345", s.identify().identification.vin)
        assertEquals(4, s.readDtcs(DtcSource.STORED).size)
    }
}
