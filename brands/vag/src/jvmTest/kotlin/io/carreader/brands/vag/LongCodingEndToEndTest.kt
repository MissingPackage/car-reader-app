package io.carreader.brands.vag

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingBackupStore
import io.carreader.core.coding.CodingVerifyException
import io.carreader.core.guard.GuardDenied
import io.carreader.core.guard.SettingsPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.core.util.toHex
import io.carreader.sim.ComposedEcu
import io.carreader.core.link.LinkException
import io.carreader.sim.Scenarios
import io.carreader.sim.SimAdapterProfile
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import io.carreader.sim.UdsEcu
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Long coding through the whole stack: session → guard → gate → ELM driver → simulated VW units. */
class LongCodingEndToEndTest {
    /** 2026-12-21 10:00 UTC: the date the coding login writes is 26 12 21. */
    private val now = 1_797_847_200_000L
    private val audit = mutableListOf<String>()

    private fun session(
        scenario: SimScenario,
        coding: Boolean = true,
        confirm: Boolean = true,
        backups: CodingBackupStore = CodingBackupStore.InMemory(),
    ) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(VagBrandModule())),
        policy = SettingsPolicy(clearsEnabled = { false }, codingEnabled = { coding }),
        confirmation = { _, _ -> confirm },
        audit = { audit += it.outcome },
        traffic = RingTrafficLog(clock = { now }),
        clock = { now },
        codingBackups = backups,
    )

    /** Long requests (the coding login and the coding itself) need an adapter that segments them: an OBDLink. */
    private fun q5(extra: List<ComposedEcu> = emptyList(), adapter: SimAdapterProfile = SimAdapterProfile.OBDLINK_MX) =
        Scenarios.audiQ5(adapter = adapter, extraEcus = extra).also { it.vehicle.engineRunning = false }

    private suspend fun DefaultVehicleSession.unit(code: String): EcuDescriptor {
        connect(); identify()
        return scanEcus().toList().first { it.ecu.code == code && it.present }.ecu
    }

    @Test
    fun readsTheClusterCodingWithItsProfile() = runTest {
        val s = session(q5())
        val cluster = s.unit("17")
        assertTrue(s.codingSupported(cluster))
        val snapshot = s.readCoding(cluster)
        assertEquals("1E0F1851238ACF050285E80018000000", snapshot.coding.toHex(""))
        assertEquals("80A920790A", snapshot.identity.partNumber)
        assertEquals(VagCodingCatalog.AUDI_GEN1_FPK, snapshot.profile)
        assertNull(snapshot.refusal)
        val lapTimer = snapshot.profile!!.settings.first { it.key == "vag_cluster_lap_timer" }
        assertEquals("On", lapTimer.current(snapshot.coding)?.label) // byte 1 = 0F, bit 3 set
    }

    @Test
    fun writesWithLoginSavesTheOriginalAndRestoresIt() = runTest {
        val car = q5()
        val backups = CodingBackupStore.InMemory()
        val s = session(car, backups = backups)
        val cluster = s.unit("17")
        val before = s.readCoding(cluster)
        val lapTimer = before.profile!!.settings.first { it.key == "vag_cluster_lap_timer" }
        val planned = lapTimer.apply(before.coding, lapTimer.options.first { it.label == "Off" })
        assertEquals("1E071851238ACF050285E80018000000", planned.toHex(""))

        assertContentEquals(planned, s.writeCoding(before, planned))
        val unit = (car.ecu(0x714) as ComposedEcu).behaviors.filterIsInstance<UdsEcu>().single()
        assertEquals(listOf("F198=00012F4C001A", "F199=261221", "0600=1E071851238ACF050285E80018000000"), unit.writes)
        assertEquals(0x01, unit.session, "the unit must be handed back in the default session")

        val saved = s.codingBackups(cluster)
        assertEquals(1, saved.size)
        assertContentEquals(before.coding, saved[0].coding)
        assertContentEquals(planned, saved[0].planned)
        assertTrue("saved before writing" in audit && "executed" in audit, "audit: $audit")

        val after = s.readCoding(cluster)
        assertContentEquals(planned, after.coding)
        assertContentEquals(before.coding, s.restoreCoding(after, saved[0]))
        assertContentEquals(before.coding, s.readCoding(cluster).coding)
        assertEquals(2, s.codingBackups(cluster).size, "the coding replaced by a restore is saved too")
    }

    @Test
    fun refusedWhenDisabledOrCancelled() = runTest {
        for ((coding, confirm) in listOf(false to true, true to false)) {
            val car = q5()
            val s = session(car, coding = coding, confirm = confirm)
            val cluster = s.unit("17")
            val before = s.readCoding(cluster)
            val planned = before.coding.copyOf().also { it[0] = 0x00 }
            assertFailsWith<GuardDenied> { s.writeCoding(before, planned) }
            assertContentEquals(before.coding, s.readCoding(cluster).coding)
            assertTrue(s.codingBackups(cluster).isEmpty())
        }
    }

    @Test
    fun neverOnEmissionUnits() = runTest {
        val s = session(q5())
        val engine = s.unit("01")
        val snapshot = s.readCoding(engine)
        assertNotNull(snapshot.refusal)
        val denied = assertFailsWith<GuardDenied> { s.writeCoding(snapshot, snapshot.coding.copyOf().also { it[0] = 0x7F }) }
        assertTrue(denied.reasons.single().contains("emission"), denied.reasons.toString())
    }

    @Test
    fun nothingWrittenWhenTheCodingChangedSinceItWasRead() = runTest {
        val s = session(q5())
        val cluster = s.unit("17")
        val stale = s.readCoding(cluster)
        s.writeCoding(stale, stale.coding.copyOf().also { it[0] = 0x1F })
        val denied = assertFailsWith<GuardDenied> { s.writeCoding(stale, stale.coding.copyOf().also { it[0] = 0x2E }) }
        assertTrue(denied.reasons.single().startsWith("The coding on the car"), denied.reasons.toString())
        assertEquals(0x1F, s.readCoding(cluster).coding[0].toInt())
    }

    @Test
    fun nothingWrittenWhenTheBackupCannotBeStored() = runTest {
        val failing = object : CodingBackupStore {
            override suspend fun save(backup: CodingBackup) = throw IllegalStateException("disk full")
            override suspend fun list(vin: String?, requestId: Int) = emptyList<CodingBackup>()
        }
        val car = q5()
        val s = session(car, backups = failing)
        val cluster = s.unit("17")
        val before = s.readCoding(cluster)
        val denied = assertFailsWith<GuardDenied> { s.writeCoding(before, before.coding.copyOf().also { it[0] = 0x00 }) }
        assertTrue("disk full" in denied.reasons.single(), denied.reasons.toString())
        val unit = (car.ecu(0x714) as ComposedEcu).behaviors.filterIsInstance<UdsEcu>().single()
        assertTrue(unit.writes.isEmpty(), "written: ${unit.writes}")
    }

    @Test
    fun aCodingTheUnitDoesNotKeepIsReported() = runTest {
        val ids = mapOf(
            0xF187 to "5Q4959701A ".encodeToByteArray(), 0xF19E to "EV_DCU".encodeToByteArray(),
            0xF1A5 to byteArrayOf(0, 1, 0x2F, 0x4C, 0, 0x1A), 0x0600 to byteArrayOf(0x01, 0x02, 0x03),
        )
        val door = ComposedEcu(
            "Door electronics, driver", 0x74A, 0x7B4,
            listOf(UdsEcu(dids = ids, writableDids = setOf(0x0600, 0xF198, 0xF199), codingLogin = 0x0600, dropWrites = true)),
        )
        val s = session(q5(listOf(door)))
        val unit = s.unit("42")
        val before = s.readCoding(unit)
        assertFailsWith<CodingVerifyException> { s.writeCoding(before, byteArrayOf(0x01, 0x02, 0x07)) }
        assertTrue(audit.any { it.startsWith("failed") }, "audit: $audit")
        assertEquals(1, s.codingBackups(unit).size)
    }

    @Test
    fun anAdapterThatCannotSegmentSendsNothing() = runTest {
        val car = q5(adapter = SimAdapterProfile.SIMULATOR)
        val s = session(car)
        val cluster = s.unit("17")
        val before = s.readCoding(cluster)
        val failure = assertFailsWith<LinkException> { s.writeCoding(before, before.coding.copyOf().also { it[0] = 0x00 }) }
        assertTrue("only OBDLink" in failure.message.orEmpty(), failure.message)
        val unit = (car.ecu(0x714) as ComposedEcu).behaviors.filterIsInstance<UdsEcu>().single()
        assertTrue(unit.writes.isEmpty(), "written: ${unit.writes}")
        assertContentEquals(before.coding, s.readCoding(cluster).coding)
        assertEquals(0x01, unit.session)
    }

    @Test
    fun longRequestsGoOutWithStpx() = runTest {
        val car = q5()
        val transport = SimTransport(car)
        val s = DefaultVehicleSession(
            transport, BrandRegistry(listOf(VagBrandModule())), SettingsPolicy({ false }, { true }), { _, _ -> true },
            { }, RingTrafficLog(clock = { now }), { now },
        )
        s.connect(); s.identify()
        val cluster = s.scanEcus().toList().first { it.ecu.code == "17" }.ecu
        val before = s.readCoding(cluster)
        s.writeCoding(before, before.coding.copyOf().also { it[3] = 0x50 })
        assertEquals(listOf("2EF19800012F4C001A", "2E06001E0F1850238ACF050285E80018000000"), transport.segmentedRequests)
    }

    @Test
    fun aLockedUnitIsExplained() = runTest {
        val ids = mapOf(
            0xF187 to "5WA959593 ".encodeToByteArray(), 0xF1A5 to byteArrayOf(0, 1, 0x2F, 0x4C, 0, 0x1A), 0x0600 to byteArrayOf(0x01, 0x02),
        )
        // writableDids empty: every 2E is refused with 0x33, as a unit behind SFD answers.
        val door = ComposedEcu("Door electronics, driver", 0x74A, 0x7B4, listOf(UdsEcu(dids = ids)))
        val s = session(q5(listOf(door)))
        val unit = s.unit("42")
        val before = s.readCoding(unit)
        val failure = assertFailsWith<LinkException> { s.writeCoding(before, byteArrayOf(0x01, 0x03)) }
        assertTrue("SFD" in failure.message.orEmpty(), failure.message)
        assertContentEquals(before.coding, s.readCoding(unit).coding)
    }
}
