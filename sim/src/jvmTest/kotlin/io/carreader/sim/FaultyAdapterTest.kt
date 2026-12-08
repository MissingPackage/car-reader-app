package io.carreader.sim

import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The driver against a link that misbehaves (review finding M10): answers split into small late pieces, a prompt
 * that never arrives, an answer cut short, a corrupted character. What is asserted is not how the driver recovers
 * but what it may never do: hand a request an answer that is not its own, or a shortened or altered value.
 */
class FaultyAdapterTest {
    private val engine = EcuAddress(0x7E0, 0x7E8)
    private val partNumber = "22 F1 87".hexToBytes()
    private val vinRead = "22 F1 90".hexToBytes()

    private fun passat() = Scenarios.passatB8().also { it.vehicle.engineRunning = false }

    private suspend fun reference(): Triple<String, String, String> {
        val link = ElmLink(SimTransport(passat())).also { it.initialize() }
        return Triple(obdVin(link), link.request(engine, partNumber).single().payload.toHex(), link.request(engine, vinRead).single().payload.toHex())
    }

    /** The OBD-II VIN answer (service 09 PID 02, a multi-frame answer to a functional request) of the engine. */
    private suspend fun obdVin(link: ElmLink): String =
        link.request(EcuAddress.OBD_FUNCTIONAL, "09 02".hexToBytes()).single { it.sourceId == 0x7E8 }.payload.toHex()

    private val faultMemory = "19 02 FF".hexToBytes()

    /** Every answer the link gives to [payload] is that request's own (positive echo), or there is none. */
    private suspend fun ownAnswerOrNone(link: ElmLink, payload: ByteArray, expected: String): Boolean {
        val answers = try {
            link.request(engine, payload)
        } catch (e: LinkException) {
            return false
        }
        if (answers.isEmpty()) return false
        assertEquals(listOf(expected), answers.map { it.payload.toHex() }, "an answer that is not this request's own")
        return true
    }

    @Test
    fun answersInSmallLatePiecesAreTheSameAnswers() = runTest {
        val (vin, part, vinByUds) = reference()
        val faults = ElmLink(SimTransport(passat())).also { it.initialize() }.request(engine, faultMemory).single().payload.toHex()
        for ((size, pause) in listOf(1 to 2L, 3 to 15L, 7 to 40L, 20 to 90L)) {
            val link = ElmLink(FaultyTransport(SimTransport(passat()), chunkSize = size, chunkDelayMs = pause)).also { it.initialize() }
            assertEquals(vin, obdVin(link), "pieces of $size bytes every $pause ms")
            assertEquals(part, link.request(engine, partNumber).single().payload.toHex())
            assertEquals(vinByUds, link.request(engine, vinRead).single().payload.toHex())
            assertEquals(faults, link.request(engine, faultMemory).single().payload.toHex())
        }
    }

    @Test
    fun lostPromptNeverGivesTheNextRequestAnOldAnswer() = runTest {
        val (_, part, vinByUds) = reference()
        for (command in listOf("22F187", "ATSH", "ATCRA")) {
            val faulty = FaultyTransport(SimTransport(passat()))
            val link = ElmLink(faulty).also { it.initialize() }
            faulty.dropPromptOnce(command)
            // The request hit by the fault may fail; whatever it returns must be its own answer.
            ownAnswerOrNone(link, partNumber, part)
            // The one after it must not be served the output left over from the first.
            var answered = false
            repeat(3) { if (!answered) answered = ownAnswerOrNone(link, vinRead, vinByUds) }
            assertTrue(answered, "the link did not recover after a lost prompt on $command")
            assertEquals(1, faulty.applied, "no command starting with $command was sent: the test injected nothing")
        }
    }

    @Test
    fun lostPromptWhileTheProtocolIsChosenIsNotAHalfInitializedLink() = runTest {
        var tested = 0
        for (command in listOf("ATSP", "ATTP", "0100", "ATDPN", "ATH1")) {
            val faulty = FaultyTransport(SimTransport(passat()))
            faulty.dropPromptOnce(command)
            val link = ElmLink(faulty)
            val initialized = try {
                link.initialize()
                true
            } catch (e: LinkException) {
                false
            }
            if (faulty.applied == 0) continue // this driver does not send that command during setup
            tested++
            if (!initialized) link.initialize() // a second attempt on the same connection must work
            val (_, part, _) = reference()
            assertEquals(part, link.request(engine, partNumber).single().payload.toHex(), "after a lost prompt on $command")
        }
        assertTrue(tested >= 3, "only $tested of the setup commands were hit: the test no longer injects what it says")
    }

    @Test
    fun answerCutShortIsNeverAShorterValue() = runTest {
        val (_, part, vinByUds) = reference()
        // The VIN answer is a multi-frame one: cut inside the first frame, between frames and inside the last.
        for (keep in listOf(4, 12, 25, 40, 55)) {
            val faulty = FaultyTransport(SimTransport(passat()))
            val link = ElmLink(faulty).also { it.initialize() }
            faulty.truncateOnce("22F190", keep)
            ownAnswerOrNone(link, vinRead, vinByUds)
            assertEquals(1, faulty.applied)
            var answered = false
            repeat(3) { if (!answered) answered = ownAnswerOrNone(link, partNumber, part) }
            assertTrue(answered, "the link did not recover after an answer cut at $keep characters")
            assertTrue(ownAnswerOrNone(link, vinRead, vinByUds))
        }
    }

    @Test
    fun corruptedCharacterIsNeverAnAlteredValue() = runTest {
        val (_, part, vinByUds) = reference()
        for (at in listOf(1, 5, 9, 14, 22, 31)) {
            val faulty = FaultyTransport(SimTransport(passat()))
            val link = ElmLink(faulty).also { it.initialize() }
            faulty.garbleOnce("22F190", at)
            ownAnswerOrNone(link, vinRead, vinByUds)
            assertEquals(1, faulty.applied)
            var answered = false
            repeat(3) { if (!answered) answered = ownAnswerOrNone(link, partNumber, part) }
            assertTrue(answered, "the link did not recover after a corrupted character at $at")
        }
    }
}
