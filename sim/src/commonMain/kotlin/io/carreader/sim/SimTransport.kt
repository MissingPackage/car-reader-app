package io.carreader.sim

import io.carreader.core.link.BusProtocol
import io.carreader.core.transport.Transport
import io.carreader.core.transport.TransportException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An in-process ELM327 v2.x / STN adapter (per [SimScenario.adapter]) plugged into a simulated car.
 *
 * It interprets AT/ST commands and OBD requests and prints what a real adapter prints, byte for byte:
 * echo (until `ATE0`), CR line ends (CR LF with `ATL1`), spaces (`ATS0/1`), headers (`ATH0/1`), the
 * `SEARCHING...` line on the first request after `ATSP0`, `NO DATA`, `?`, and the `>` prompt.
 *
 * CAN: requests are routed by the current header (`ATSH`, plus `ATCP` on 29-bit buses): the functional id
 * (0x7DF / 18DB33F1) reaches every ECU with [SimEcu.answersObdFunctional] (negative answers suppressed),
 * a physical id reaches the ECU listening on it. Long answers are segmented into ISO-TP frames; answers
 * from several ECUs are interleaved frame by frame. Like a real ECU, a multi-frame answer stops after the
 * first frame when the adapter's flow control does not reach the ECU: automatic flow control (`ATFCSM0`)
 * only serves responders 0x7E8-0x7EF; outside that range `ATFCSM1` with `ATFCSH <ECU request id>` is
 * required. `ATCRA` filters what is printed.
 *
 * Buses: ECUs on [SimBus.SECOND_CAN] answer only after `STP 53` (adapters with [SimAdapterProfile.msCan]) and
 * only at the bit rate of that bus ([SimScenario.secondBusBitRate], set with `STPBR`, read with `STPBRR`); `STP 33`-
 * `36`, `ATSP` or `ATTP` go back to pins 6/14, where 11-bit and 29-bit presets of the same bit rate both work (one
 * bus carries both identifier lengths). `STPR` reports the preset. `STMA` / `ATMA` print the unasked traffic of the
 * bus ([SimScenario.backgroundTraffic]) and no prompt until any character arrives (`STOPPED`); a listener at the
 * wrong bit rate hears nothing. [wrongRateTransmissions] and [idCollisions] count what a real bus would suffer.
 *
 * Faults a test can inject: [swallowReplyOnce] (the command runs but its answer is lost), [rejectOnce].
 *
 * Addressing: ISO 15765-2 extended addressing
 * follows the ELM327 datasheet (`ATCEA tt`, `ATCER rr`, flow control data starting with the address byte) and the
 * OBDLink FRPM (`STCAF 1,tt` answers to F1, `STCAF 2,tt` with the same byte both ways, automatic flow control on
 * the response id - 8). An ECU with an extended address ignores frames without it, and its frames start with
 * [SimEcu.responseExtendedAddress]; the adapter prints only the frames whose first byte is the one it expects.
 *
 * Serial buses (ISO 9141-2, ISO 14230-4, J1850): every OBD ECU answers; one line per message with a 3-byte
 * header and a checksum (sum of bytes, also used for J1850 where real buses use a CRC).
 *
 * Common code only (runs on Android in demo mode). [read] waits (coroutine delay) only when nothing is
 * pending.
 */
class SimTransport(val scenario: SimScenario) : Transport {
    override val description: String = "Simulator: ${scenario.name}"
    override val isSimulated: Boolean get() = true

    private val lock = Mutex()
    private val output = StringBuilder()
    private val input = StringBuilder()
    private var open = false

    private val received = ArrayList<String>()

    /** Every command the adapter received (spaces removed, upper case), for tests. */
    val commands: List<String> get() = received.toList()

    // Adapter settings (ATZ defaults).
    private var echo = true
    private var linefeeds = false
    private var spaces = true
    private var headers = false
    private var autoProtocol = true
    private var selected: BusProtocol? = null
    private var active: BusProtocol? = null
    private var busInitDone = false
    private var header11 = 0x7DF
    private var header24 = 0xDB33F1
    private var priority = 0x18
    private var receiveFilter: Int? = null
    private var fcHeader: Int? = null
    private var fcData: ByteArray? = null
    private var fcMode = 0
    private var timeout = 0x32
    private var lastCommand = ""
    private var bus = SimBus.HS_CAN
    /** Bit rate set for pins 3/11 (`STP 53` starts at 125 kbit/s, `STPBR` changes it). */
    private var secondRate = SimScenario.MS_CAN_BIT_RATE
    /** `STCMM`: 0 receive only (default), 1 normal node (acknowledges), 2 receive all. */
    private var monitorMode = 0
    private var adaptiveTiming = true
    private var monitoring = false
    private val swallow = ArrayList<String>()
    private val reject = ArrayList<String>()

    /** Requests transmitted on pins 3/11 at a bit rate the bus does not run at (or with no bus there). */
    var wrongRateTransmissions = 0
        private set
    /** Monitoring as an acknowledging node at a wrong bit rate: error frames on the bus. */
    var wrongRateAcknowledges = 0
        private set
    /** Requests sent with an identifier that a unit on that bus broadcasts by itself. */
    var idCollisions = 0
        private set
    /** Every request frame sent to the car: bus and identifier, in order. */
    val transmissions = ArrayList<Pair<SimBus, Int>>()
    /** Requests that drove the automatic protocol search with a control unit's header instead of the OBD-II one. */
    var searchesWithUnitHeader = 0
        private set
    /** A bit rate set with `STPBR` on pins 6/14, or left there by an adapter whose rate survives a preset change. */
    private var hsRate: Int? = null

    /**
     * A power dip: the adapter restarts by itself, forgets every setting (functional header, default bus, echo
     * on) and prints its start-up banner unasked.
     */
    suspend fun restart() {
        lock.withLock {
            reset()
            input.clear()
            output.append(eol).append(eol).append(scenario.adapter.ati).append(eol).append(eol).append('>')
        }
    }

    /** The next command starting with [prefix] is executed, but its answer and prompt never arrive. */
    fun swallowReplyOnce(prefix: String) { swallow += prefix }

    /** The next command starting with [prefix] is answered `?` and not executed. */
    fun rejectOnce(prefix: String) { reject += prefix }

    /** The bus the adapter is on and, on pins 3/11, its bit rate: what a later user of the adapter would find. */
    val adapterBus: SimBus get() = bus
    val adapterSecondRate: Int get() = secondRate
    val adapterPreset: String get() = presetNumber()
    /** The protocol preset selected on pins 6/14. */
    val adapterProtocol: BusProtocol? get() = active ?: selected
    /** ELM327 `ATCEA tt` target byte, null when off. */
    private var ceaTarget: Int? = null
    /** ELM327 `ATCER`: the first byte expected in received frames under extended addressing. */
    private var cerReceive = TESTER
    /** STN `STCAF` format (0 normal, 1 extended, 2 mixed) and its target byte. */
    private var cafFormat = 0
    private var cafTarget = 0

    override suspend fun connect() {
        lock.withLock { open = true }
    }

    override suspend fun close() {
        lock.withLock {
            open = false
            output.clear()
            searchTail.clear()
            input.clear()
        }
    }

    override suspend fun write(data: ByteArray) {
        lock.withLock {
            if (!open) throw TransportException("Simulator not connected")
            for (b in data) {
                if (monitoring) {
                    // Any character stops monitoring; it is discarded.
                    monitoring = false
                    output.append("STOPPED").append(eol).append(eol).append('>')
                    continue
                }
                when (val c = (b.toInt() and 0xFF).toChar()) {
                    '\r' -> { process(input.toString()); input.clear() }
                    '\n', '\u0000' -> Unit
                    else -> input.append(c)
                }
            }
        }
    }

    override suspend fun read(timeoutMs: Long): ByteArray {
        val searchWait = lock.withLock {
            if (!open) throw TransportException("Simulator not connected")
            if (output.isEmpty() && searchTail.isNotEmpty()) minOf(searchTailMs, timeoutMs).also { searchTailMs -= it } else -1L
        }
        if (searchWait >= 0) {
            // The rest of a reply that follows a protocol search: printed when the search ends.
            delay(searchWait)
            lock.withLock {
                if (searchTailMs > 0) return ByteArray(0)
                val out = searchTail.toString().encodeToByteArray()
                searchTail.clear()
                return out
            }
        }
        val hold = lock.withLock {
            if (!open) throw TransportException("Simulator not connected")
            when {
                output.isEmpty() -> -1L
                heldMs <= 0 -> 0L
                // A reply the adapter holds back ([SimAdapterProfile.heldReplyLatencyMs]): the reader waits.
                else -> minOf(heldMs, timeoutMs).also { heldMs -= it }
            }
        }
        if (hold < 0) {
            delay(timeoutMs)
            return ByteArray(0)
        }
        if (hold > 0) delay(hold)
        lock.withLock {
            if (heldMs > 0 || output.isEmpty()) return ByteArray(0)
            val out = output.toString().encodeToByteArray()
            output.clear()
            return out
        }
    }

    // --- command interpreter -----------------------------------------------------------------------

    private val eol get() = if (linefeeds) "\r\n" else "\r"

    private fun process(raw: String) {
        var cmd = raw.filter { !it.isWhitespace() }.uppercase()
        if (cmd.isEmpty()) cmd = lastCommand else lastCommand = cmd
        if (echo) output.append(raw).append(eol)
        if (cmd.isEmpty()) {
            output.append(">")
            return
        }
        received += cmd
        reject.firstOrNull { cmd.startsWith(it) }?.let {
            reject.remove(it)
            output.append("?").append(eol).append(eol).append('>')
            return
        }
        val lost = swallow.firstOrNull { cmd.startsWith(it) }
        val before = output.length
        val lines = execute(cmd)
        if (lost != null) {
            swallow.remove(lost)
            output.setLength(before)
            monitoring = false
            return
        }
        for (l in lines) output.append(l).append(eol)
        if (!monitoring) output.append(eol).append('>')
        val latency = scenario.adapter.heldReplyLatencyMs
        if (latency != null && !cmd.startsWith("AT") && !cmd.startsWith("ST") && isHex(cmd)) heldMs = timeout * 4L + latency
        if (searchHoldMs > 0) {
            // `SEARCHING...` comes at once, the rest when the search has ended.
            val marker = "SEARCHING...$eol"
            val at = output.indexOf(marker, before)
            if (at >= 0) {
                val end = at + marker.length
                searchTail.append(output.substring(end))
                output.setLength(end)
                searchTailMs = searchHoldMs
            }
            searchHoldMs = 0
        }
    }

    /** What the adapter prints when the running protocol search ends, and in how many ms. */
    private val searchTail = StringBuilder()
    private var searchTailMs = 0L

    /** Time the automatic search of the last request took ([SimAdapterProfile.failedSearchMs], [SimAdapterProfile.searchMs]). */
    private var searchHoldMs = 0L

    /** Automatic protocol searches run so far, and how many found no bus. */
    var searches = 0
        private set
    var failedSearches = 0
        private set

    /** What is left of the hold on the current reply, in ms ([SimAdapterProfile.heldReplyLatencyMs]). */
    private var heldMs = 0L

    private fun execute(cmd: String): List<String> {
        if (scenario.adapter.unsupported.any { cmd.startsWith(it) }) return listOf("?")
        return when {
            cmd.startsWith("AT") -> at(cmd.substring(2))
            cmd.startsWith("ST") -> st(cmd)
            else -> request(cmd)
        }
    }

    private fun reset() {
        echo = true; linefeeds = false; spaces = true; headers = false
        autoProtocol = true; selected = null; active = null; busInitDone = false
        header11 = 0x7DF; header24 = 0xDB33F1; priority = 0x18
        receiveFilter = null; fcHeader = null; fcData = null; fcMode = 0; timeout = 0x32
        bus = SimBus.HS_CAN; ceaTarget = null; cerReceive = TESTER; cafFormat = 0; cafTarget = 0
        secondRate = SimScenario.MS_CAN_BIT_RATE; monitorMode = 0; monitoring = false
        adaptiveTiming = true; hsRate = null
    }

    private fun at(c: String): List<String> {
        val ok = listOf("OK")
        val flag = Regex("^(E|L|S|H|M|D|R|CAF|AT|AL|NL|V|CFC|JS|JE)([0-2])$").find(c)
        if (flag != null) {
            val on = flag.groupValues[2] != "0"
            when (flag.groupValues[1]) {
                "AT" -> adaptiveTiming = on
                "E" -> echo = on
                "L" -> linefeeds = on
                "S" -> spaces = on
                "H" -> headers = on
            }
            return ok
        }
        return when {
            c == "Z" || c == "WS" -> { reset(); listOf("", scenario.adapter.ati) }
            c == "D" -> {
                headers = false; spaces = true; receiveFilter = null; fcMode = 0; timeout = 0x32
                ceaTarget = null; cerReceive = TESTER
                ok
            }
            c == "CEA" -> { ceaTarget = null; ok }
            c.startsWith("CEA") -> hexArg(c, 3, listOf(2))?.let { ceaTarget = it; ok } ?: listOf("?")
            c.startsWith("CER") -> hexArg(c, 3, listOf(2))?.let { cerReceive = it; ok } ?: listOf("?")
            c == "I" -> listOf(scenario.adapter.ati)
            c == "@1" -> listOf(scenario.adapter.at1 ?: "?")
            c == "RV" -> listOf(formatVolts())
            c == "DPN" -> listOf(dpn())
            c == "DP" -> listOf(dp())
            c == "PC" -> ok
            c == "MA" -> monitor()
            c == "AR" -> { receiveFilter = null; ok }
            c == "CRA" -> { receiveFilter = null; ok }
            c.startsWith("CRA") -> hexArg(c, 3, listOf(3, 8))?.let { receiveFilter = it; ok } ?: listOf("?")
            c.startsWith("SPA") || c.startsWith("TPA") -> setProtocol(c.substring(3), auto = true)
            c.startsWith("SP") || c.startsWith("TP") -> setProtocol(c.substring(2), auto = false)
            c.startsWith("SH") -> setHeader(c.substring(2))
            c.startsWith("CP") -> hexArg(c, 2, listOf(2))?.let { priority = it and 0x1F; ok } ?: listOf("?")
            c.startsWith("FCSH") -> hexArg(c, 4, listOf(3, 6, 8))?.let { v ->
                fcHeader = if (c.length - 4 == 6) ((priority and 0x1F) shl 24) or v else v
                ok
            } ?: listOf("?")
            c.startsWith("FCSD") -> {
                val arg = c.substring(4)
                if (arg.isEmpty() || arg.length % 2 != 0 || arg.length > 10 || !isHex(arg)) listOf("?")
                else { fcData = parseHexBytes(arg); ok }
            }
            c.startsWith("FCSM") -> when (c.substring(4)) {
                "0" -> { fcMode = 0; ok }
                "1" -> if (fcHeader != null && fcData != null) { fcMode = 1; ok } else listOf("?")
                "2" -> if (fcData != null) { fcMode = 2; ok } else listOf("?")
                else -> listOf("?")
            }
            c.startsWith("ST") -> hexArg(c, 2, listOf(2))?.let { timeout = it; ok } ?: listOf("?")
            c.startsWith("CF") || c.startsWith("CM") || c.startsWith("SR") -> ok
            else -> listOf("?")
        }
    }

    private fun st(cmd: String): List<String> {
        val a = scenario.adapter
        if (a.sti == null) return listOf("?")
        return when {
            cmd == "STI" -> listOf(a.sti)
            cmd == "STDI" -> listOf(a.stdi ?: "?")
            cmd.startsWith("STCAF") -> stCaf(cmd.substring(5))
            cmd == "STPR" -> listOf(presetNumber())
            cmd == "STPBRR" -> listOf(currentBitRate()?.toString() ?: "?")
            // "Set OBD protocol baud rate": of the protocol the adapter is on, whichever pins that is.
            cmd.startsWith("STPBR") -> cmd.substring(5).toIntOrNull()?.takeIf { it > 0 }?.let { rate ->
                if (bus == SimBus.SECOND_CAN) secondRate = rate else hsRate = rate
                listOf("OK")
            } ?: listOf("?")
            cmd.startsWith("STCMM") -> cmd.substring(5).toIntOrNull()?.takeIf { it in 0..2 }?.let { monitorMode = it; listOf("OK") } ?: listOf("?")
            cmd == "STMA" -> monitor()
            cmd.startsWith("STPX") -> stpx(cmd.substring(4))
            cmd.startsWith("STP") && cmd.length == 5 -> stProtocol(cmd.substring(3))
            else -> listOf("?")
        }
    }

    private fun presetNumber(): String = when {
        bus == SimBus.SECOND_CAN -> "53"
        else -> when (active ?: selected) {
            BusProtocol.CAN_11_500 -> "33"
            BusProtocol.CAN_29_500 -> "34"
            BusProtocol.CAN_11_250 -> "35"
            BusProtocol.CAN_29_250 -> "36"
            else -> "?"
        }
    }

    private fun currentBitRate(): Int? = if (bus == SimBus.SECOND_CAN) secondRate else hsRate ?: bitRate(active ?: selected)

    private fun bitRate(p: BusProtocol?): Int? = when (p) {
        BusProtocol.CAN_11_500, BusProtocol.CAN_29_500 -> 500_000
        BusProtocol.CAN_11_250, BusProtocol.CAN_29_250, BusProtocol.J1939 -> 250_000
        else -> null
    }

    /** Whether the adapter's receiver runs at the bit rate of the bus it is switched to. */
    private fun rateMatches(): Boolean = when (bus) {
        SimBus.SECOND_CAN -> scenario.secondBusBitRate == secondRate
        SimBus.HS_CAN -> scenario.protocol.isCan &&
            (hsRate ?: bitRate(active ?: selected ?: scenario.protocol)) == bitRate(scenario.protocol)
    }

    /**
     * `STMA` / `ATMA`: prints the frames the bus carries unasked and stays in monitoring mode (no prompt). At a
     * wrong bit rate a silent listener prints nothing; one that acknowledges (`STCMM 1`) puts error frames on the bus.
     */
    private fun monitor(): List<String> {
        monitoring = true
        if (!scenario.vehicle.ignitionOn) return emptyList()
        if (!rateMatches()) {
            if (monitorMode == 1 && (bus != SimBus.SECOND_CAN || scenario.secondBusBitRate != null)) wrongRateAcknowledges++
            return emptyList()
        }
        val ids = scenario.backgroundTraffic[bus].orEmpty()
        val pad = scenario.canPadding.toByte()
        val traffic = List(MONITOR_ROUNDS) { round ->
            ids.map { id -> formatId(id, id > 0x7FF) + sep() + bytesText(ByteArray(8) { i -> if (i == 0) round.toByte() else pad }) }
        }.flatten()
        // Units that announced an answer with a pending notice send it now. A listener sends no flow control, so
        // of a long answer only the first frame comes; the unit gives up there and is idle again.
        val late = scenario.ecus.filter { it.bus == bus }.flatMap { ecu ->
            ecu.lateAnswers().map { answer ->
                val first = segment(answer, ecu.responseExtendedAddress).first()
                formatId(ecu.responseId, ecu.responseId > 0x7FF) + sep() + bytesText(first)
            }
        }
        return traffic + late
    }

    /** `STCAF 0`, `STCAF 1,tt`, `STCAF 2,tt`. */
    private fun stCaf(arg: String): List<String> {
        val parts = arg.split(',')
        val format = parts[0].toIntOrNull() ?: return listOf("?")
        when {
            format == 0 && parts.size == 1 -> { cafFormat = 0; return listOf("OK") }
            format in 1..2 && parts.size == 2 && parts[1].length == 2 && isHex(parts[1]) -> {
                cafFormat = format
                cafTarget = parts[1].toInt(16)
                return listOf("OK")
            }
            else -> return listOf("?")
        }
    }

    /** `STP 33`-`36` (high-speed CAN presets) and `STP 53` (MS-CAN, 11-bit, 125 kbit/s). */
    private fun stProtocol(arg: String): List<String> {
        val hs = mapOf(
            "33" to BusProtocol.CAN_11_500, "34" to BusProtocol.CAN_29_500,
            "35" to BusProtocol.CAN_11_250, "36" to BusProtocol.CAN_29_250,
        )
        return when {
            arg == "53" && scenario.adapter.msCan -> {
                val kept = if (scenario.adapter.bitRateSticks) (if (bus == SimBus.SECOND_CAN) secondRate else hsRate) else null
                bus = SimBus.SECOND_CAN
                secondRate = kept ?: SimScenario.MS_CAN_BIT_RATE
                listOf("OK")
            }
            arg in hs -> {
                // A preset brings its own bit rate, unless this adapter keeps the one set with STPBR.
                hsRate = if (scenario.adapter.bitRateSticks) (if (bus == SimBus.SECOND_CAN) secondRate else hsRate) else null
                bus = SimBus.HS_CAN
                autoProtocol = false; selected = hs.getValue(arg); active = null; busInitDone = false
                listOf("OK")
            }
            else -> listOf("?")
        }
    }

    /** Target byte and expected response byte of the active extended addressing, null with normal addressing. */
    private fun extendedAddressing(): Pair<Int, Int>? = when {
        cafFormat == 1 -> cafTarget to TESTER
        cafFormat == 2 -> cafTarget to cafTarget
        ceaTarget != null -> ceaTarget!! to cerReceive
        else -> null
    }

    private fun setProtocol(arg: String, auto: Boolean): List<String> {
        if (arg.length != 1) return listOf("?")
        val code = arg[0]
        if (code == '0') {
            autoProtocol = true; selected = null
        } else {
            val p = BusProtocol.fromElmCode(code)
            if (p == BusProtocol.UNKNOWN) return listOf("?")
            autoProtocol = auto; selected = p
        }
        active = null
        busInitDone = false
        bus = SimBus.HS_CAN
        return listOf("OK")
    }

    private fun setHeader(arg: String): List<String> {
        if (!isHex(arg)) return listOf("?")
        when (arg.length) {
            3 -> header11 = arg.toInt(16) and 0x7FF
            6 -> { header24 = arg.toInt(16); header11 = header24 and 0x7FF }
            8 -> { val v = arg.toLong(16).toInt(); priority = (v ushr 24) and 0x1F; header24 = v and 0xFFFFFF }
            else -> return listOf("?")
        }
        return listOf("OK")
    }

    private fun dpn(): String {
        val p = active ?: selected
        val code = p?.elmCode ?: '0'
        return if (autoProtocol) "A$code" else "$code"
    }

    private fun dp(): String {
        val p = active ?: selected ?: return "AUTO"
        return (if (autoProtocol) "AUTO, " else "") + p.label
    }

    private fun formatVolts(): String {
        val v = scenario.vehicle.let { if (it.engineRunning && it.ignitionOn) it.restingBatteryVolts + 1.6 else it.restingBatteryVolts }
        val tenths = kotlin.math.round(v * 10).toInt()
        return "${tenths / 10}.${tenths % 10}V"
    }

    // --- vehicle requests --------------------------------------------------------------------------

    /** Every message sent with `STPX` (segmented when longer than one frame), as hex. */
    val segmentedRequests = ArrayList<String>()

    /** `STPX d:<hex>[, t:.., r:..]`: the data sent with the ATSH header, segmented by the adapter when it is long. */
    private fun stpx(params: String): List<String> {
        val fields = params.split(',').associate { it.substringBefore(':') to it.substringAfter(':', "") }
        val data = fields["D"]?.takeIf { it.isNotEmpty() && isHex(it) && it.length % 2 == 0 } ?: return listOf("?")
        if (fields.keys.any { it !in setOf("D", "T", "R") }) return listOf("?")
        segmentedRequests += data
        return request(data, segmented = true)
    }

    private fun request(cmd: String, segmented: Boolean = false): List<String> {
        if (!isHex(cmd)) return listOf("?")
        var hex = cmd
        var maxResponses = Int.MAX_VALUE
        if (hex.length % 2 == 1) { // trailing response-count digit (ELM327 v1.3+)
            maxResponses = hex.last().digitToInt(16).takeIf { it > 0 } ?: Int.MAX_VALUE
            hex = hex.dropLast(1)
        }
        val payload = parseHexBytes(hex)
        val maxPayload = if (extendedAddressing() != null) 6 else 7
        if (payload.isEmpty() || (payload.size > maxPayload && !segmented)) return listOf("?")

        val prefix = ArrayList<String>()
        val vehicle = scenario.vehicle
        if (bus == SimBus.SECOND_CAN) {
            transmissions += bus to header11
            if (scenario.secondBusBitRate != secondRate) {
                // Nothing acknowledges a frame at the wrong bit rate; on a live bus it is an error frame for every unit.
                wrongRateTransmissions++
                return listOf("CAN ERROR")
            }
            if (!vehicle.ignitionOn) return listOf("NO DATA")
            noteCollision(header11)
            return canExchange(payload, false, maxResponses).ifEmpty { listOf("NO DATA") }
        }
        hsRate?.let { rate ->
            if (scenario.protocol.isCan && rate != bitRate(scenario.protocol)) {
                transmissions += bus to header11
                wrongRateTransmissions++
                return listOf("CAN ERROR")
            }
        }
        if (active == null) {
            if (autoProtocol && selected == null) {
                if (header11 != 0x7DF) searchesWithUnitHeader++
                prefix += "SEARCHING..."
                searches++
                if (!vehicle.ignitionOn) {
                    failedSearches++
                    searchHoldMs = scenario.adapter.failedSearchMs ?: 0L
                    return prefix + "UNABLE TO CONNECT"
                }
                searchHoldMs = scenario.adapter.searchMs ?: 0L
                active = scenario.protocol
            } else {
                val wanted = selected ?: scenario.protocol
                if (!wanted.isCan && !busInitDone) {
                    if (wanted != scenario.protocol || !vehicle.ignitionOn) return listOf("BUS INIT: ...ERROR")
                    prefix += "BUS INIT: ...OK"
                    busInitDone = true
                }
                // One CAN bus carries 11-bit and 29-bit frames: only the bit rate has to match.
                if (wanted.isCan && (bitRate(wanted) != bitRate(scenario.protocol) || !scenario.protocol.isCan || !vehicle.ignitionOn)) {
                    return listOf("CAN ERROR")
                }
                active = wanted
            }
        }
        if (!vehicle.ignitionOn) return prefix + "NO DATA"
        val proto = active!!
        if (proto.isCan) {
            val id = if (proto.extendedId) ((priority and 0x1F) shl 24) or header24 else header11
            transmissions += bus to id
            noteCollision(id)
        }
        val lines = if (proto.isCan) canExchange(payload, proto.extendedId, maxResponses) else serialExchange(payload, proto)
        return prefix + lines.ifEmpty { listOf("NO DATA") }
    }

    private fun noteCollision(id: Int) {
        if (id in scenario.backgroundTraffic[bus].orEmpty()) idCollisions++
    }

    private class Frame(val id: Int, val data: ByteArray)

    private fun canExchange(payload: ByteArray, extended: Boolean, maxResponses: Int): List<String> {
        val target = if (extended) ((priority and 0x1F) shl 24) or header24 else header11
        val functional = if (extended) target == 0x18DB33F1 else target == 0x7DF
        val ext = if (extended) null else extendedAddressing()
        val onBus = scenario.ecus.filter { it.bus == bus && it.extendedAddress == ext?.first }
        val ecus = when {
            functional && ext != null -> emptyList()
            functional -> onBus.filter { it.answersObdFunctional }
            else -> onBus.filter { it.requestId == target }
        }

        val perEcu = ArrayList<Pair<SimEcu, List<List<Frame>>>>()
        for (ecu in ecus) {
            if (receiveFilter != null && receiveFilter != ecu.responseId) continue
            // Under extended addressing the adapter drops frames that do not start with the byte it expects.
            if (ext != null && ecu.responseExtendedAddress != ext.second) continue
            var answers = ecu.handle(payload)
            // An adapter that handles pending notices keeps listening until the unit has finished.
            if (scenario.adapter.waitsForPending) {
                var more = ecu.lateAnswers()
                while (more.isNotEmpty()) {
                    answers = answers + more
                    more = ecu.lateAnswers()
                }
            }
            if (functional) answers = answers.filter { it.isEmpty() || it[0] != 0x7F.toByte() }
            if (!scenario.adapter.waitsForPending && timeout < PATIENT_TIMEOUT) {
                // The adapter's timeout ends while the ECU is still working: everything after the notice is lost.
                val firstPending = answers.indexOfFirst { it.size >= 3 && it[0] == 0x7F.toByte() && it[2] == 0x78.toByte() }
                if (firstPending >= 0) answers = answers.take(firstPending + 1)
            }
            if (answers.isEmpty()) continue
            val messages = ArrayList<List<Frame>>()
            for (a in answers) {
                val frames = segment(a, ecu.responseExtendedAddress).map { Frame(ecu.responseId, it) }
                if (frames.size > 1 && !flowControlReaches(ecu, extended)) {
                    messages += frames.take(1) // the ECU waits for a flow control frame that never comes
                    break
                }
                val kept = scenario.adapter.adaptiveTimingKeepsFrames
                if (kept != null && adaptiveTiming && frames.size > kept) {
                    messages += frames.take(kept) // the adapter stopped waiting between two frames
                    break
                }
                messages += frames
            }
            perEcu += ecu to messages
        }
        if (!headers) return formatWithoutHeaders(perEcu)

        // Interleave ECUs frame by frame, as on a real bus where they answer concurrently.
        val queues = perEcu.map { (_, msgs) -> ArrayDeque(msgs.flatten()) }
        val lines = ArrayList<String>()
        while (queues.any { it.isNotEmpty() } && lines.size < maxResponses) {
            for (q in queues) {
                val f = q.removeFirstOrNull() ?: continue
                lines += formatId(f.id, extended) + sep() + bytesText(f.data)
                if (lines.size >= maxResponses) break
            }
        }
        return lines
    }

    /**
     * Whether the adapter's flow control frame reaches [ecu] in the form it expects: on its request id, starting
     * with its extended address when it uses one, then `30` (clear to send).
     */
    private fun flowControlReaches(ecu: SimEcu, extended: Boolean): Boolean {
        val ext = ecu.extendedAddress
        val explicit = fcData
        return when {
            fcMode == 1 && explicit != null -> {
                val body = if (ext != null) explicit.drop(1) else explicit.toList()
                fcHeader == ecu.requestId && (ext == null || explicit.firstOrNull()?.toInt()?.and(0xFF) == ext) &&
                    body.firstOrNull()?.toInt()?.and(0xFF) == 0x30
            }
            fcMode == 1 -> false
            // Automatic flow control answers a 29-bit responder on its id with the last two bytes swapped: that
            // reaches the unit only in the ISO 15765-4 18DA scheme (18DAF1xx answering 18DAxxF1), not VW MEB's
            // 17FE00xx units listening on 17FC00xx.
            extended -> ecu.requestId == swapLastBytes(ecu.responseId)
            // STN automatic flow control with STCAF: sent on the response id - 8 with the address byte.
            ext != null -> cafFormat != 0 && ecu.requestId == ecu.responseId - 8
            else -> ecu.responseId in 0x7E8..0x7EF && ecu.requestId == ecu.responseId - 8
        }
    }

    private fun swapLastBytes(id: Int): Int =
        (id and 0xFFFF0000.toInt()) or ((id and 0xFF) shl 8) or ((id ushr 8) and 0xFF)

    /**
     * ISO 15765-2 segmentation into 8-byte frames, padded with [SimScenario.canPadding]; with an [addressByte]
     * (extended addressing) every frame starts with it and carries one data byte less.
     */
    private fun segment(payload: ByteArray, addressByte: Int? = null): List<ByteArray> {
        val pad = scenario.canPadding.toByte()
        val head = addressByte?.let { byteArrayOf(it.toByte()) } ?: ByteArray(0)
        val room = 8 - head.size
        fun frame(vararg parts: ByteArray): ByteArray {
            val f = parts.fold(head) { a, b -> a + b }
            return f + ByteArray(8 - f.size) { pad }
        }
        if (payload.size <= room - 1) return listOf(frame(byteArrayOf(payload.size.toByte()), payload))
        val out = ArrayList<ByteArray>()
        val len = payload.size
        out += frame(byteArrayOf((0x10 or ((len shr 8) and 0x0F)).toByte(), (len and 0xFF).toByte()), payload.copyOfRange(0, room - 2))
        var pos = room - 2
        var seq = 1
        while (pos < len) {
            val end = minOf(pos + room - 1, len)
            out += frame(byteArrayOf((0x20 or seq).toByte()), payload.copyOfRange(pos, end))
            pos = end
            seq = (seq + 1) and 0x0F
        }
        return out
    }

    /** CAN auto-formatting with headers off: single frames as bare data, multi-frame as `LLL` + `N: ...`. */
    private fun formatWithoutHeaders(perEcu: List<Pair<SimEcu, List<List<Frame>>>>): List<String> {
        val lines = ArrayList<String>()
        for ((_, messages) in perEcu) for (frames in messages) {
            val first = frames.first().data
            val pci = first[0].toInt() and 0xFF
            if (pci shr 4 == 0) {
                lines += bytesText(first.copyOfRange(1, 1 + (pci and 0x0F)))
                continue
            }
            val total = ((pci and 0x0F) shl 8) or (first[1].toInt() and 0xFF)
            lines += total.toString(16).uppercase().padStart(3, '0')
            var remaining = total
            frames.forEachIndexed { i, f ->
                val body = if (i == 0) f.data.copyOfRange(2, 8) else f.data.copyOfRange(1, minOf(8, 1 + remaining))
                remaining -= body.size
                lines += "${(i and 0x0F).toString(16).uppercase()}:" + sep() + bytesText(body)
            }
        }
        return lines
    }

    private fun serialExchange(payload: ByteArray, proto: BusProtocol): List<String> {
        val lines = ArrayList<String>()
        for (ecu in scenario.ecus.filter { it.answersObdFunctional }) {
            for (msg in ecu.handle(payload)) {
                if (msg.isNotEmpty() && msg[0] == 0x7F.toByte()) continue
                if (!headers) { lines += bytesText(msg); continue }
                val header = when (proto) {
                    BusProtocol.KWP_5BAUD, BusProtocol.KWP_FAST -> bytesOf(0x80 or msg.size, 0xF1, ecu.serialAddress)
                    BusProtocol.J1850_PWM -> bytesOf(0x41, 0x6B, ecu.serialAddress)
                    else -> bytesOf(0x48, 0x6B, ecu.serialAddress)
                }
                val body = header + msg
                val checksum = body.fold(0) { acc, b -> (acc + (b.toInt() and 0xFF)) and 0xFF }
                lines += bytesText(body + byteArrayOf(checksum.toByte()))
            }
        }
        return lines
    }

    // --- formatting helpers ------------------------------------------------------------------------

    private fun sep() = if (spaces) " " else ""

    private fun bytesText(b: ByteArray): String =
        b.joinToString(sep()) { (it.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0') } + (if (spaces) " " else "")

    private fun formatId(id: Int, extended: Boolean): String {
        if (!extended) return id.toString(16).uppercase().padStart(3, '0')
        val bytes = listOf(id ushr 24, id ushr 16, id ushr 8, id).map { (it and 0xFF).toString(16).uppercase().padStart(2, '0') }
        return bytes.joinToString(sep())
    }

    private fun hexArg(c: String, prefixLen: Int, lengths: List<Int>): Int? {
        val arg = c.substring(prefixLen)
        if (arg.length !in lengths || !isHex(arg)) return null
        return arg.toLong(16).toInt()
    }

    companion object {
        private const val TESTER = 0xF1
        private const val MONITOR_ROUNDS = 3
        /** `ATST` value from which an adapter that does not handle `7F xx 78` still catches the final answer. */
        const val PATIENT_TIMEOUT = 0xFF
    }

    private fun isHex(s: String) = s.isNotEmpty() && s.all { it in '0'..'9' || it in 'A'..'F' }

    private fun parseHexBytes(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
