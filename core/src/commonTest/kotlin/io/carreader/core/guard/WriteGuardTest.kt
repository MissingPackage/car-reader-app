package io.carreader.core.guard

import io.carreader.core.link.AdapterChip
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.EcuResponse
import io.carreader.core.link.RequestOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WriteGuardTest {
    private class RecordingLink : DiagnosticLink {
        val sent = mutableListOf<String>()
        override suspend fun initialize() = adapterInfo!!
        override val busProtocol: BusProtocol? = BusProtocol.CAN_11_500
        override val adapterInfo: AdapterInfo? = AdapterInfo("ELM327 v1.5", null, AdapterChip.ELM327_CLONE, false, true, true, certified = false)
        override suspend fun request(target: EcuAddress, payload: ByteArray, options: RequestOptions): List<EcuResponse> {
            sent += "${target.requestId.toString(16)}:" + payload.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
            return listOf(EcuResponse(target.responseId, byteArrayOf((payload[0] + 0x40).toByte())))
        }
        override suspend fun readBatteryVoltage(): Double? = 12.5
        override suspend fun close() = Unit
    }

    private class Ctx(var speed: Int? = 0, var rpm: Int? = 0, var volts: Double? = 12.6) : GuardContext {
        override val adapter = AdapterInfo("STN2255", "5.10", AdapterChip.STN, true, true, true, certified = true)
        override val busProtocol: BusProtocol? = BusProtocol.CAN_11_500
        override suspend fun vehicleSpeedKmh() = speed
        override suspend fun engineRpm() = rpm
        override suspend fun batteryVoltage() = volts
    }

    private val audit = mutableListOf<String>()
    private val ecu = EcuAddress(0x713, 0x77D)
    private val clear = MutationRequest(MutationKind.CLEAR_ECU_DTC, ecu, "03 Brakes", "Clear")
    private var faultMemory = "P0301"
    private val read: suspend () -> String = { faultMemory }
    private val details = mutableListOf<String?>()

    private fun setup(enabled: Boolean = true, confirm: suspend () -> Boolean = { true }): Pair<WriteGuard, GatedLink> {
        val guard = WriteGuard(ClearOnlyPolicy { enabled }, StandardChecks.all(), { _, _ -> confirm() }, { audit += it.outcome; details += it.details }, { 0L })
        return guard to GatedLink(link, guard)
    }

    private val link = RecordingLink()

    @Test
    fun readsPassWithoutPermit() = runTest {
        val (_, gated) = setup()
        gated.request(EcuAddress.OBD_FUNCTIONAL, byteArrayOf(0x01, 0x0C), RequestOptions())
        gated.request(ecu, byteArrayOf(0x22, 0xF1.toByte(), 0x87.toByte()), RequestOptions())
        gated.request(ecu, byteArrayOf(0x10, 0x01), RequestOptions()) // back to the default session: always allowed
        assertEquals(3, link.sent.size)
    }

    @Test
    fun extendedSessionNeedsAStatedReasonEachTime() = runTest {
        val (_, gated) = setup()
        val extended = byteArrayOf(0x10, 0x03)
        assertFailsWith<GuardDenied> { gated.request(ecu, extended, RequestOptions()) }
        assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x10, 0x83.toByte()), RequestOptions()) }
        assertTrue(link.sent.isEmpty())
        assertEquals(listOf("denied at gate", "denied at gate"), audit)

        gated.permitExtendedSession(ecu, "the data row declares it")
        // The permit is for that unit only...
        assertFailsWith<GuardDenied> { gated.request(EcuAddress(0x7E0, 0x7E8), extended, RequestOptions()) }
        gated.request(ecu, extended, RequestOptions())
        assertEquals(listOf("713:10 03"), link.sent)
        assertEquals("session opened", audit.last())
        // ...and for one request.
        assertFailsWith<GuardDenied> { gated.request(ecu, extended, RequestOptions()) }
        // A session permit never lets a write or another session through.
        gated.permitExtendedSession(ecu, "test")
        assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x10, 0x02), RequestOptions()) }
        assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x2E, 0x01, 0x02, 0x03), RequestOptions()) }
        assertEquals(1, link.sent.size)
    }

    @Test
    fun unguardedMutationsAndUnknownServicesAreRefused() = runTest {
        val (_, gated) = setup()
        for (payload in listOf(byteArrayOf(0x14, -1, -1, -1), byteArrayOf(0x11, 0x01), byteArrayOf(0x10, 0x02),
            byteArrayOf(0x10, 0x85.toByte()), byteArrayOf(0x30, 0x01, 0x07), byteArrayOf(0x2C), byteArrayOf(0x83.toByte()))) {
            assertFailsWith<GuardDenied> { gated.request(ecu, payload, RequestOptions()) }
        }
        assertTrue(link.sent.isEmpty())
        assertTrue(audit.all { it == "denied at gate" } && audit.size == 7)
    }

    @Test
    fun permitCoversOnlyApprovedServiceAndTarget() = runTest {
        val (guard, gated) = setup()
        guard.execute(clear, Ctx(), read) {
            gated.request(ecu, byteArrayOf(0x14, -1, -1, -1), RequestOptions())
            assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x2E, 0xF1.toByte(), 0x90.toByte(), 0x41), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x31, 0x01, 0x02, 0x03), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(EcuAddress.OBD_FUNCTIONAL, byteArrayOf(0x14, -1, -1, -1), RequestOptions()) }
        }
        assertEquals(listOf("713:14 ff ff ff"), link.sent)
    }

    @Test
    fun otherCoroutinesGetNoPermitDuringExecute() = runTest {
        val (guard, gated) = setup()
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch { guard.execute(clear, Ctx(), read) { inside.complete(Unit); release.await() } }
        inside.await()
        val intruder = async { runCatching { gated.request(ecu, byteArrayOf(0x14, -1, -1, -1), RequestOptions()) } }
        assertTrue(intruder.await().exceptionOrNull() is GuardDenied)
        release.complete(Unit)
        job.join()
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun disabledPolicyBlocksAndAudits() = runTest {
        val (guard, _) = setup(enabled = false)
        assertFailsWith<GuardDenied> { guard.execute(clear, Ctx(), read) { } }
        assertTrue(audit.single().startsWith("denied"))
    }

    @Test
    fun writesNeverAllowedByClearOnlyPolicy() = runTest {
        val (guard, _) = setup()
        val write = MutationRequest(MutationKind.WRITE_DATA, ecu, "x", "x")
        assertFailsWith<GuardDenied> { guard.execute(write, Ctx()) { } }
    }

    @Test
    fun movingOrLowBatteryOrUnknownSpeedBlocks() = runTest {
        val (guard, _) = setup()
        for (ctx in listOf(Ctx(speed = 30), Ctx(speed = null), Ctx(volts = 11.2), Ctx(volts = null), Ctx(rpm = 800))) {
            assertFailsWith<GuardDenied> { guard.execute(clear, ctx, read) { } }
        }
        assertEquals(5, audit.size)
    }

    @Test
    fun unknownRpmOnlyWarnsForClears() = runTest {
        val (guard, _) = setup()
        var ran = false
        guard.execute(clear, Ctx(rpm = null), read) { ran = true }
        assertTrue(ran)
    }

    @Test
    fun checksRunAgainAfterConfirmation() = runTest {
        val ctx = Ctx()
        val (guard, _) = setup(confirm = { ctx.speed = 12; true })
        assertFailsWith<GuardDenied> { guard.execute(clear, ctx, read) { } }
    }

    @Test
    fun cancelAndThrowingChecksAreAudited() = runTest {
        val (guard, _) = setup(confirm = { false })
        assertFailsWith<GuardDenied> { guard.execute(clear, Ctx(), read) { } }
        val (guard2, _) = setup()
        val throwing = object : GuardContext by Ctx() { override suspend fun vehicleSpeedKmh(): Int? = error("bt drop") }
        assertFailsWith<GuardDenied> { guard2.execute(clear, throwing, read) { } }
        assertEquals(2, audit.size)
    }

    @Test
    fun auditFailureDoesNotMaskSuccess() = runTest {
        val guard = WriteGuard(ClearOnlyPolicy { true }, StandardChecks.all(), { _, _ -> true }, { if (it.outcome == "executed") error("disk full") }, { 0L })
        assertEquals(42, guard.execute(clear, Ctx(), read) { 42 })
    }

    @Test
    fun clearingNeedsTheRecordsReadAndSavedFirst() = runTest {
        val (guard, gated) = setup()
        val emission = MutationRequest(MutationKind.CLEAR_EMISSION_DTC, EcuAddress.OBD_FUNCTIONAL, "All", "Clear")
        var ran = false
        // No reader at all: refused for both kinds of clear, before the user is even asked.
        for (request in listOf(clear, emission)) {
            val denied = assertFailsWith<GuardDenied> { guard.execute(request, Ctx()) { ran = true } }
            assertEquals(listOf(WriteGuard.NO_EVIDENCE), denied.reasons)
        }
        // The records cannot be read: refused, nothing sent.
        val unreadable = assertFailsWith<GuardDenied> {
            guard.execute(clear, Ctx(), evidence = { error("no answer") }) { ran = true }
        }
        assertTrue(unreadable.reasons.single().startsWith("The records this operation erases could not be read"), unreadable.reasons.toString())
        assertFalse(ran)
        assertTrue(link.sent.isEmpty())
        audit.clear(); details.clear()

        // Read, saved, cleared, read back: the log holds what the car had and what it has now.
        guard.execute(clear, Ctx(), read) {
            gated.request(ecu, byteArrayOf(0x14, -1, -1, -1), RequestOptions())
            faultMemory = "none"
        }
        assertEquals(listOf("saved before clearing", "executed", "read back after clearing"), audit)
        assertEquals(listOf("P0301", null, "none"), details)
    }

    @Test
    fun nothingIsClearedWhenTheRecordsCannotBeSaved() = runTest {
        var ran = false
        val guard = WriteGuard(ClearOnlyPolicy { true }, StandardChecks.all(), { _, _ -> true }, { error("disk full") }, { 0L })
        val denied = assertFailsWith<GuardDenied> { guard.execute(clear, Ctx(), read) { ran = true } }
        assertTrue(denied.reasons.single().startsWith("The records this operation erases could not be saved"), denied.reasons.toString())
        assertFalse(ran)
    }

    @Test
    fun aClearThatFailsOnTheWayBackIsRecordedAndTheCarIsReadAgain() = runTest {
        // The request left the phone and its answer did not come: the memory may be erased all the same.
        val (guard, _) = setup()
        val e = assertFailsWith<IllegalStateException> {
            guard.execute(clear, Ctx(), read) {
                faultMemory = "none"
                error("result unknown")
            }
        }
        assertEquals("result unknown", e.message)
        assertEquals("saved before clearing", audit[0])
        assertTrue(audit[1].startsWith("failed, result unknown"), audit.toString())
        assertEquals("read back after clearing", audit[2])
        assertEquals(listOf("P0301", null, "none"), details)
    }

    @Test
    fun aCallerCancelledDuringTheClearStillGetsItsOutcomeRecorded() = runTest {
        val (guard, _) = setup()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val job = launch {
            guard.execute(clear, Ctx(), read) {
                started.complete(Unit)
                finish.await() // the request is on the wire
                faultMemory = "none"
            }
        }
        started.await()
        job.cancel() // the user leaves the screen, the session is closed
        finish.complete(Unit)
        job.join()
        assertEquals(listOf("saved before clearing", "executed", "read back after clearing"), audit)
        assertEquals(listOf("P0301", null, "none"), details)
    }

    @Test
    fun aCallerCancelledBeforeTheClearSendsNothingAndIsRecorded() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val (guard, _) = setup(confirm = { gate.await() })
        var ran = false
        val job = launch { guard.execute(clear, Ctx(), read) { ran = true } }
        testScheduler.runCurrent()
        job.cancel()
        job.join()
        assertFalse(ran)
        assertEquals(listOf("cancelled"), audit)
    }

    @Test
    fun readBackFailureDoesNotChangeTheOutcome() = runTest {
        val (guard, _) = setup()
        var reads = 0
        assertEquals(7, guard.execute(clear, Ctx(), evidence = { if (reads++ == 0) "P0301" else error("timeout") }) { 7 })
        assertEquals("read back after clearing failed: timeout", audit.last())
    }

    @Test
    fun defaultPolicyRefusesBothClears() = runTest {
        // What a delivered build does until the user switches clearing on: 04 and 14 never leave the phone.
        for (policy in listOf(GuardPolicy.Disabled, ClearOnlyPolicy { false })) {
            val guard = WriteGuard(policy, StandardChecks.all(), { _, _ -> true }, { audit += it.outcome }, { 0L })
            val gated = GatedLink(link, guard)
            val emission = MutationRequest(MutationKind.CLEAR_EMISSION_DTC, EcuAddress.OBD_FUNCTIONAL, "All", "Clear")
            assertFailsWith<GuardDenied> {
                guard.execute(emission, Ctx(), read) { gated.request(EcuAddress.OBD_FUNCTIONAL, byteArrayOf(0x04), RequestOptions()) }
            }
            assertFailsWith<GuardDenied> {
                guard.execute(clear, Ctx(), read) { gated.request(ecu, byteArrayOf(0x14, -1, -1, -1), RequestOptions()) }
            }
            assertFailsWith<GuardDenied> { gated.request(EcuAddress.OBD_FUNCTIONAL, byteArrayOf(0x04), RequestOptions()) }
            assertFailsWith<GuardDenied> { gated.request(ecu, byteArrayOf(0x14, -1, -1, -1), RequestOptions()) }
        }
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun nestedExecuteFailsFast() = runTest {
        val (guard, _) = setup()
        assertFailsWith<IllegalStateException> { guard.execute(clear, Ctx(), read) { guard.execute(clear, Ctx(), read) { } } }
    }
}
