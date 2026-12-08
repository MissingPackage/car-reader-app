package io.carreader.sim

import io.carreader.core.link.BusProtocol
import io.carreader.core.link.BusUnavailableException
import io.carreader.core.link.CanBus
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.util.hexToBytes
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What the driver believes about the adapter against what the adapter really is on: after a restart nobody asked
 * for, after a request cancelled between a setting and its answer, and where the adapter cannot answer the
 * question it is asked. The rule under test: a request frame goes to the unit and the bus it was meant for, or
 * not at all.
 */
class AdapterStateTest {
    private val pcm = EcuAddress(0x7E0, 0x7E8)
    private val tcm = EcuAddress(0x7E1, 0x7E9)
    private val absent = EcuAddress(0x7A0, 0x7A8)
    private val cluster2 = EcuAddress(0x720, 0x728, bus = CanBus.SECOND_CAN)
    private val vinRead = "22 F1 90".hexToBytes()
    private val clear = "14 FF FF FF".hexToBytes()

    private suspend fun connect(scenario: SimScenario): Pair<ElmLink, SimTransport> {
        val t = SimTransport(scenario)
        return ElmLink(t).also { it.initialize() } to t
    }

    private fun fiesta(adapter: SimAdapterProfile = SimAdapterProfile.OBDLINK_MX) = ToyotaFordScenarios.fordFiestaMsCan(adapter)

    private fun assertEveryFrameOnItsBus(t: SimTransport) {
        for ((bus, id) in t.transmissions) {
            when (id) {
                0x720 -> assertEquals(SimBus.SECOND_CAN, bus, "0x720 sent on $bus: ${t.transmissions}")
                0x7E0, 0x7E1, 0x7A0, 0x7DF -> assertEquals(SimBus.HS_CAN, bus, "0x${id.toString(16)} sent on $bus: ${t.transmissions}")
            }
        }
        assertEquals(0, t.wrongRateTransmissions, "frames sent at a wrong bit rate")
        assertEquals(0, t.wrongRateAcknowledges, "acknowledged at a wrong bit rate while listening")
    }

    @Test
    fun aRestartIsSeenBeforeTheNextRequestIsWritten() = runTest {
        for (adapter in listOf(SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.SIMULATOR, SimAdapterProfile.CLONE_V15)) {
            val (link, t) = connect(fiesta(adapter))
            assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
            val before = t.transmissions.size
            t.restart() // the header is 7DF again, and the driver has 7E0 remembered
            // A request that changes the unit: sent functionally it would reach every unit of the car.
            link.request(pcm, clear)
            val after = t.transmissions.drop(before)
            assertEquals(listOf(SimBus.HS_CAN to 0x7E0), after, "${adapter.at1}: frames after the restart")
            assertEquals(0, t.searchesWithUnitHeader, "${adapter.at1}: the protocol search was driven by a unit request")
        }
    }

    @Test
    fun aRestartOnTheSecondBusPutsNoFrameOnTheFirst() = runTest {
        val (link, t) = connect(fiesta())
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        t.restart() // back on pins 6/14 by itself
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertEveryFrameOnItsBus(t)
    }

    @Test
    fun afterARestartTheMeasuredProtocolIsSetAgainNotSearched() = runTest {
        for (adapter in listOf(SimAdapterProfile.OBDLINK_MX, SimAdapterProfile.SIMULATOR)) {
            val (link, t) = connect(fiesta(adapter))
            t.restart()
            // The first request after the restart is to a unit that is not there: left to its automatic search, the
            // adapter would walk through every protocol with this unit's header.
            assertTrue(runCatching { link.request(absent, vinRead) }.getOrDefault(emptyList()).isEmpty())
            assertEquals(0, t.searchesWithUnitHeader, adapter.at1)
            assertEquals(BusProtocol.CAN_11_500, t.adapterProtocol, adapter.at1)
            assertEquals(BusProtocol.CAN_11_500, link.busProtocol, adapter.at1)
            assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        }
    }

    @Test
    fun aControlUnitIsNotAskedWhileTheProtocolIsUnknown() = runTest {
        val scenario = fiesta(SimAdapterProfile.SIMULATOR)
        scenario.vehicle.ignitionOn = false
        val (link, t) = connect(scenario)
        assertEquals(null, link.busProtocol)
        val e = assertFailsWith<LinkException> { link.request(pcm, vinRead) }
        assertTrue(e.message!!.contains("protocol"), e.message)
        assertEquals(0, t.searchesWithUnitHeader)
        assertTrue(t.transmissions.none { it.second == 0x7E0 }, "transmissions: ${t.transmissions}")
        // Ignition on: the OBD-II request finds the protocol, then the unit is asked.
        scenario.vehicle.ignitionOn = true
        assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        assertEquals(BusProtocol.CAN_11_500, link.busProtocol)
        assertEquals(0, t.searchesWithUnitHeader)
    }

    /**
     * Cancels the request to [second] right after each of its commands was written (so the adapter has taken the
     * command and the driver never read the answer), then asks [first] again: its frame must go to [first].
     */
    private fun cancelledAtEveryCommand(first: EcuAddress, second: EcuAddress) = runTest {
        var steps = Int.MAX_VALUE
        var step = 1
        while (step <= steps) {
            val sim = SimTransport(fiesta())
            val t = FaultyTransport(sim)
            val link = ElmLink(t).also { it.initialize() }
            assertEquals(first.responseId, link.request(first, vinRead).single().sourceId)
            val start = t.commands
            var job: Job? = null
            var cancelled = false
            t.onCommand = { number, _ ->
                if (number - start == step) {
                    cancelled = true
                    job?.cancel()
                }
            }
            job = launch { runCatching { link.request(second, vinRead) } }
            job.join()
            t.onCommand = null
            if (!cancelled) {
                // The whole request took fewer commands than this: every point has been tried.
                steps = step - 1
                break
            }
            val before = sim.transmissions.size
            assertEquals(first.responseId, link.request(first, vinRead).single().sourceId, "after cancelling at command $step")
            val expected = (if (first.bus == CanBus.SECOND_CAN) SimBus.SECOND_CAN else SimBus.HS_CAN) to first.requestId
            assertEquals(listOf(expected), sim.transmissions.drop(before), "after cancelling at command $step")
            assertEquals(second.responseId, link.request(second, vinRead).single().sourceId, "after cancelling at command $step")
            assertEveryFrameOnItsBus(sim)
            step++
        }
        assertTrue(steps >= 2, "the request to the second unit takes several commands ($steps tried)")
    }

    @Test
    fun aSettingCancelledAfterItWasWrittenIsNotRemembered() = cancelledAtEveryCommand(pcm, tcm)

    @Test
    fun aBusSwitchCancelledAtAnyCommandLeavesNoRequestOnTheWrongBus() = cancelledAtEveryCommand(pcm, cluster2)

    @Test
    fun theWayBackCancelledAtAnyCommandLeavesNoRequestOnTheWrongBus() = cancelledAtEveryCommand(cluster2, pcm)

    @Test
    fun anAdapterThatCannotReportItsBitRateIsCheckedByListening() = runTest {
        val mute = SimAdapterProfile.OBDLINK_MX.copy(unsupported = setOf("STPBRR"))
        val (link, t) = connect(fiesta(mute))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        // Every time the adapter goes to pins 3/11 it listens again before the request.
        val before = t.commands.size
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        val again = t.commands.drop(before)
        assertTrue(again.indexOf("STMA") in 0 until again.indexOf("22F190"), "commands: $again")
        assertEveryFrameOnItsBus(t)
    }

    @Test
    fun anAdapterThatCannotReportItsPresetDoesNotUseTheSecondBus() = runTest {
        val mute = SimAdapterProfile.OBDLINK_MX.copy(unsupported = setOf("STPR"))
        val (link, t) = connect(fiesta(mute))
        assertFailsWith<LinkException> { link.request(cluster2, vinRead) }
        assertTrue(t.transmissions.none { it.first == SimBus.SECOND_CAN }, "transmissions: ${t.transmissions}")
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        assertEveryFrameOnItsBus(t)
    }

    @Test
    fun aBitRateThatSurvivesThePresetChangeIsPutRightBeforeAnythingIsSent() = runTest {
        val sticky = SimAdapterProfile.OBDLINK_MX.copy(bitRateSticks = true)
        val (link, t) = connect(fiesta(sticky))
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        // Back on pins 6/14 the adapter would still run at 125 kbit/s on a 500 kbit/s bus.
        assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        assertEquals(0x728, link.request(cluster2, vinRead).single().sourceId)
        assertEquals(0x7E8, link.request(pcm, vinRead).single().sourceId)
        link.close()
        assertEquals(SimBus.HS_CAN, t.adapterBus)
        assertEveryFrameOnItsBus(t)
    }

    @Test
    fun aSilentSecondBusIsStillNeverTransmittedOnWhenTheRateCannotBeReported() = runTest {
        val mute = SimAdapterProfile.OBDLINK_MX.copy(unsupported = setOf("STPBRR"))
        val (link, t) = connect(ToyotaFordScenarios.fordFocus(mute))
        assertFailsWith<BusUnavailableException> { link.request(cluster2, vinRead) }
        assertTrue(t.transmissions.none { it.first == SimBus.SECOND_CAN })
    }
}
