package io.carreader.sim

import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A unit that answers "response pending" and delivers its answer later, by itself, through an adapter that has
 * stopped listening by then: the driver must wait for the answer the way a tester should, by listening, and must
 * not repeat the request to a unit that is still working on it.
 */
class PendingAnswerTest {
    private val gateway = EcuAddress(0x710, 0x77A)
    private val faultMemory = "19 02 FF" // short answer: one frame
    private val partNumber = "22 F1 87" // long answer: several frames

    private suspend fun connect(adapter: SimAdapterProfile, setup: UdsEcu.() -> Unit): Triple<ElmLink, SimTransport, UdsEcu> {
        val scenario = Scenarios.passatB8(adapter = adapter)
        val ecu = scenario.behavior<UdsEcu>(0x710)!!.apply(setup)
        val t = SimTransport(scenario)
        val link = ElmLink(t)
        link.initialize()
        return Triple(link, t, ecu)
    }

    private fun SimTransport.sent(hex: String) = commands.count { it == hex.replace(" ", "") }

    @Test
    fun aShortLateAnswerIsHeardAndTheRequestIsNotRepeated() = runTest {
        val (link, t, ecu) = connect(SimAdapterProfile.CLONE_V15) { deferredAnswers = 1 }
        val r = link.request(gateway, faultMemory.hexToBytes()).single()
        assertEquals("59 02 FF C1 21 00 28", r.payload.toHex())
        assertEquals(1, t.sent(faultMemory))
        assertEquals(0, ecu.busyAnswers)
        assertTrue("ATMA" in t.commands)
        // The next request works as usual.
        assertEquals("59 02 FF C1 21 00 28", link.request(gateway, faultMemory.hexToBytes()).single().payload.toHex())
    }

    @Test
    fun theDriverKeepsListeningWhileTheUnitSaysItIsStillBusy() = runTest {
        val (link, t, ecu) = connect(SimAdapterProfile.CLONE_V15) { deferredAnswers = 1; latePendingNotices = 3 }
        val r = link.request(gateway, faultMemory.hexToBytes()).single()
        assertEquals("59 02 FF C1 21 00 28", r.payload.toHex())
        assertEquals(1, t.sent(faultMemory))
        assertEquals(0, ecu.busyAnswers)
        assertEquals(4, t.commands.count { it == "ATMA" })
    }

    @Test
    fun aLongLateAnswerIsFetchedOnceTheUnitIsReady() = runTest {
        val (link, t, ecu) = connect(SimAdapterProfile.CLONE_V15) { deferredAnswers = 1 }
        val direct = Scenarios.passatB8().let { s -> ElmLink(SimTransport(s)).also { it.initialize() } }
            .request(gateway, partNumber.hexToBytes()).single().payload.toHex()
        val r = link.request(gateway, partNumber.hexToBytes()).single()
        assertEquals(direct, r.payload.toHex())
        // Asked once more, after the first frame showed the unit had finished: it was never told to hurry.
        assertEquals(2, t.sent(partNumber))
        assertEquals(0, ecu.busyAnswers)
        // Listening may have changed the adapter's filter and header: both are set again before the second request.
        val afterListening = t.commands.drop(t.commands.lastIndexOf("ATMA") + 1)
        val second = afterListening.indexOf(partNumber.replace(" ", ""))
        assertTrue(afterListening.indexOfFirst { it.startsWith("ATSH") } in 0 until second, "commands: $afterListening")
        assertTrue(afterListening.indexOfFirst { it.startsWith("ATCRA") || it == "ATAR" } in 0 until second, "commands: $afterListening")
    }

    @Test
    fun anAdapterThatCannotListenAsksAgainAndWaitsOutABusyUnit() = runTest {
        val deaf = SimAdapterProfile.CLONE_V15.copy(unsupported = SimAdapterProfile.CLONE_V15.unsupported + "ATMA")
        val (link, t, ecu) = connect(deaf) { deferredAnswers = 1; busyBeforeDone = 2 }
        val r = link.request(gateway, faultMemory.hexToBytes()).single()
        assertEquals("59 02 FF C1 21 00 28", r.payload.toHex())
        assertEquals(2, ecu.busyAnswers)
        assertEquals(4, t.sent(faultMemory)) // the request, two "busy" answers waited out, the answer
    }

    @Test
    fun aUnitThatNeverFinishesFailsTheRequestInsteadOfBeingAskedForever() = runTest {
        val deaf = SimAdapterProfile.CLONE_V15.copy(unsupported = SimAdapterProfile.CLONE_V15.unsupported + "ATMA")
        val (link, t, _) = connect(deaf) { deferredAnswers = 1; busyBeforeDone = 50 }
        val e = assertFailsWith<LinkException> { link.request(gateway, faultMemory.hexToBytes()) }
        assertTrue("still busy" in e.message!!, e.message)
        assertEquals(1 + ElmLink.MAX_PENDING_REASKS, t.sent(faultMemory))
    }

    @Test
    fun anAdapterThatWaitsForPendingAnswersNeedsNoneOfThis() = runTest {
        val (link, t, ecu) = connect(SimAdapterProfile.OBDLINK_MX) { deferredAnswers = 1; latePendingNotices = 2 }
        val r = link.request(gateway, faultMemory.hexToBytes()).single()
        assertEquals("59 02 FF C1 21 00 28", r.payload.toHex())
        assertEquals(1, t.sent(faultMemory))
        assertEquals(0, ecu.busyAnswers)
        assertTrue("STMA" !in t.commands.drop(t.commands.lastIndexOf("1902FF")))
    }

    @Test
    fun aClearIsNeverRepeatedAndItsLateResultIsReportedAsUnknown() = runTest {
        val (link, t, _) = connect(SimAdapterProfile.CLONE_V15) { deferredAnswers = 1 }
        val e = assertFailsWith<LinkException> { link.request(gateway, "14 FF FF FF".hexToBytes()) }
        assertTrue("result is unknown" in e.message!!, e.message)
        assertEquals(1, t.sent("14 FF FF FF"))
        assertTrue("ATMA" !in t.commands)
    }

    @Test
    fun acknowledgingIsSwitchedOffAgainAfterListening() = runTest {
        val (link, t, _) = connect(SimAdapterProfile.OBDLINK_MX.copy(waitsForPending = false)) { deferredAnswers = 1 }
        link.request(gateway, faultMemory.hexToBytes())
        val modes = t.commands.filter { it.startsWith("STCMM") }
        assertEquals("STCMM1", modes[modes.size - 2])
        assertEquals("STCMM0", modes.last())
    }

    @Test
    fun aLongAnswerCutByAdaptiveTimingIsReadAgainWithItOff() = runTest {
        val hasty = SimAdapterProfile.CLONE_V21.copy(adaptiveTimingKeepsFrames = 2)
        val (link, t, _) = connect(hasty) {}
        val direct = Scenarios.passatB8().let { s -> ElmLink(SimTransport(s)).also { it.initialize() } }
            .request(gateway, partNumber.hexToBytes()).single().payload.toHex()
        assertEquals(direct, link.request(gateway, partNumber.hexToBytes()).single().payload.toHex())
        assertEquals(2, t.sent(partNumber))
        assertTrue("ATAT0" in t.commands)
        // Adaptive timing comes back for the requests that follow.
        link.request(gateway, faultMemory.hexToBytes())
        assertEquals("ATAT1", t.commands.last { it.startsWith("ATAT") })
        // A request that changes the unit is not sent twice.
        val scenario = Scenarios.passatB8(adapter = hasty)
        val writer = ElmLink(SimTransport(scenario)).also { it.initialize() }
        assertFailsWith<LinkException> { writer.request(gateway, ("2E F1 87 " + "41 ".repeat(20)).trim().hexToBytes()) }.let { _ -> }
    }
}
