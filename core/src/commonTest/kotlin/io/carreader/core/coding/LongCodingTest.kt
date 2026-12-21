package io.carreader.core.coding

import io.carreader.core.guard.AuditEvent
import io.carreader.core.guard.GatedLink
import io.carreader.core.guard.GuardContext
import io.carreader.core.guard.GuardDenied
import io.carreader.core.guard.MutationKind
import io.carreader.core.guard.MutationRequest
import io.carreader.core.guard.SettingsPolicy
import io.carreader.core.guard.StandardChecks
import io.carreader.core.guard.WriteGuard
import io.carreader.core.link.AdapterChip
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.EcuResponse
import io.carreader.core.link.RequestOptions
import io.carreader.core.util.CivilDate
import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LongCodingTest {
    @Test
    fun aBitSettingChangesOnlyItsBit() {
        val setting = CodingSetting.bit("k", "Lap timer", 1, 3, SettingStatus.REPORTED, "test")
        val coding = "1E0F18".hexToBytes()
        assertEquals("On", setting.current(coding)?.label)
        val off = setting.apply(coding, setting.options.first { it.label == "Off" })
        assertEquals("1E0718", off.toHex(""))
        assertEquals(listOf("byte 1: 0F -> 07 (bit 3 off)"), CodingDiff.describe(coding, off))
        assertEquals("1E0F18", coding.toHex(""), "the input is not changed")
    }

    @Test
    fun aFieldOfSeveralBitsKeepsTheOtherBits() {
        val belt = CodingSetting(
            "belt", "Seat belt reminder", 0, 0x30,
            listOf(CodingOption("Version 1", 0x10), CodingOption("Version 2", 0x20), CodingOption("Off", 0x00)),
            SettingStatus.REPORTED, "test",
        )
        val coding = byteArrayOf(0x9F.toByte())
        assertEquals("Version 1", belt.current(coding)?.label)
        assertEquals("8F", belt.apply(coding, belt.options[2]).toHex(""))
        assertNull(belt.current(byteArrayOf(0x30)), "a value no option names is not given a name")
        assertNull(belt.value(ByteArray(0)))
        assertFailsWith<IllegalArgumentException> { CodingSetting("x", "x", 0, 0x30, listOf(CodingOption("bad", 0x40)), SettingStatus.REPORTED, "") }
    }

    @Test
    fun profilesApplyOnlyToTheUnitsTheyName() {
        val profile = CodingProfile("p", "Cluster", "none", dataSets = listOf("EV_DashBoardFPK"), settings = emptyList())
        assertTrue(profile.matches(UnitIdentity(dataSet = "EV_DashBoardFPKAU49X")))
        assertFalse(profile.matches(UnitIdentity(dataSet = "")))
        assertFalse(profile.matches(UnitIdentity(partNumber = "EV_DashBoardFPK")))
        assertFailsWith<IllegalArgumentException> { CodingProfile("q", "Any", "none", settings = emptyList()) }
    }

    @Test
    fun civilDates() {
        assertEquals(CivilDate(1970, 1, 1), CivilDate.fromEpochMs(0))
        assertEquals(CivilDate(2026, 12, 21), CivilDate.fromEpochMs(1_797_847_200_000L))
        assertEquals(CivilDate(2024, 2, 29), CivilDate.fromEpochMs(1_709_164_800_000L))
        assertEquals(CivilDate(1969, 12, 31), CivilDate.fromEpochMs(-1))
    }

    private class Link : DiagnosticLink {
        val sent = mutableListOf<String>()
        override suspend fun initialize() = adapterInfo!!
        override val busProtocol: BusProtocol? = BusProtocol.CAN_11_500
        override val adapterInfo: AdapterInfo? = AdapterInfo("STN2255", "5.10", AdapterChip.STN, true, true, true, certified = true)
        override suspend fun request(target: EcuAddress, payload: ByteArray, options: RequestOptions): List<EcuResponse> {
            sent += payload.toHex("")
            return listOf(EcuResponse(target.responseId, byteArrayOf((payload[0] + 0x40).toByte()) + payload.copyOfRange(1, payload.size.coerceAtMost(3))))
        }
        override suspend fun readBatteryVoltage(): Double? = 12.6
        override suspend fun close() = Unit
    }

    private object Ctx : GuardContext {
        override val adapter = AdapterInfo("STN2255", "5.10", AdapterChip.STN, true, true, true, certified = true)
        override val busProtocol: BusProtocol? = BusProtocol.CAN_11_500
        override suspend fun vehicleSpeedKmh() = 0
        override suspend fun engineRpm() = 0
        override suspend fun batteryVoltage() = 12.6
    }

    @Test
    fun aCodingPermitCoversItsIdentifiersOnly() = runTest {
        val audit = mutableListOf<AuditEvent>()
        val guard = WriteGuard(SettingsPolicy({ false }, { true }), StandardChecks.all(), { _, _ -> true }, { audit += it }, { 0L })
        val link = Link()
        val gated = GatedLink(link, guard)
        val unit = EcuAddress(0x714, 0x77E)
        val request = MutationRequest(MutationKind.WRITE_CODING, unit, "17", "coding", identifiers = setOf(0x0600, 0xF198, 0xF199))
        guard.execute(request, Ctx, evidence = { "coding 00" }) {
            gated.request(unit, "2E0600AABB".hexToBytes(), RequestOptions())
            gated.request(unit, "2EF19800012F".hexToBytes(), RequestOptions())
            // Another identifier (an adaptation channel, the VIN), another unit, another service: refused.
            assertFailsWith<GuardDenied> { gated.request(unit, "2E09A101".hexToBytes(), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(unit, "2EF19041".hexToBytes(), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(EcuAddress(0x70E, 0x778), "2E0600AABB".hexToBytes(), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(unit, "14FFFFFF".hexToBytes(), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(unit, "2E06".hexToBytes(), RequestOptions()) }
        }
        assertEquals(listOf("2E0600AABB", "2EF19800012F"), link.sent)
        assertEquals("saved before writing", audit.first().outcome)
    }

    @Test
    fun aCodingWriteNeedsItsBackupAndItsOwnSetting() = runTest {
        val clearsOnly = WriteGuard(SettingsPolicy({ true }, { false }), StandardChecks.all(), { _, _ -> true }, { }, { 0L })
        val request = MutationRequest(MutationKind.WRITE_CODING, EcuAddress(0x714, 0x77E), "17", "coding", identifiers = setOf(0x0600))
        assertFailsWith<GuardDenied> { clearsOnly.execute(request, Ctx, evidence = { "x" }) { } }
        val coding = WriteGuard(SettingsPolicy({ false }, { true }), StandardChecks.all(), { _, _ -> true }, { }, { 0L })
        assertFailsWith<GuardDenied> { coding.execute(request, Ctx) { } }
        val refused = assertFailsWith<GuardDenied> { coding.execute(request, Ctx, evidence = { throw CodingChangedException("01".hexToBytes(), "02".hexToBytes()) }) { } }
        assertTrue(refused.reasons.single().startsWith("The coding on the car (02)"), refused.reasons.toString())
    }
}
