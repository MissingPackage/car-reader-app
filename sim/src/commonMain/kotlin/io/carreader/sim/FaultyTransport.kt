package io.carreader.sim

import io.carreader.core.transport.Transport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * A link that misbehaves the way real ones do, around any [Transport] (usually [SimTransport]). It changes only
 * how the adapter's output reaches the driver, never what the adapter does:
 *
 * - [chunkSize] and [chunkDelayMs]: output arrives in pieces of that many bytes, each after that pause, as over
 *   Bluetooth where a reply is split across packets. A pause as long as the driver's read timeout is a timeout.
 * - [truncateOnce]: the answer to the next matching command is cut after some characters, and with it the prompt.
 * - [dropPromptOnce]: the answer to the next matching command arrives whole, without its prompt.
 * - [garbleOnce]: one character of the answer to the next matching command is replaced by a non-hex character.
 *
 * - [onCommand]: called after each whole command was written, with its number (from 1) and text. A test cancels
 *   the request there, so the adapter has the command and the driver never reads the answer.
 *
 * A command is matched by its text without spaces ("ATSP", "0902", "22F190").
 */
class FaultyTransport(
    private val inner: Transport,
    private val chunkSize: Int = Int.MAX_VALUE,
    private val chunkDelayMs: Long = 0,
) : Transport {
    private sealed interface Fault {
        val prefix: String
    }
    private data class Truncate(override val prefix: String, val keep: Int) : Fault
    private data class DropPrompt(override val prefix: String) : Fault
    private data class Garble(override val prefix: String, val at: Int) : Fault

    private val faults = ArrayList<Fault>()
    private var armed: Fault? = null
    private val typed = StringBuilder()
    private var pending = ByteArray(0)

    var onCommand: ((number: Int, command: String) -> Unit)? = null
    /** Whole commands written so far. */
    var commands = 0
        private set

    /** How many faults were actually applied: a test that injected one checks it happened. */
    var applied = 0
        private set

    fun truncateOnce(prefix: String, keep: Int) { faults += Truncate(norm(prefix), keep) }

    fun dropPromptOnce(prefix: String) { faults += DropPrompt(norm(prefix)) }

    fun garbleOnce(prefix: String, at: Int) { faults += Garble(norm(prefix), at) }

    override val description: String get() = inner.description
    override val isSimulated: Boolean get() = inner.isSimulated

    override suspend fun connect() = inner.connect()

    override suspend fun close() = inner.close()

    override suspend fun write(data: ByteArray) {
        for (b in data) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c == '\r') {
                val command = norm(typed.toString())
                typed.clear()
                val fault = faults.firstOrNull { command.startsWith(it.prefix) }
                if (fault != null) {
                    faults.remove(fault)
                    armed = fault
                }
            } else {
                typed.append(c)
            }
        }
        inner.write(data)
        if (data.isNotEmpty() && data.last() == '\r'.code.toByte()) {
            commands++
            onCommand?.invoke(commands, norm(data.decodeToString()))
        }
    }

    override suspend fun read(timeoutMs: Long): ByteArray {
        // A real link suspends in every read: a cancelled request ends here, not at the simulator's next pause.
        currentCoroutineContext().ensureActive()
        if (pending.isEmpty()) {
            var data = inner.read(timeoutMs)
            if (data.isEmpty()) return data
            // The simulator hands a whole answer over at once, so the armed fault applies to this read.
            armed?.let { fault ->
                data = spoil(data, fault)
                armed = null
                applied++
            }
            pending = data
            if (pending.isEmpty()) return pending
        }
        if (chunkDelayMs > 0) {
            if (chunkDelayMs >= timeoutMs) {
                delay(timeoutMs)
                return ByteArray(0)
            }
            delay(chunkDelayMs)
        }
        val n = minOf(chunkSize, pending.size)
        val out = pending.copyOfRange(0, n)
        pending = pending.copyOfRange(n, pending.size)
        return out
    }

    private fun spoil(data: ByteArray, fault: Fault): ByteArray = when (fault) {
        is Truncate -> data.copyOfRange(0, minOf(fault.keep, data.size))
        is DropPrompt -> data.filter { it != '>'.code.toByte() }.toByteArray()
        is Garble -> data.copyOf().also { if (fault.at < it.size) it[fault.at] = '~'.code.toByte() }
    }

    private fun norm(text: String) = text.filterNot { it == ' ' }.uppercase()
}
