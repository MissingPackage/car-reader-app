package io.carreader.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MessagesTest {
    private object Sample : MessageSet() {
        val LOST = message("lost", "Connection lost: {0}")
        val FAILED = message("bt_failed", "Bluetooth connection to {0} failed ({1})")
        val SWAPPED = message("swapped", "{1} units, found {0}")
        val PLAIN = message("plain", "Not connected")
    }

    private val catalog = MessageCatalog(listOf(Sample))

    @Test
    fun textAndParseComeFromTheSameDefinition() {
        assertEquals("Connection lost: timeout", Sample.LOST.text("timeout"))
        assertEquals(listOf("timeout"), Sample.LOST.parse("Connection lost: timeout"))
        assertEquals(listOf("OBDII", "secure: failed; insecure: failed (2)"), Sample.FAILED.parse(Sample.FAILED.text("OBDII", "secure: failed; insecure: failed (2)")))
        // Values come back by their index, not by their position in the English sentence.
        assertEquals(listOf("3", "KWP2000"), Sample.SWAPPED.parse(Sample.SWAPPED.text(3, "KWP2000")))
        assertEquals(emptyList(), Sample.PLAIN.parse("Not connected"))
        assertNull(Sample.PLAIN.parse("Not connected."))
        assertNull(Sample.LOST.parse("Connection lost"))
        assertEquals(listOf(""), Sample.LOST.parse("Connection lost: "))
        assertFailsWith<IllegalArgumentException> { Sample.LOST.text() }
    }

    @Test
    fun aValueThatContainsTheTextAfterItIsCutThere() {
        // The known limit of parse: a value that is not the last and holds the fixed text that follows it. The
        // message is still recognized and the whole text is kept, but the split between the values is wrong. This
        // is why messages put free text last.
        val text = Sample.FAILED.text("an adapter that failed (once)", "timeout")
        assertEquals("bt_failed", catalog.parse(text)?.code)
        assertEquals(listOf("an adapter that", "once) failed (timeout"), Sample.FAILED.parse(text))
        // Short values before the free text are safe, whatever the free text holds.
        val safe = Sample.FAILED.text("OBDII", "it failed (twice) and failed (again)")
        assertEquals(listOf("OBDII", "it failed (twice) and failed (again)"), Sample.FAILED.parse(safe))
    }

    @Test
    fun catalogFindsTheMessageAndItsValues() {
        assertEquals(ParsedMessage(Sample.PLAIN, emptyList()), catalog.parse("Not connected"))
        assertEquals("lost", catalog.parse("Connection lost: Not connected")?.code)
        assertEquals(listOf("Not connected"), catalog.parse("Connection lost: Not connected")?.args)
        assertNull(catalog.parse("Something nobody declared"))
        assertEquals(Sample.FAILED, catalog.byCode("bt_failed"))
    }

    @Test
    fun theMostSpecificMessageWins() {
        val set = object : MessageSet() {
            val loose = message("loose", "{0} failed: {1}")
            val tight = message("tight", "Probe failed: {0}")
        }
        val both = MessageCatalog(listOf(set))
        assertEquals("tight", both.parse("Probe failed: timeout")?.code)
        assertEquals("loose", both.parse("Scan failed: timeout")?.code)
    }

    @Test
    fun clashesAreRefused() {
        class One(code: String, text: String) : MessageSet() { init { message(code, text) } }
        // The same message declared by two modules is one message.
        assertEquals(1, MessageCatalog(listOf(One("unit_engine", "Engine"), One("unit_engine", "Engine"))).templates.size)
        assertFailsWith<IllegalArgumentException> { MessageCatalog(listOf(One("unit_engine", "Engine"), One("unit_engine", "Motor"))) }
        assertFailsWith<IllegalArgumentException> { MessageCatalog(listOf(One("unit_engine", "Engine"), One("unit_motor", "Engine"))) }
        assertFailsWith<IllegalArgumentException> { MessageCatalog(listOf(One("a", "Read failed: {0}"), One("b", "Read failed: {0}"))) }
        assertFailsWith<IllegalArgumentException> { One("Bad-Code", "Text") }
        assertFailsWith<IllegalArgumentException> { One("gap", "Value {1} only") }
        assertFailsWith<IllegalArgumentException> { One("bare", "{0}") }
    }
}
