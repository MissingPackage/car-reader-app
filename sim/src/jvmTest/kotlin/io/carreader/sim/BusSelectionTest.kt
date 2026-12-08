package io.carreader.sim

import io.carreader.core.link.BusProtocol
import io.carreader.core.link.BusUnavailableException
import io.carreader.core.link.CanBus
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.util.hexToBytes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The physical side of bus selection, which the first simulator did not model: the bit rate of pins 3/11, lost
 * prompts in the middle of a switch, cancellation at any point, and what the adapter is left on at the end.
 * The rule under test: no frame ever leaves at a bit rate where no valid traffic was heard, and no request ever
 * leaves on a bus other than its target's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BusSelectionTest {
    private val pcm = EcuAddress(0x7E0, 0x7E8)
    private val cluster2 = EcuAddress(0x720, 0x728, bus = CanBus.SECOND_CAN)
    private val testerPresent = "3E 00".hexToBytes()
    private val vinRead = "22 F1 90".hexToBytes()

    private suspend fun connect(scenario: SimScenario): Pair<ElmLink, SimTransport> {
        val t = SimTransport(scenario)
        val link = ElmLink(t)
        link.initialize()
        return link to t
    }

    /** Every request frame went out on the bus of the unit it was meant for. */
    private fun assertNoStrayFrames(t: SimTransport) {
        for ((bus, id) in t.transmissions) {
            when (id) {
                0x720 -> assertEquals(SimBus.SECOND_CAN, bus, "0x720 sent on $bus: ${t.transmissions}")
                0x7E0, 0x7DF -> assertEquals(SimBus.HS_CAN, bus, "0x${id.toString(16)} sent on $bus: ${t.transmissions}")
            }
        }
        assertEquals(0, t.wrongRateTransmissions, "frames sent at a wrong bit rate")
        assertEquals(0, t.wrongRateAcknowledges, "acknowledged at a wrong bit rate while listening")
    }

    @Test
    fun msCanIsHeardAt125BeforeAnythingIsSent() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        val answer = link.request(cluster2, vinRead).single()
        assertEquals(0x728, answer.sourceId)
        assertEquals(125_000, link.secondBusActivity?.bitRate)
        assertEquals(125_000, t.adapterSecondRate)
        // Receive-only mode and a listen come before the first frame on pins 3/11.
        val firstFrame = t.commands.indexOf("22F190")
        assertTrue(t.commands.indexOf("STCMM0") in 0 until firstFrame, "commands: ${t.commands}")
        assertTrue(t.commands.indexOf("STMA") in 0 until firstFrame, "commands: ${t.commands}")
        assertNoStrayFrames(t)
    }

    @Test
    fun secondHighSpeedBusIsMeasuredAt500AndUsedAtThatRate() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordSecondHighSpeedBus())
        val answer = link.request(cluster2, vinRead).single()
        assertEquals(0x728, answer.sourceId)
        assertEquals(500_000, link.secondBusActivity?.bitRate)
        assertEquals(500_000, t.adapterSecondRate)
        assertNoStrayFrames(t)
        // And back: the engine is asked on pins 6/14.
        assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId)
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertNoStrayFrames(t)
    }

    @Test
    fun nothingIsTransmittedWhenPins3And11AreSilent() = runTest {
        // A Focus has no bus on pins 3/11 in this scenario; the adapter could switch there.
        val (link, t) = connect(ToyotaFordScenarios.fordFocus(SimAdapterProfile.OBDLINK_MX))
        val e = assertFailsWith<BusUnavailableException> { link.request(cluster2, vinRead) }
        assertTrue(e.message!!.contains("nothing was transmitted"), e.message)
        assertTrue(t.transmissions.none { it.first == SimBus.SECOND_CAN }, "transmissions: ${t.transmissions}")
        assertNotNull(link.secondBusActivity)
        assertNull(link.secondBusActivity?.bitRate)
        assertEquals(SimBus.HS_CAN, t.adapterBus, "the adapter went back to pins 6/14")
        // Asked again right away: not even the adapter is touched.
        val before = t.commands.size
        assertFailsWith<BusUnavailableException> { link.request(cluster2, vinRead) }
        assertEquals(before, t.commands.size)
        assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId)
        assertNoStrayFrames(t)
    }

    @Test
    fun ignitionOffOnPins3And11IsSilenceToo() = runTest {
        val scenario = ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX)
        val (link, t) = connect(scenario)
        scenario.vehicle.ignitionOn = false
        assertFailsWith<BusUnavailableException> { link.request(cluster2, vinRead) }
        assertTrue(t.transmissions.none { it.first == SimBus.SECOND_CAN })
    }

    @Test
    fun adapterThatCannotListenSilentlyDoesNotTransmit() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX.copy(unsupported = setOf("STCMM"))))
        val e = assertFailsWith<BusUnavailableException> { link.request(cluster2, vinRead) }
        assertTrue(e.message!!.contains("STCMM"), e.message)
        assertTrue(t.transmissions.none { it.first == SimBus.SECOND_CAN })
        assertEquals(SimBus.HS_CAN, t.adapterBus)
    }

    @Test
    fun lostPromptAfterThePresetLeavesNoRequestOnTheWrongBus() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        // The adapter executes STP 53 but its answer never arrives: the driver cannot know where the adapter is.
        t.swallowReplyOnce("STP53")
        assertFailsWith<LinkException> { link.request(cluster2, vinRead) }
        assertEquals(SimBus.SECOND_CAN, t.adapterBus, "the adapter did switch")
        // The next request to the engine must put the adapter back first.
        assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId)
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertNoStrayFrames(t)
        // And the second bus still works afterwards.
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertNoStrayFrames(t)
    }

    @Test
    fun lostPromptOnTheWayBackLeavesNoRequestOnTheWrongBus() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        t.swallowReplyOnce("STP33")
        assertFailsWith<LinkException> { link.request(pcm, testerPresent) }
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId)
        assertNoStrayFrames(t)
    }

    @Test
    fun rejectedReportOfThePresetIsNotTakenAsASwitch() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        // STP 33 is refused once: the adapter stays on pins 3/11, and the engine request must not go out there.
        t.rejectOnce("STP33")
        assertFailsWith<LinkException> { link.request(pcm, testerPresent) }
        assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId)
        assertNoStrayFrames(t)
    }

    @Test
    fun cancellationAtAnyPointNeverPutsARequestOnTheWrongBus() = runTest {
        // Cancel a request to the second bus after every possible amount of (virtual) time, then use both buses.
        for (cancelAfterMs in 0L..2600L step 25L) {
            val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
            val job = launch { runCatching { link.request(cluster2, vinRead) } }
            advanceTimeBy(cancelAfterMs)
            job.cancelAndJoin()
            assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId, "after cancelling at $cancelAfterMs ms")
            assertEquals(SimBus.HS_CAN, t.adapterBus, "after cancelling at $cancelAfterMs ms")
            assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId, "after cancelling at $cancelAfterMs ms")
            assertNoStrayFrames(t)
        }
    }

    @Test
    fun cancellationOnTheWayBackNeverPutsARequestOnTheWrongBus() = runTest {
        for (cancelAfterMs in 0L..600L step 25L) {
            val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
            assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
            val job = launch { runCatching { link.request(pcm, testerPresent) } }
            advanceTimeBy(cancelAfterMs)
            job.cancelAndJoin()
            assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId, "after cancelling at $cancelAfterMs ms")
            assertEquals(0x7E8, link.request(pcm, testerPresent).single().sourceId, "after cancelling at $cancelAfterMs ms")
            assertNoStrayFrames(t)
        }
    }

    @Test
    fun closePutsTheAdapterBackOnTheDiagnosticBus() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertEquals(SimBus.SECOND_CAN, t.adapterBus)
        link.close()
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertEquals("33", t.adapterPreset)
    }

    @Test
    fun closeWhileCancelledStillRestoresTheAdapter() = runTest {
        val (link, t) = connect(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.OBDLINK_MX))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        val job = launch {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                link.close() // what a cancelled screen does on its way out
            }
        }
        advanceTimeBy(1)
        job.cancelAndJoin()
        assertEquals(SimBus.HS_CAN, t.adapterBus)
    }

    @Test
    fun aTwentyNineBitUnitIsReachedOnAnElevenBitCarAndTheAdapterComesBack() = runTest {
        val body = EcuAddress(0x18DA40F1, 0x18DAF140, extendedId = true)
        for (adapter in listOf(SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.CLONE_V21, SimAdapterProfile.SIMULATOR)) {
            val scenario = SimScenario(
                name = "11-bit OBD, 29-bit body unit", description = "test",
                protocol = BusProtocol.CAN_11_500, adapter = adapter,
                ecus = listOf(
                    ComposedEcu("Engine", 0x7E0, 0x7E8, UdsEcu(dids = mapOf(0xF190 to "ENGINE".encodeToByteArray()))),
                    ComposedEcu("Body", 0x18DA40F1, 0x18DAF140, listOf(UdsEcu(dids = mapOf(0xF190 to "BODY29".encodeToByteArray()))), answersObdFunctional = false),
                ),
            )
            val (link, t) = connect(scenario)
            assertEquals(BusProtocol.CAN_11_500, link.busProtocol)
            val a = link.request(body, vinRead).single()
            assertEquals(0x18DAF140, a.sourceId, adapter.ati)
            assertEquals("BODY29", a.payload.copyOfRange(3, a.payload.size).decodeToString())
            val b = link.request(pcm, vinRead).single()
            assertEquals(0x7E8, b.sourceId, adapter.ati)
            assertEquals(BusProtocol.CAN_11_500, link.busProtocol, "the detected OBD protocol does not change")
            link.request(body, vinRead)
            link.close()
            assertEquals(BusProtocol.CAN_11_500, t.adapterProtocol, "left on the 11-bit preset: ${t.commands.takeLast(6)}")
        }
    }

    @Test
    fun listeningTellsAProductionBusFromAGatewayAndSendsNothing() = runTest {
        val quiet = Scenarios.passatB8(adapter = SimAdapterProfile.OBDLINK_MX)
        val (gatewayLink, gatewayT) = connect(quiet)
        val sent = gatewayT.transmissions.size
        val silence = gatewayLink.listen(CanBus.HS_CAN)
        assertNotNull(silence)
        assertTrue(silence.quiet)
        assertEquals(sent, gatewayT.transmissions.size)

        for (adapter in listOf(SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.CLONE_V21, SimAdapterProfile.CLONE_V15)) {
            val busy = SimScenario(
                name = "production bus", description = "test", protocol = BusProtocol.CAN_11_500, adapter = adapter,
                ecus = listOf(ComposedEcu("Engine", 0x7E0, 0x7E8, UdsEcu(dids = mapOf(0xF190 to "ENGINE".encodeToByteArray())))),
                backgroundTraffic = mapOf(SimBus.HS_CAN to listOf(0x0C1, 0x1A0, 0x380)),
            )
            val (link, t) = connect(busy)
            val before = t.transmissions.size
            val heard = link.listen(CanBus.HS_CAN)
            assertNotNull(heard, adapter.ati)
            assertFalse(heard.quiet, adapter.ati)
            assertEquals(setOf(0x0C1, 0x1A0, 0x380), heard.ids, adapter.ati)
            assertEquals(before, t.transmissions.size, "listening transmits nothing")
            // The adapter is usable right after.
            assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId, adapter.ati)
        }
    }
}
