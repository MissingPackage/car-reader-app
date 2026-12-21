package io.carreader.core.link.elm

import io.carreader.core.guard.ReadOnlyServices
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusActivity
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.BusUnavailableException
import io.carreader.core.link.CanBus
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.EcuResponse
import io.carreader.core.link.LinkException
import io.carreader.core.link.RequestOptions
import io.carreader.core.log.Direction
import io.carreader.core.log.TrafficLog
import io.carreader.core.text.CoreMessages
import io.carreader.core.transport.Transport
import io.carreader.core.util.toHex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [DiagnosticLink] for ELM327-compatible adapters (genuine, clones) and STN chips (OBDLink).
 *
 * Init: `ATZ` (banner awaited up to [RESET_TIMEOUT_MS], then silence), `ATE0` (retried once), `ATL0`, `ATS0`,
 * `ATH1`, `ATAT1`, `ATSP0`, identity (`ATI`, `AT@1`, `STI`, `STDI`), then `0100` to trigger the automatic
 * protocol search and `ATDPN` to read the result, and `ATRV` for voltage. If no bus answers (ignition
 * off), [initialize] still succeeds with [busProtocol] null and a note; the next request searches again.
 *
 * Staying in step with the adapter (the ELM327 protocol has no request ids: a missed prompt means the next
 * read gets the previous answer):
 * - every exchange checks that the `>` prompt arrived; [ElmChannel.dirty] stays set after a missed prompt,
 *   a timeout, bytes after the prompt, `STOPPED`, a transport error or a cancellation in mid-exchange;
 * - before the next command a dirty channel is resynchronized ([resync]): discard pending output, then
 *   `ATE0` rounds until one ends with `OK`, a prompt and silence. A start-up banner, `LV RESET` or the echo
 *   coming back on means the adapter restarted: its settings are re-applied and the addressing cache reset;
 * - a protocol search (`SEARCHING...`, `BUS INIT: ...`) may stay silent for seconds (5-baud K-line inits):
 *   the driver keeps waiting for the prompt up to [SEARCH_BUDGET_MS];
 * - an adapter that restarted mid-session (echo on again, `LV RESET`, banner, header-less CAN data) makes
 *   the request fail with a [LinkException]; the adapter is re-initialized before the next request.
 *
 * Responses:
 * - CAN (protocols 6-9): headers are on, so the driver sees raw frames and does ISO-TP reassembly itself
 *   ([IsoTpReassembler]), grouping by source id. One [EcuResponse] per reassembled message.
 * - ISO 9141-2, ISO 14230-4, J1850: each printed line is one ECU message (header bytes + data + checksum);
 *   the driver returns ONE [EcuResponse] per line and does not merge lines. Multi-message answers (e.g.
 *   service 09 PID 02 VIN in five messages on ISO 9141-2) are merged by the OBD layer. [EcuResponse.sourceId]
 *   is the sender address (third header byte, e.g. 0x10 for the engine).
 * - `NO DATA` → empty list. `UNABLE TO CONNECT`, `CAN ERROR`, `BUS ERROR`, `BUFFER FULL`, `STOPPED`, `?` and
 *   other adapter errors → [LinkException]. An incomplete multi-frame answer to a physical request →
 *   [LinkException] (usually a flow-control problem). `BUFFER FULL` with explicit flow control on a read
 *   request is retried once with a larger STmin.
 * - UDS "response pending" (`7F <sid> 78`): an ECU that needs time says so and answers later. STN chips and
 *   genuine ELM327 v2.x keep listening by themselves (the final answer comes in the same exchange). An adapter
 *   that gives up first leaves only the pending notice, while the unit keeps working and will put its answer on
 *   the bus unasked. The driver then waits the way the standard asks a tester to: it listens ([awaitLateAnswers],
 *   `STMA` / `ATMA`, acknowledging frames as the bus node it already is) and sends nothing while the unit says it
 *   is busy or may still be working (P2* = [PENDING_BUDGET_MS] of silence). It asks again, read-only requests
 *   ([isRepeatable]) only and with the adapter at its most patient (adaptive timing off, `ATST FF`), in three
 *   cases: the first frame of a long answer was heard (the unit is ready, and only a request with flow control
 *   can fetch the rest), the unit stayed silent for the whole P2* time, or the adapter cannot listen. A unit that
 *   answers "busy, repeat request" (`7F <sid> 21`) to that is waited for again, not reported as failed. Any other
 *   service (clears, writes, routines...) is never repeated: the request fails with a [LinkException] saying its
 *   result is unknown.
 * - A long answer that arrives cut short ([IncompleteAnswerException]) may be the adapter's adaptive timing
 *   (`ATAT1`) ending the wait between two frames of a slow unit: a read-only request is asked once more with
 *   adaptive timing off and the longest timeout before it is reported as failed.
 *
 * Buses ([selectBus]): the adapter's bus is tracked as known or unknown, never assumed. Every switch marks it
 * unknown first and runs to its end even when the caller is cancelled; it counts only once the adapter reported
 * the preset back (`STPR`, `ATDPN`). An unknown bus is set again before the next request, and [close] puts the
 * adapter back on the diagnostic bus.
 * - [CanBus.SECOND_CAN] (pins 3/11, OBDLink MX/MX+/EX): the driver first listens silently (`STCMM 0`, `STMA`) at
 *   125, 500 and 250 kbit/s and transmits only at a rate where it heard valid frames ([measureSecondBus]); with
 *   no traffic at any rate nothing is sent there ([BusUnavailableException]).
 * - Identifier length: 11-bit and 29-bit frames share one bus, so a 29-bit target on a car whose OBD protocol is
 *   11-bit switches the preset to the 29-bit one at the same bit rate, and back for the next 11-bit target.
 * - [listen] reports the unasked traffic on a bus without transmitting.
 *
 * Addressing: a target with an [EcuAddress.extendedAddress] gets extended addressing set up by [ElmAddressing],
 * and the address byte is checked and removed from every answer frame.
 *
 * One request at a time (a [Mutex]): the ELM327 protocol is strictly half-duplex.
 *
 * [RequestOptions.singleResponse] is currently not used to shorten the wait: the ELM327 response-count
 * hint counts frames, not ISO-TP messages, and would cut multi-frame answers. An STN-specific optimization
 * can use [AdapterProfile] to enable it later.
 *
 * Timeouts: the adapter gives up after its `ATST` time and prints `NO DATA`; the driver waits for that line
 * [ADAPTER_MARGIN_MS] longer than the adapter's own time (and never less than [RequestOptions.timeoutMs]), so a
 * silent ECU ends in `NO DATA`, not in a missed prompt and a resynchronization.
 */
class ElmLink(
    private val transport: Transport,
    private val log: TrafficLog = TrafficLog.None,
    private val clock: () -> Long = { 0L },
) : DiagnosticLink {
    private val mutex = Mutex()
    private val channel = ElmChannel(transport, log, clock)
    private val addressing = ElmAddressing()

    /** The OBD protocol found on pins 6/14 at init. */
    private var protocol: BusProtocol? = null
    /** The adapter said it has not found the car's protocol yet (`ATDPN` 0): see [findProtocol]. */
    private var protocolUndetermined = false
    /** `STPBR` was used in this connection: the bit rate of the high-speed presets is checked from then on. */
    private var bitRateChanged = false
    /**
     * The bus the adapter is switched to, null when that is not known (a switch failed or was interrupted): the
     * bus is then set again before the next request.
     */
    private var activeBus: CanBus? = CanBus.HS_CAN
    /** The preset in use on pins 6/14: [protocol], or its twin with the other identifier length. */
    private var activeProtocol: BusProtocol? = null
    /** Last measurement of pins 3/11 and when it was taken ([clock] time). */
    private var secondBus: BusActivity? = null
    private var secondBusMeasuredAt = 0L
    /** Adaptive timing was switched off to wait for a slow ECU; switched on again before the next request. */
    private var patient = false
    private var info: AdapterInfo? = null
    private var profile: AdapterProfile? = null

    /** The adapter restarted (or may have): settings must be re-applied before the next request. */
    private var needsReinit = false
    /** ATE0 demonstrably turned echo off, so an echo seen later means the adapter was reset. */
    private var echoOffVerified = false
    private var initializing = false
    private var reinitDepth = 0

    override val busProtocol: BusProtocol? get() = protocol
    override val secondBusActivity: BusActivity? get() = secondBus
    override val adapterInfo: AdapterInfo? get() = info

    /** Capability object discovered at init; null before [initialize]. */
    val adapterProfile: AdapterProfile? get() = profile

    override suspend fun initialize(): AdapterInfo = mutex.withLock {
        profile = null
        info = null
        protocol = null
        protocolUndetermined = false
        bitRateChanged = false
        activeBus = CanBus.HS_CAN
        activeProtocol = null
        secondBus = null
        patient = false
        needsReinit = false
        echoOffVerified = false
        initializing = true
        try {
            transport.connect()
            channel.drainText()
            channel.markClean()
            addressing.reset()

            // Slow clones and Wi-Fi adapters print the banner after ~2 s and ignore input while rebooting.
            val reset = channel.command("ATZ", RESET_TIMEOUT_MS)
            if (!reset.promptSeen || channel.drainText(SETTLE_MS).isNotBlank() || channel.dirty) {
                channel.markDirty()
                resync() // a banner here is expected: no re-init needed, the settings come next anyway
            }
            val headers = applySettings()

            val ati = identityLine("ATI")
            val at1 = identityLine("AT@1")
            val sti = identityLine("STI")
            val stdi = identityLine("STDI")
            val identity = AdapterIdentity(
                ati = ati ?: reset.lines.lastOrNull { it.contains("ELM", ignoreCase = true) },
                at1 = at1,
                sti = sti,
                stdi = stdi,
            )
            val p = AdapterProfile.classify(identity, transport.isSimulated)
            val notes = ArrayList<String>()
            if (sti != null && !AdapterProfile.isStnId(sti)) notes += "STI answered '$sti': not an STN firmware id, treated as ELM327"

            val search = cmd("0100", SEARCH_TIMEOUT_MS, SEARCH_BUDGET_MS)
            if (!search.promptSeen) {
                notes += "Protocol search did not finish within ${SEARCH_BUDGET_MS / 1000} s"
            } else {
                val parsed = ElmResponseParser.parse(search.lines, null)
                when {
                    ElmStatus.UNABLE_TO_CONNECT in parsed.statuses -> notes += NO_BUS_NOTE
                    parsed.firstError != null -> notes += "Protocol search: ${parsed.firstError}"
                    !parsed.hasData -> notes += "Protocol search: no ECU answered 0100"
                }
            }
            refreshProtocol()
            if (protocol == null) channel.note("Protocol not detected yet", Direction.ERROR)

            val voltage = readVoltageLocked()
            profile = p
            info = p.toAdapterInfo(identity, voltage != null, headers, notes).also {
                channel.note("Adapter: ${it.identity} (${it.chip}), protocol ${protocol?.label ?: "none"}")
            }
            info!!
        } finally {
            initializing = false
        }
    }

    override suspend fun request(target: EcuAddress, payload: ByteArray, options: RequestOptions): List<EcuResponse> = mutex.withLock {
        if (profile == null) throw LinkException(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        require(payload.isNotEmpty()) { "Empty request" }
        ensureReady()
        checkLength(target, payload)
        val sid = payload[0].toInt() and 0xFF
        if (patient) {
            optional("ATAT1")
            patient = false
        }
        if (protocolUndetermined && target.bus == CanBus.HS_CAN && !isObdFunctional(target)) findProtocol()
        if (!isRepeatable(payload)) {
            // A request that can change a unit goes out only right after the adapter itself confirmed its bus and
            // took every addressing setting again: nothing remembered from earlier requests is trusted for it.
            activeBus = null
            addressing.invalidate()
        }
        selectBus(target)
        configureIfCan(target, payload, options)
        if (options.patient) waitLonger()
        val idle = if (options.patient) maxOf(idleTimeout(payload, options), LONGEST_ADAPTER_TIMEOUT_MS + ADAPTER_MARGIN_MS)
        else idleTimeout(payload, options)

        var parsed = exchange(payload, idle)
        if (parsed.firstError == ElmStatus.BUFFER_FULL && canRetryBufferFull(target, payload)) {
            channel.note("BUFFER FULL: asking for STmin ${addressing.flowControlStmin} ms and repeating ${payload.toHex()} once", Direction.ERROR)
            configureIfCan(target, payload, options)
            parsed = exchange(payload, idle)
        }
        checkErrors(parsed, payload)

        val finals = LinkedHashMap<Int?, MutableList<EcuResponse>>()
        val waiting = LinkedHashSet<Int?>()
        try {
            collect(parsed, target, sid, firstRound = true, finals, waiting)
        } catch (e: IncompleteAnswerException) {
            // A long answer cut short. Adaptive timing may have ended the wait between two frames: measure it by
            // asking once more with adaptive timing off and the longest timeout. Read-only requests only.
            if (!isRepeatable(payload)) throw e
            channel.note("${e.message}: asking once more with adaptive timing off", Direction.ERROR)
            selectBus(target)
            configureIfCan(target, payload, options)
            waitLonger()
            parsed = exchange(payload, maxOf(idle, LONGEST_ADAPTER_TIMEOUT_MS + ADAPTER_MARGIN_MS))
            checkErrors(parsed, payload)
            finals.clear()
            waiting.clear()
            collect(parsed, target, sid, firstRound = true, finals, waiting)
        }
        if (waiting.isEmpty()) return@withLock finals.values.flatten()

        val who = { waiting.joinToString { it?.toString(16) ?: "?" } }
        if (!isRepeatable(payload)) {
            throw LinkException(
                "ECU ${who()} answered 'response pending' to service 0x${sid.toString(16).uppercase()} and the adapter " +
                    "stopped listening before the final answer. The request is not repeated because it can change " +
                    "the ECU: its result is unknown",
            )
        }
        channel.note("Response pending from ${who()} and the adapter stopped listening: listening for the answer")
        awaitLateAnswers(target, payload, options, sid, idle, finals, waiting)
        finals.values.flatten()
    }

    private fun isObdFunctional(target: EcuAddress): Boolean =
        target.requestId == ElmAddressing.FUNCTIONAL_11 || target.requestId == ElmAddressing.FUNCTIONAL_29

    /**
     * The adapter does not know the car's protocol yet (ignition was off at connection, or it restarted before a
     * protocol was found). A request to one control unit must not be what drives its automatic search: the search
     * would run with that unit's header, and a unit answering on the other identifier length would be taken for
     * the car's OBD protocol. So the legislated functional request finds the protocol first, as at connection;
     * while none is found, control units are not asked.
     */
    private suspend fun findProtocol() {
        channel.note("Protocol not known yet: searching with the OBD-II request before asking a control unit")
        selectBus(EcuAddress.OBD_FUNCTIONAL)
        configureIfCan(EcuAddress.OBD_FUNCTIONAL, SEARCH_REQUEST, RequestOptions())
        val search = cmd(SEARCH_REQUEST.toHex(""), SEARCH_TIMEOUT_MS, SEARCH_BUDGET_MS)
        if (search.promptSeen) refreshProtocol()
        if (protocol == null && protocolUndetermined) throw LinkException(CoreMessages.NO_VEHICLE_BUS.text())
    }

    override suspend fun searchProtocol(): BusProtocol? = mutex.withLock {
        if (profile == null) throw LinkException(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        protocol?.let { return@withLock it }
        ensureReady()
        channel.note("Protocol not known yet: searching with the OBD-II request")
        selectBus(EcuAddress.OBD_FUNCTIONAL)
        configureIfCan(EcuAddress.OBD_FUNCTIONAL, SEARCH_REQUEST, RequestOptions())
        val search = cmd(SEARCH_REQUEST.toHex(""), SEARCH_TIMEOUT_MS, SEARCH_BUDGET_MS)
        if (search.promptSeen) refreshProtocol()
        if (protocol != null) {
            // The note written at connection no longer holds.
            info = info?.let { it.copy(notes = it.notes - NO_BUS_NOTE) }
        } else {
            channel.note("Protocol search: no vehicle bus answered", Direction.ERROR)
        }
        protocol
    }

    /** What one listening window after a pending notice showed. */
    private enum class Late {
        /** Frames of the awaited units arrived and were taken (final answers); some unit may still be awaited. */
        HEARD,

        /** The first frame of a long answer: the unit is done, the rest needs a request with flow control. */
        READY,

        /** Another pending notice: the unit is still working. */
        BUSY,

        SILENT,

        /** The adapter cannot monitor, or cannot keep up with this bus. */
        DEAF,
    }

    /**
     * After the adapter gave up on a pending answer: listens for it, and asks again only when listening cannot
     * deliver it (see the class comment). Bounded by [MAX_PENDING_WINDOWS] listening windows and
     * [MAX_PENDING_REASKS] repeated requests.
     */
    private suspend fun awaitLateAnswers(
        target: EcuAddress,
        payload: ByteArray,
        options: RequestOptions,
        sid: Int,
        idle: Long,
        finals: MutableMap<Int?, MutableList<EcuResponse>>,
        waiting: MutableSet<Int?>,
    ) {
        val who = { waiting.joinToString { it?.toString(16) ?: "?" } }
        val patientIdle = maxOf(idle, LONGEST_ADAPTER_TIMEOUT_MS + ADAPTER_MARGIN_MS)
        var canListen = protocol?.isCan == true
        var windows = 0
        var silentMs = 0L
        var asked = 0
        while (waiting.isNotEmpty()) {
            val windowStart = clock()
            val late = if (canListen) listenForLate(target, sid, finals, waiting) else Late.DEAF
            // A window on a busy bus ends when the adapter's output fills up, long before its nominal length: the
            // silence is what the clock measured (the nominal length where there is no clock).
            val listened = (clock() - windowStart).takeIf { it > 0 }?.coerceAtMost(PENDING_LISTEN_MS) ?: PENDING_LISTEN_MS
            if (waiting.isEmpty()) break
            when (late) {
                Late.BUSY, Late.HEARD -> {
                    silentMs = 0
                    if (++windows >= MAX_PENDING_WINDOWS) throw LinkException(CoreMessages.ECU_BUSY_TIME.text(who(), windows * PENDING_LISTEN_MS))
                    continue
                }
                Late.SILENT -> {
                    silentMs += listened
                    // A unit may stay silent for P2* between two notices: until then it may still be working.
                    if (silentMs < PENDING_BUDGET_MS) continue
                }
                Late.DEAF -> {
                    canListen = false
                    delay(PENDING_RETRY_DELAY_MS)
                }
                Late.READY -> Unit
            }
            if (asked >= MAX_PENDING_REASKS) throw LinkException(CoreMessages.ECU_BUSY_ASKS.text(who(), asked))
            asked++
            silentMs = 0
            channel.note(
                when (late) {
                    Late.READY -> "The answer of ${who()} is ready and long: asking again to fetch it"
                    Late.DEAF -> "The adapter cannot listen for the answer of ${who()}: asking again with its longest timeout"
                    else -> "No answer from ${who()} within $PENDING_BUDGET_MS ms of the pending notice: asking again"
                },
            )
            // Listening changed the adapter's filter, and it may have restarted meanwhile: the bus and every
            // addressing setting are set again before the request is repeated.
            selectBus(target)
            configureIfCan(target, payload, options)
            waitLonger()
            val again = exchange(payload, patientIdle)
            checkErrors(again, payload)
            collect(again, target, sid, firstRound = false, finals, waiting)
        }
    }

    /**
     * One window of [PENDING_LISTEN_MS] listening on the bus the request went to. The adapter acknowledges what
     * it hears (`STCMM 1` / `ATCSM 0`): it is a node of this bus at the bus's own bit rate, and a unit that sits
     * alone with it behind a gateway would repeat its frame for want of an acknowledge. Silent listening, which
     * the measurements of an unknown bus rely on, is put back before returning.
     */
    private suspend fun listenForLate(
        target: EcuAddress,
        sid: Int,
        finals: MutableMap<Int?, MutableList<EcuResponse>>,
        waiting: MutableSet<Int?>,
    ): Late {
        val p = profile ?: return Late.DEAF
        val st = p.supportsStCommands
        if (st) optional("STCMM1") else optional("ATCSM0")
        val command = if (st) "STMA" else "ATMA"
        val reply = try {
            monitor(command, PENDING_LISTEN_MS)
        } finally {
            withContext(NonCancellable) {
                try {
                    if (st) optional("STCMM0") else optional("ATCSM1")
                } catch (e: Exception) {
                    channel.note("Silent listening not restored: ${e.message}", Direction.ERROR)
                }
            }
        }
        // Whether monitoring keeps the adapter's receive filter is not something to rely on: set it again next time.
        addressing.invalidate()
        if (!reply.promptSeen) throw LinkException("The adapter did not leave monitoring ($command)")
        val statuses = ElmResponseParser.parse(reply.lines.filter { ElmResponseParser.statusOf(it) != null }, protocol).statuses
        if (ElmStatus.UNKNOWN_COMMAND in statuses) return Late.DEAF
        val heard = reply.lines.mapNotNull { ElmResponseParser.parseMonitored(it) }.filter { it.id in waiting }
        val result = IsoTpReassembler.reassemble(ownFrames(heard, target))
        var outcome = if (ElmStatus.BUFFER_FULL in statuses) Late.DEAF else Late.SILENT
        for (m in result.messages) {
            if (m.sourceId !in waiting) continue
            if (isPending(m.payload, sid)) {
                outcome = Late.BUSY
            } else {
                waiting -= m.sourceId
                finals.getOrPut(m.sourceId) { ArrayList() } += EcuResponse(m.sourceId, m.payload)
                if (outcome != Late.BUSY) outcome = Late.HEARD
            }
        }
        // A first frame whose rest never came: monitoring sends no flow control, so the unit stopped there.
        if (result.incomplete.any { it.sourceId in waiting }) outcome = Late.READY
        return outcome
    }

    /** Under extended addressing the frames of [target] start with its address byte: checked and removed. */
    private fun ownFrames(frames: List<CanFrame>, target: EcuAddress): List<CanFrame> {
        val ext = target.extendedAddress ?: return frames
        return frames.filter { it.data.isNotEmpty() && (it.data[0].toInt() and 0xFF) == ext.response }
            .map { CanFrame(it.id, it.data.copyOfRange(1, it.data.size)) }
    }

    override suspend fun readBatteryVoltage(): Double? = mutex.withLock {
        try {
            if (profile != null) ensureReady()
            readVoltageLocked()
        } catch (e: LinkException) {
            channel.note("Voltage not read: ${e.message}", Direction.ERROR)
            null
        }
    }

    /**
     * Before the transport closes, an adapter left on pins 3/11, on the other identifier length or on an unknown
     * bus is put back on the diagnostic bus (best effort, at most [RESTORE_BUDGET_MS]): the next program that
     * opens it must not find it transmitting on another bus. Runs to its end even when the caller is cancelled.
     */
    override suspend fun close() = withContext(NonCancellable) {
        mutex.withLock {
            try {
                restoreBeforeClose()
            } finally {
                try {
                    transport.close()
                } finally {
                    profile = null
                    info = null
                    protocol = null
                    activeProtocol = null
                    activeBus = CanBus.HS_CAN
                }
            }
        }
    }

    private suspend fun restoreBeforeClose() {
        val p = profile ?: return
        if (activeBus == CanBus.HS_CAN && activeProtocol == protocol) return
        try {
            val restored = withTimeoutOrNull(RESTORE_BUDGET_MS) {
                channel.note("Putting the adapter back on the diagnostic bus before closing")
                activeBus = null
                enterHighSpeed(protocol, p)
                true
            }
            if (restored == null) channel.note("The adapter did not confirm its bus before closing", Direction.ERROR)
        } catch (e: Exception) {
            channel.note("Adapter not restored before closing: ${e.message}", Direction.ERROR)
        }
    }

    override suspend fun listen(bus: CanBus, durationMs: Long): BusActivity? = mutex.withLock {
        val p = profile ?: throw LinkException(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        ensureReady()
        when (bus) {
            CanBus.SECOND_CAN -> {
                if (!p.supportsMsCan) return@withLock null
                try {
                    selectBus(EcuAddress(ElmAddressing.FUNCTIONAL_11, bus = CanBus.SECOND_CAN))
                } catch (e: BusUnavailableException) {
                    channel.note(e.message ?: "Pins 3/11 not usable")
                }
                secondBus
            }
            CanBus.HS_CAN -> {
                val proto = protocol
                if (proto == null || !proto.isCan) return@withLock null
                selectBus(EcuAddress.OBD_FUNCTIONAL)
                val command = if (p.supportsStCommands) {
                    optional("STCMM0") // receive only: no acknowledge, no error frames
                    "STMA"
                } else {
                    optional("ATAR") // a receive filter left from the last request would hide the traffic
                    "ATMA"
                }
                addressing.invalidate()
                val reply = monitor(command, durationMs)
                if (!reply.promptSeen) throw LinkException("The adapter did not leave monitoring ($command)")
                val parsed = ElmResponseParser.parse(reply.lines.filter { ElmResponseParser.statusOf(it) != null }, proto)
                if (ElmStatus.UNKNOWN_COMMAND in parsed.statuses) return@withLock null
                val frames = reply.lines.mapNotNull { ElmResponseParser.parseMonitored(it) }
                // An adapter whose serial link cannot keep up with the bus says BUFFER FULL: that bus is busy.
                val overflow = if (ElmStatus.BUFFER_FULL in parsed.statuses) 1 else 0
                BusActivity(bus, bitRateOf(proto), frames.size + overflow, frames.map { it.id }.toSet(), durationMs).also {
                    channel.note("Listened ${durationMs} ms on pins 6/14: ${it.frames} frame(s), ${it.ids.size} identifier(s)")
                }
            }
        }
    }

    // --- staying in step ---------------------------------------------------------------------------

    /** Before a request: resynchronize a dirty channel and re-apply settings after an adapter reset. */
    private suspend fun ensureReady() {
        // A restarted adapter prints its banner unasked: look before writing, not after the request went out with
        // the settings of a fresh adapter (functional header, default bus).
        if (!channel.dirty) channel.takeUnsolicited()
        if (channel.dirty) {
            // The last exchange did not end cleanly: what the adapter kept of its last setting is not known.
            addressing.invalidate()
            if (resync()) needsReinit = true
        }
        if (needsReinit) reinit()
    }

    /** Every command goes through here: a dirty channel is resynchronized before anything is written. */
    private suspend fun cmd(command: String, timeoutMs: Long, searchBudgetMs: Long = 0): ElmReply {
        clean(command)
        val reply = channel.command(command, timeoutMs, searchBudgetMs)
        // Echo is off and verified: a command that comes back echoed was answered by a restarted adapter, whose
        // header, filter and bus are the defaults again. Nothing more is sent on what was set before.
        if (reply.echoed && echoOffVerified && !initializing && reinitDepth == 0 && isSetting(command)) {
            needsReinit = true
            channel.markDirty()
            channel.note("Adapter restart detected (echo back on in the answer to $command)", Direction.ERROR)
            throw LinkException("The adapter restarted (echo back on, power dip?) and lost its settings. It is re-initialized before the next request")
        }
        return reply
    }

    /** An adapter command (AT..., ST...), as opposed to a request for the car, which [exchange] checks itself. */
    private fun isSetting(command: String): Boolean = command.startsWith("AT") || command.startsWith("ST")

    /** A monitoring command ([ElmChannel.monitor]), with the same resynchronization as [cmd]. */
    private suspend fun monitor(command: String, listenMs: Long): ElmReply {
        clean(command)
        return channel.monitor(command, listenMs, COMMAND_TIMEOUT_MS)
    }

    private suspend fun clean(command: String) {
        if (channel.dirty) addressing.invalidate()
        if (channel.dirty && resync()) {
            if (reinitDepth > 0) throw LinkException("The adapter restarted again while being re-initialized")
            reinit()
            if (!initializing) {
                throw LinkException("The adapter restarted before '$command' could be sent; its settings were restored, retry the request")
            }
        }
    }

    /**
     * Brings the adapter back to a clean prompt: discards pending output, then sends `ATE0` (harmless, and
     * never a bare CR, which would repeat the last command) until a round ends with `OK`, the prompt and
     * [SETTLE_MS] of silence. A byte written while the adapter is still busy aborts its current operation
     * (`STOPPED`), so the first round may be lost; [RESYNC_ATTEMPTS] rounds bound the time spent.
     * Returns true when the output showed that the adapter restarted.
     */
    private suspend fun resync(): Boolean {
        channel.note("Adapter out of step (missed prompt, timeout or cancelled request): resynchronizing", Direction.ERROR)
        val seen = StringBuilder(channel.drainText(SETTLE_MS))
        var echoSeen = false
        repeat(RESYNC_ATTEMPTS) {
            val r = channel.command("ATE0", COMMAND_TIMEOUT_MS)
            val trailing = channel.drainText(SETTLE_MS)
            seen.append(r.raw).append(trailing)
            if (ElmChannel.splitLines(r.raw).any { ElmChannel.norm(it) == "ATE0" }) echoSeen = true
            if (r.promptSeen && trailing.isBlank() && r.lines.lastOrNull()?.equals("OK", ignoreCase = true) == true) {
                channel.markClean()
                val reason = resetReason(seen.toString(), echoSeen && echoOffVerified)
                if (reason != null) channel.note("Adapter restart detected while resynchronizing ($reason)", Direction.ERROR)
                return reason != null
            }
        }
        channel.markDirty()
        throw LinkException(CoreMessages.ADAPTER_NOT_CLEAN.text(RESYNC_ATTEMPTS))
    }

    /** Re-applies the init settings after an adapter restart and forgets every cached setting. */
    private suspend fun reinit() {
        channel.note("Re-applying adapter settings after a restart", Direction.ERROR)
        needsReinit = false
        addressing.reset()
        val found = protocol
        val p = profile
        protocol = null
        activeBus = CanBus.HS_CAN
        activeProtocol = null
        patient = false
        reinitDepth++
        var ok = false
        try {
            applySettings()
            if (found != null && p != null) {
                // The car's protocol was measured at connection: the adapter is put on it explicitly instead of
                // being left to search again with whatever request comes next.
                activeBus = null
                enterHighSpeed(found, p)
                protocol = found
                protocolUndetermined = false
            } else {
                protocolUndetermined = true
            }
            ok = true
        } finally {
            reinitDepth--
            if (!ok) needsReinit = true
        }
    }

    /** `ATE0` (retried once), `ATL0`, `ATS0`, `ATH1`, `ATAT1`, `ATSP0`. Returns whether headers are on. */
    private suspend fun applySettings(): Boolean {
        disableEcho()
        val l0 = cmd("ATL0", COMMAND_TIMEOUT_MS)
        echoOffVerified = l0.promptSeen && !l0.echoed
        if (l0.echoed) channel.note("Adapter still echoes after ATE0: restarts cannot be detected from the echo", Direction.ERROR)
        if (!isOk(l0)) channel.note("Adapter does not support ATL0", Direction.INFO)
        optional("ATS0")
        val headers = optional("ATH1")
        if (!headers) throw LinkException("Adapter does not support headers (ATH1): not usable for diagnostics")
        optional("ATAT1")
        required("ATSP0")
        return headers
    }

    private suspend fun disableEcho() {
        val first = cmd("ATE0", COMMAND_TIMEOUT_MS)
        if (first.promptSeen && isOk(first)) return
        channel.note("ATE0 not acknowledged (${first.lines}): retrying once", Direction.ERROR)
        if (first.promptSeen) channel.drainText(SETTLE_MS)
        val second = cmd("ATE0", COMMAND_TIMEOUT_MS) // resynchronizes first if the prompt was missed
        if (!second.promptSeen) throw LinkException(CoreMessages.ADAPTER_NO_ANSWER.text("ATE0"))
        if (!isOk(second)) throw LinkException("Adapter rejected ATE0: ${second.lines}")
    }

    private fun resetReason(text: String, echoBack: Boolean): String? = when {
        echoBack -> "echo back on"
        text.uppercase().contains("LV RESET") -> "LV RESET"
        BANNER.containsMatchIn(text) -> "start-up banner"
        else -> null
    }

    // --- request internals ---------------------------------------------------------------------------

    private suspend fun configureIfCan(target: EcuAddress, payload: ByteArray, options: RequestOptions) {
        val proto = parseProtocol()
        val p = profile ?: throw LinkException(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        if (proto == null || proto.isCan) configureCan(target, payload, options, p)
    }

    /**
     * How long to wait for the adapter's answer: its own timeout for this request plus [ADAPTER_MARGIN_MS] (the
     * adapter prints `NO DATA` only when its timeout ends, and a wireless link adds delay), never less than asked.
     */
    private fun idleTimeout(payload: ByteArray, options: RequestOptions): Long {
        val adapter = if (profile?.supportsTimeout == false) ElmAddressing.DEFAULT_ADAPTER_TIMEOUT_MS
        else ElmAddressing.adapterTimeoutMs(payload, options.timeoutMs)
        return maxOf(options.timeoutMs, adapter + ADAPTER_MARGIN_MS).coerceAtLeast(MIN_IDLE_TIMEOUT_MS)
    }

    /** `ATAT0` and `ATST FF`: the adapter waits its longest (1020 ms after the last frame) for a slow ECU. */
    private suspend fun waitLonger() {
        if (!patient) {
            optional("ATAT0")
            patient = true
        }
        val longest = ElmSetting(ElmSetting.Key.TIMEOUT, "FF", "ATSTFF")
        addressing.forget(ElmSetting.Key.TIMEOUT)
        if (optional(longest.command)) addressing.applied(longest)
    }

    /**
     * The preset on pins 6/14 that reaches [target]: the detected protocol, 29-bit when the target is, and 11-bit
     * when the target is an 11-bit unit on a car whose OBD-II answers on 29-bit ids (Skoda Enyaq: OBD-II on
     * 18DAF1xx, the gateway and body units on 0x7xx). The OBD-II ids the OBD layer uses on every car (0x7DF, 0x7E0,
     * 0x7E1) stay on the detected preset, where [ElmAddressing.resolve] maps them onto their 29-bit twins.
     */
    private fun wantedProtocol(target: EcuAddress): BusProtocol? {
        val detected = protocol ?: return null
        return when {
            target.extendedId -> EXTENDED_TWIN[detected] ?: detected
            detected.extendedId && target.requestId !in ElmAddressing.OBD_ALIASES -> STANDARD_TWIN[detected] ?: detected
            else -> detected
        }
    }

    /** 29-bit identifiers for [target]: pins 3/11 are always 11-bit, pins 6/14 follow the preset the target needs. */
    private fun extendedBusFor(target: EcuAddress): Boolean =
        if (target.bus == CanBus.SECOND_CAN) false else wantedProtocol(target)?.extendedId ?: target.extendedId

    /** How to read the adapter's lines on the bus it is switched to. */
    private fun parseProtocol(): BusProtocol? = if (activeBus == CanBus.SECOND_CAN) BusProtocol.CAN_11_500 else activeProtocol ?: protocol

    /**
     * Puts the adapter on the bus and identifier length of [target] when it is not there already, or when where
     * it is has become unknown. The switch cannot be cancelled half-way, and the new bus counts only after the
     * adapter confirmed it: a failure leaves the bus unknown, so the next request starts here again and can never
     * go out on the bus of the previous one.
     */
    private suspend fun selectBus(target: EcuAddress) {
        val p = profile ?: throw LinkException(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        when (target.bus) {
            CanBus.HS_CAN -> {
                val wanted = wantedProtocol(target)
                if (activeBus == CanBus.HS_CAN && activeProtocol == wanted) return
                switching { enterHighSpeed(wanted, p) }
            }
            CanBus.SECOND_CAN -> {
                if (activeBus == CanBus.SECOND_CAN) return
                if (!p.supportsMsCan) {
                    throw BusUnavailableException(CoreMessages.SECOND_BUS_ADAPTER.text())
                }
                // Found silent a moment ago: nothing is sent to the adapter, which stays where it is.
                val known = secondBus
                if (known != null && known.bitRate == null && clock() - secondBusMeasuredAt < SECOND_BUS_RETRY_MS) {
                    throw BusUnavailableException(SILENT_SECOND_BUS)
                }
                switching { enterSecondBus(p) }
            }
        }
    }

    private suspend fun switching(block: suspend () -> Unit) {
        activeBus = null
        addressing.invalidate() // a preset change may reset headers, filters and flow control
        withContext(NonCancellable) { block() }
    }

    /**
     * Pins 6/14 with the preset [wanted] (`STP 33`-`36` on STN chips, `ATTP` elsewhere: neither is stored as the
     * adapter's default; an adapter without `ATTP` gets `ATSP`, which it may store, the car's own protocol in any
     * case), or the automatic search when no protocol was found yet. The adapter must report the
     * preset back before the bus counts as switched.
     */
    private suspend fun enterHighSpeed(wanted: BusProtocol?, p: AdapterProfile) {
        if (wanted == null) {
            required("ATSP0")
        } else {
            val preset = STN_PRESET[wanted]
            if (p.supportsStCommands && preset != null) {
                required("STP$preset")
                confirm("STPR", preset.toString())
                if (bitRateChanged) restorePresetBitRate(wanted)
            } else {
                if (!optional("ATTP${wanted.elmCode}")) required("ATSP${wanted.elmCode}")
                confirm("ATDPN", wanted.elmCode.toString())
            }
        }
        activeProtocol = wanted
        activeBus = CanBus.HS_CAN
        channel.note("Adapter on pins 6/14" + (wanted?.let { ": ${it.label}" } ?: ", protocol search"))
    }

    /**
     * After `STPBR` was used for pins 3/11: whether a rate set that way stays when the preset changes is not
     * documented, so the rate of the high-speed preset is asked back and, when it is not the preset's own, set.
     * A rate that cannot be put right fails the switch.
     */
    private suspend fun restorePresetBitRate(wanted: BusProtocol) {
        val expected = bitRateOf(wanted) ?: return
        fun off(rate: Int) = kotlin.math.abs(rate - expected) > expected / 100
        val actual = reportedBitRate()
        if (actual == null) {
            channel.note("Adapter cannot report its bit rate (STPBRR): the rate of ${wanted.label} is not verified", Direction.ERROR)
            return
        }
        if (!off(actual)) return
        channel.note("Adapter reports $actual bit/s on ${wanted.label}: setting $expected", Direction.ERROR)
        required("STPBR$expected")
        val again = reportedBitRate()
        if (again == null || off(again)) {
            throw LinkException("The adapter runs at ${again ?: actual} bit/s after a switch to ${wanted.label}")
        }
    }

    /**
     * Asks the adapter which preset it is on. An answer other than [expected] fails the switch. An adapter that
     * cannot answer the question (`?`) is believed, with a note, unless [mustAnswer]: on pins 3/11 nothing is
     * taken on trust.
     */
    private suspend fun confirm(question: String, expected: String, mustAnswer: Boolean = false) {
        val reply = cmd(question, COMMAND_TIMEOUT_MS)
        if (!reply.promptSeen) throw LinkException(CoreMessages.ADAPTER_NO_ANSWER.text(question))
        val answer = reply.lines.lastOrNull()?.trim()?.uppercase().orEmpty()
        if (answer == "?" || answer.isEmpty()) {
            if (mustAnswer) throw LinkException("The adapter does not report its preset ($question): the switch to $expected is not verified")
            channel.note("Adapter cannot report its preset ($question): the switch is not verified", Direction.ERROR)
            return
        }
        // ATDPN prefixes an automatically found protocol with A.
        if (answer.removePrefix("A") != expected && answer != expected) {
            throw LinkException("The adapter reports preset $answer after a switch to $expected")
        }
    }

    /**
     * Pins 3/11. `STP 53` selects that transceiver; the bit rate is the one [measureSecondBus] heard traffic at
     * (measured once per connection, a silent result is tried again after [SECOND_BUS_RETRY_MS]). Whenever the bus
     * turns out not to be usable the adapter goes back to pins 6/14 before the error is reported.
     */
    private suspend fun enterSecondBus(p: AdapterProfile) {
        bitRateChanged = true
        val preset = cmd("STP$SECOND_BUS_PRESET", COMMAND_TIMEOUT_MS)
        if (!preset.promptSeen) throw LinkException(CoreMessages.ADAPTER_NO_ANSWER.text("STP $SECOND_BUS_PRESET"))
        if (!isOk(preset)) {
            profile = p.copy(supportsMsCan = false)
            info = info?.copy(canBuses = setOf(CanBus.HS_CAN))
            backToHighSpeed(p)
            throw BusUnavailableException(CoreMessages.SECOND_BUS_PRESET_REJECTED.text(SECOND_BUS_PRESET, preset.lines))
        }
        var rate = secondBus?.bitRate
        if (rate == null) {
            // Receive only: no acknowledge and no error frames, whatever the bit rate of the bus turns out to be.
            if (!optional("STCMM0")) {
                backToHighSpeed(p)
                throw BusUnavailableException(
                    "The adapter cannot listen to pins 3 and 11 without transmitting (STCMM 0 refused): their bit rate " +
                        "was not measured and nothing was sent there",
                )
            }
            val heard = measureSecondBus()
            secondBus = heard
            secondBusMeasuredAt = clock()
            rate = heard.bitRate
            if (rate == null) {
                backToHighSpeed(p)
                throw BusUnavailableException(SILENT_SECOND_BUS)
            }
        }
        // STPBR never fails: for a rate it cannot make, the adapter takes the closest one (OBDLink MX protocol
        // commands). So the rate it really runs at is asked back, or, when it cannot say, proved by listening.
        required("STPBR$rate")
        val actual = reportedBitRate()
        if (actual == null) {
            verifyRateByListening(rate, p)
        } else if (kotlin.math.abs(actual - rate) > rate / 100) {
            backToHighSpeed(p)
            throw LinkException(CoreMessages.SECOND_BUS_RATE_MISMATCH.text(actual, rate))
        }
        try {
            confirm("STPR", SECOND_BUS_PRESET.toString(), mustAnswer = true)
        } catch (e: LinkException) {
            backToHighSpeed(p)
            throw e
        }
        activeBus = CanBus.SECOND_CAN
        channel.note("Adapter on pins 3/11 at ${rate / 1000} kbit/s (${if (rate == MS_CAN_BIT_RATE) "MS-CAN" else "second high-speed CAN"})")
    }

    /** `STPBRR`: the bit rate the adapter runs at, null when it does not answer with a number. */
    private suspend fun reportedBitRate(): Int? =
        cmd("STPBRR", COMMAND_TIMEOUT_MS).takeIf { it.promptSeen }?.lines?.lastOrNull()?.trim()?.toIntOrNull()

    /**
     * For an adapter that cannot report its bit rate: valid frames heard in receive-only mode at the present
     * setting prove that it matches the bus. Without them nothing is sent on pins 3/11.
     */
    private suspend fun verifyRateByListening(rate: Int, p: AdapterProfile) {
        val frames = if (optional("STCMM0")) {
            val reply = monitor("STMA", SECOND_BUS_LISTEN_MS)
            if (!reply.promptSeen) throw LinkException("The adapter did not leave monitoring (STMA)")
            reply.lines.mapNotNull { ElmResponseParser.parseMonitored(it) }.size
        } else {
            0
        }
        channel.note("The adapter does not report its bit rate (STPBRR): $frames valid frame(s) heard at ${rate / 1000} kbit/s")
        if (frames < MIN_HEARD_FRAMES) {
            backToHighSpeed(p)
            throw BusUnavailableException(CoreMessages.SECOND_BUS_RATE_UNVERIFIED.text(rate / 1000))
        }
    }

    /**
     * Listens on pins 3/11 at each of [SECOND_BUS_RATES] for [SECOND_BUS_LISTEN_MS], silently, and returns the
     * first rate at which at least [MIN_HEARD_FRAMES] valid frames arrived. A receiver at the wrong rate sees no
     * valid frame, so traffic proves the rate; no traffic at any rate gives a null rate.
     */
    private suspend fun measureSecondBus(): BusActivity {
        var listened = 0L
        for (rate in SECOND_BUS_RATES) {
            required("STPBR$rate")
            val reply = monitor("STMA", SECOND_BUS_LISTEN_MS)
            listened += SECOND_BUS_LISTEN_MS
            if (!reply.promptSeen) throw LinkException("The adapter did not leave monitoring (STMA)")
            val frames = reply.lines.mapNotNull { ElmResponseParser.parseMonitored(it) }
            channel.note("Pins 3/11 at ${rate / 1000} kbit/s: ${frames.size} valid frame(s) heard")
            if (frames.size >= MIN_HEARD_FRAMES) {
                return BusActivity(CanBus.SECOND_CAN, rate, frames.size, frames.map { it.id }.toSet(), listened)
            }
        }
        return BusActivity(CanBus.SECOND_CAN, null, 0, emptySet(), listened)
    }

    /** Back to pins 6/14 after pins 3/11 proved unusable; when even that fails the bus stays unknown. */
    private suspend fun backToHighSpeed(p: AdapterProfile) {
        try {
            enterHighSpeed(protocol, p)
        } catch (e: LinkException) {
            channel.note("Adapter not back on pins 6/14 yet: ${e.message}", Direction.ERROR)
        }
    }

    private fun bitRateOf(proto: BusProtocol): Int? = when (proto) {
        BusProtocol.CAN_11_500, BusProtocol.CAN_29_500 -> 500_000
        BusProtocol.CAN_11_250, BusProtocol.CAN_29_250, BusProtocol.J1939 -> 250_000
        else -> null
    }

    /**
     * A request longer than one CAN frame (7 bytes, 6 with extended addressing) needs ISO 15765-2 segmentation on
     * the way out, which an ELM327 cannot do: only STN chips send it, with `STPX` (OBDLink FRPM rev. F, 8.6). Such a
     * request is refused before anything is sent when the adapter cannot segment it, or the unit needs extended
     * addressing (not tried with `STPX` here).
     */
    private fun checkLength(target: EcuAddress, payload: ByteArray) {
        if (payload.size <= SINGLE_FRAME_MAX) {
            if (target.extendedAddress != null && payload.size > SINGLE_FRAME_MAX - 1) throw LinkException(CoreMessages.LONG_REQUEST_ADAPTER.text(payload.size))
            return
        }
        if (profile?.supportsStCommands != true || target.extendedAddress != null || protocol?.isCan == false) {
            throw LinkException(CoreMessages.LONG_REQUEST_ADAPTER.text(payload.size))
        }
    }

    /** One request/answer round with prompt and restart checks; errors are left to [checkErrors]. */
    private suspend fun exchange(payload: ByteArray, idleMs: Long): ParsedReply {
        // STPX takes the header set with ATSH and turns transmit segmentation on for this message only.
        val text = if (payload.size > SINGLE_FRAME_MAX) "STPX d:${payload.toHex("")}" else payload.toHex("")
        val reply = cmd(text, idleMs, SEARCH_BUDGET_MS)
        if (!reply.promptSeen) {
            throw LinkException("Adapter did not finish answering ${payload.toHex()} within $idleMs ms; it will be resynchronized before the next request")
        }
        resetReason(reply.lines.joinToString("\n"), reply.echoed && echoOffVerified)?.let { adapterRestarted(it, payload) }
        if (protocol == null && activeBus == CanBus.HS_CAN) refreshProtocol()
        val parsed = ElmResponseParser.parse(reply.lines, parseProtocol())
        if (parseProtocol()?.isCan == true && !parsed.hasData && parsed.other.isNotEmpty() && parsed.other.all { looksHeaderless(it, payload) }) {
            adapterRestarted("answer without CAN headers", payload)
        }
        if (ElmStatus.STOPPED in parsed.statuses) channel.markDirty()
        if (parsed.other.isNotEmpty()) channel.note("Unparsed line(s): ${parsed.other}", Direction.ERROR)
        return parsed
    }

    private fun adapterRestarted(reason: String, payload: ByteArray): Nothing {
        needsReinit = true
        channel.markDirty()
        channel.note("Adapter restart detected ($reason)", Direction.ERROR)
        throw LinkException(
            "The adapter restarted ($reason, power dip?) and lost its settings: the answer to ${payload.toHex()} is unusable. " +
                "It is re-initialized before the next request",
        )
    }

    /** A data line printed with headers off: the service's positive (sid + 0x40) or negative (7F sid) answer. */
    private fun looksHeaderless(line: String, payload: ByteArray): Boolean {
        val hex = line.filter { it != ' ' }
        if (hex.length < 2 || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) return false
        val sid = payload[0].toInt() and 0xFF
        val first = hex.substring(0, 2).toInt(16)
        return first == sid + 0x40 || (first == 0x7F && hex.length >= 4 && hex.substring(2, 4).toInt(16) == sid)
    }

    private fun checkErrors(parsed: ParsedReply, payload: ByteArray) {
        parsed.firstError?.let { err ->
            if (!parsed.hasData || err != ElmStatus.DATA_ERROR && err != ElmStatus.RX_ERROR) throw LinkException(errorText(err, payload))
            channel.note("Ignoring corrupted line(s): $err", Direction.ERROR)
        }
    }

    private fun canRetryBufferFull(target: EcuAddress, payload: ByteArray): Boolean {
        val proto = parseProtocol()
        if (proto != null && !proto.isCan) return false
        if (!isRepeatable(payload)) return false
        val p = profile ?: return false
        return addressing.usesExplicitFlowControl(target, extendedBusFor(target), p) && addressing.raiseStmin()
    }

    private fun collect(
        parsed: ParsedReply,
        target: EcuAddress,
        sid: Int,
        firstRound: Boolean,
        finals: MutableMap<Int?, MutableList<EcuResponse>>,
        waiting: MutableSet<Int?>,
    ) {
        for (m in toResponses(parsed, target)) {
            // After a re-send, the ECUs that already answered answer again: keep their first answer.
            if (!firstRound && m.sourceId !in waiting) continue
            if (isPending(m.payload, sid)) {
                if (m.sourceId !in finals) waiting += m.sourceId
            } else if (!firstRound && isBusy(m.payload, sid)) {
                // "Busy, repeat request" to a request repeated while the unit was still working: keep waiting.
                channel.note("ECU ${m.sourceId?.toString(16) ?: "?"} is busy with the first request (7F ${sid.toString(16).uppercase()} 21)")
            } else {
                waiting -= m.sourceId
                finals.getOrPut(m.sourceId) { ArrayList() } += m
            }
        }
    }

    private suspend fun configureCan(target: EcuAddress, payload: ByteArray, options: RequestOptions, p: AdapterProfile) {
        val extended = extendedBusFor(target)
        for (setting in addressing.plan(target, payload, options.timeoutMs, extended, p)) {
            val cur = profile ?: p
            // Unknown from the moment it is written until the adapter says OK: a request cancelled in between
            // must not leave the old value remembered while the adapter already has the new one.
            addressing.forget(setting.key)
            val reply = cmd(setting.command, COMMAND_TIMEOUT_MS)
            val ok = reply.promptSeen && reply.lines.any { it.equals("OK", ignoreCase = true) }
            if (ok) {
                addressing.applied(setting)
                continue
            }
            when (setting.key) {
                ElmSetting.Key.TIMEOUT -> {
                    channel.note("Adapter rejected ${setting.command}: keeping its default timeout", Direction.ERROR)
                    profile = cur.copy(supportsTimeout = false)
                }
                ElmSetting.Key.RECEIVE_FILTER -> {
                    channel.note("Adapter rejected ${setting.command}: filtering responses in software", Direction.ERROR)
                    profile = cur.copy(supportsReceiveFilter = false)
                }
                ElmSetting.Key.PRIORITY -> {
                    channel.note("Adapter rejected ${setting.command}", Direction.ERROR)
                    profile = cur.copy(supportsCanPriority = false)
                }
                ElmSetting.Key.FC_HEADER, ElmSetting.Key.FC_DATA, ElmSetting.Key.FC_MODE -> {
                    if (setting.value != "0") {
                        profile = cur.copy(supportsFlowControl = false)
                        throw LinkException("Adapter rejected ${setting.command}: cannot reach ECU 0x${target.requestId.toString(16)} (no flow control support)")
                    }
                    channel.note("Adapter rejected ${setting.command}", Direction.ERROR)
                }
                ElmSetting.Key.EXT_ADDRESS, ElmSetting.Key.EXT_RX -> {
                    if (setting.key == ElmSetting.Key.EXT_ADDRESS && setting.value == ElmAddressing.OFF) {
                        // Never used extended addressing, or cannot: nothing to turn off.
                        channel.note("Adapter rejected ${setting.command}", Direction.INFO)
                        addressing.applied(setting)
                        continue
                    }
                    if (setting.command.startsWith("STCAF") && cur.supportsStAddressingFormat) {
                        // An STN firmware without STCAF still has the ELM327 commands: plan again with those.
                        channel.note("Adapter rejected ${setting.command}: using ATCEA/ATCER instead", Direction.ERROR)
                        val elmStyle = cur.copy(supportsStAddressingFormat = false)
                        profile = elmStyle
                        addressing.invalidate()
                        return configureCan(target, payload, options, elmStyle)
                    }
                    profile = cur.copy(supportsExtendedAddressing = false)
                    throw LinkException(
                        "Adapter rejected ${setting.command}: cannot reach ECU 0x${target.requestId.toString(16)} (no CAN extended addressing)",
                    )
                }
                ElmSetting.Key.HEADER -> throw LinkException("Adapter rejected ${setting.command}")
            }
        }
    }

    /** Converts parsed frames/lines to responses, filtering out senders other than the expected one. */
    private fun toResponses(parsed: ParsedReply, target: EcuAddress): List<EcuResponse> {
        val out = ArrayList<EcuResponse>()
        if (parsed.canFrames.isNotEmpty()) {
            val extended = extendedBusFor(target)
            val resolved = runCatching { ElmAddressing.resolve(target, extended) }.getOrNull()
            val expected = resolved?.responseId?.takeIf { resolved.functional.not() }
            var frames = if (expected == null) parsed.canFrames else parsed.canFrames.filter { it.id == expected }
            if (frames.size != parsed.canFrames.size) channel.note("Dropped ${parsed.canFrames.size - frames.size} frame(s) from unexpected senders")
            target.extendedAddress?.let { ext ->
                // With headers on, the adapter prints the address byte before the ISO-TP PCI: check and remove it.
                val addressed = frames.filter { it.data.isNotEmpty() && (it.data[0].toInt() and 0xFF) == ext.response }
                if (addressed.size != frames.size) channel.note("Dropped ${frames.size - addressed.size} frame(s) without extended address ${ext.response.toString(16)}")
                frames = addressed.map { CanFrame(it.id, it.data.copyOfRange(1, it.data.size)) }
            }
            val result = IsoTpReassembler.reassemble(frames)
            for (inc in result.incomplete) {
                val text = "Incomplete multi-frame answer from 0x${inc.sourceId.toString(16)}: ${inc.receivedLength} of ${inc.expectedLength} bytes (${inc.reason})"
                if (resolved?.functional == false && result.messages.none { it.sourceId == inc.sourceId }) {
                    throw IncompleteAnswerException("$text. Flow control not accepted by the ECU, or the adapter stopped listening too early")
                }
                channel.note(text, Direction.ERROR)
            }
            result.messages.forEach { out += EcuResponse(it.sourceId, it.payload) }
        }
        parsed.serialMessages.forEach { out += EcuResponse(it.source, it.data) }
        return out
    }

    private fun isPending(payload: ByteArray, sid: Int): Boolean =
        payload.size >= 3 && (payload[0].toInt() and 0xFF) == 0x7F && (payload[1].toInt() and 0xFF) == sid && (payload[2].toInt() and 0xFF) == 0x78

    private fun isBusy(payload: ByteArray, sid: Int): Boolean =
        payload.size >= 3 && (payload[0].toInt() and 0xFF) == 0x7F && (payload[1].toInt() and 0xFF) == sid && (payload[2].toInt() and 0xFF) == 0x21

    private suspend fun refreshProtocol() {
        val reply = cmd("ATDPN", COMMAND_TIMEOUT_MS)
        if (!reply.promptSeen) {
            protocol = null
            activeProtocol = null
            return
        }
        // "6" (fixed) or "A6" (found by automatic search); "A0"/"0" = not determined yet.
        val code = reply.lines.lastOrNull()?.trim()?.uppercase()
        protocolUndetermined = code == "0" || code == "A0"
        protocol = when {
            code.isNullOrEmpty() || code.length > 2 || ElmResponseParser.statusOf(code) != null -> null
            else -> BusProtocol.fromElmCode(code.last()).takeIf { it != BusProtocol.UNKNOWN }
        }
        activeProtocol = protocol
        protocol?.let { channel.note("Protocol: ${it.label}") }
    }

    /** `ATRV`: exactly one answer line like `12.4V`, between 5 and 20 V; anything else is null. */
    private suspend fun readVoltageLocked(): Double? {
        val reply = cmd("ATRV", COMMAND_TIMEOUT_MS)
        if (!reply.promptSeen) return null
        resetReason(reply.lines.joinToString("\n"), reply.echoed && echoOffVerified)?.let {
            needsReinit = true
            channel.note("Adapter restart detected in the ATRV answer ($it)", Direction.ERROR)
            return null
        }
        val line = reply.lines.singleOrNull()?.trim() ?: return null
        if (!VOLTAGE.matches(line)) return null
        return line.dropLast(1).toDoubleOrNull()?.takeIf { it in MIN_VOLTAGE..MAX_VOLTAGE }
    }

    private fun isOk(reply: ElmReply) = reply.lines.any { it.equals("OK", ignoreCase = true) }

    private suspend fun required(command: String) {
        val reply = cmd(command, COMMAND_TIMEOUT_MS)
        if (!reply.promptSeen) throw LinkException(CoreMessages.ADAPTER_NO_ANSWER.text(command))
        if (!isOk(reply)) throw LinkException("Adapter rejected $command: ${reply.lines}")
    }

    private suspend fun optional(command: String): Boolean {
        val reply = cmd(command, COMMAND_TIMEOUT_MS)
        val ok = reply.promptSeen && isOk(reply)
        if (!ok) channel.note("Adapter does not support $command" + if (reply.promptSeen) "" else " (no prompt)", Direction.INFO)
        return ok
    }

    /** One identity answer, or null for `?`, a status line or a missed prompt (never a guess from late text). */
    private suspend fun identityLine(command: String): String? {
        val reply = cmd(command, COMMAND_TIMEOUT_MS)
        if (!reply.promptSeen) return null
        return reply.lines.firstOrNull()?.takeIf { it != "?" && ElmResponseParser.statusOf(it) == null }
    }

    private fun errorText(status: ElmStatus, payload: ByteArray): String = when (status) {
        ElmStatus.UNABLE_TO_CONNECT -> "No vehicle bus (UNABLE TO CONNECT): check the ignition"
        ElmStatus.BUS_INIT_ERROR -> "Bus initialization failed (BUS INIT: ERROR)"
        ElmStatus.CAN_ERROR -> "CAN error: wrong bus speed or wiring"
        ElmStatus.BUFFER_FULL -> "Adapter buffer full: answer to ${payload.toHex()} lost"
        ElmStatus.STOPPED -> "Adapter stopped while answering ${payload.toHex()}"
        ElmStatus.UNKNOWN_COMMAND -> "Adapter rejected request ${payload.toHex()} (?)"
        else -> "Adapter error $status for ${payload.toHex()}"
    }

    companion object {
        /** The longest request an ISO 15765-2 single frame carries with normal addressing. */
        const val SINGLE_FRAME_MAX = 7

        /** How long the `ATZ` banner may take (slow clones and Wi-Fi adapters: about 2 s). */
        const val RESET_TIMEOUT_MS = 3000L
        const val COMMAND_TIMEOUT_MS = 1000L
        /** Adapter note when the search at connection found no bus; dropped once a later search finds one. */
        const val NO_BUS_NOTE = "No vehicle bus detected (UNABLE TO CONNECT): is the ignition on?"
        /** Idle timeout of the init `0100`. */
        const val SEARCH_TIMEOUT_MS = 10_000L
        /** Service 01 PID 00: the request every OBD-II car answers, used to find the protocol. */
        private val SEARCH_REQUEST = byteArrayOf(0x01, 0x00)
        /** Total silence tolerated while the adapter reports a protocol search in progress. */
        const val SEARCH_BUDGET_MS = 20_000L
        const val MIN_IDLE_TIMEOUT_MS = 500L
        /** Waited beyond the adapter's own timeout: serial and wireless delay before its `NO DATA` arrives. */
        const val ADAPTER_MARGIN_MS = 300L
        /** `ATST FF`: 255 x 4 ms. */
        const val LONGEST_ADAPTER_TIMEOUT_MS = 1020L
        /** ISO 14229-2 P2* (enhanced response timing): how long an ECU may stay silent after a pending notice. */
        const val PENDING_BUDGET_MS = 5000L
        /** One listening window for a late answer. */
        const val PENDING_LISTEN_MS = 1000L
        /** Listening windows in which a unit may keep saying it is busy before the request fails. */
        const val MAX_PENDING_WINDOWS = 30
        /** Times a read-only request is sent again after a pending notice. */
        const val MAX_PENDING_REASKS = 3
        /** Pause before asking again through an adapter that cannot listen. */
        const val PENDING_RETRY_DELAY_MS = 1000L
        /** STN preset for pins 3/11: ISO 15765, 11-bit, 125 kbit/s unless `STPBR` says otherwise. */
        const val SECOND_BUS_PRESET = 53
        const val MS_CAN_BIT_RATE = 125_000
        /** Bit rates tried on pins 3/11: Ford MS-CAN, Ford HS2-CAN, and the other ISO 15765-4 rate. */
        val SECOND_BUS_RATES = listOf(MS_CAN_BIT_RATE, 500_000, 250_000)
        /** Listening time per rate: body buses repeat their frames every 10-100 ms. */
        const val SECOND_BUS_LISTEN_MS = 400L
        const val MIN_HEARD_FRAMES = 2
        /** A silent result is measured again after this long (ignition switched on in the meantime). */
        const val SECOND_BUS_RETRY_MS = 30_000L
        const val RESTORE_BUDGET_MS = 2500L
        const val SILENT_SECOND_BUS =
            "No CAN traffic on pins 3 and 11 at 125, 500 or 250 kbit/s: nothing was transmitted there. The car has no " +
                "second bus on the diagnostic connector, or it is asleep (ignition off)"
        private val STN_PRESET = mapOf(
            BusProtocol.CAN_11_500 to 33, BusProtocol.CAN_29_500 to 34,
            BusProtocol.CAN_11_250 to 35, BusProtocol.CAN_29_250 to 36,
        )
        private val EXTENDED_TWIN = mapOf(
            BusProtocol.CAN_11_500 to BusProtocol.CAN_29_500,
            BusProtocol.CAN_11_250 to BusProtocol.CAN_29_250,
        )
        private val STANDARD_TWIN = EXTENDED_TWIN.entries.associate { (standard, extended) -> extended to standard }
        /** Silence that proves the adapter has finished printing. */
        const val SETTLE_MS = 150L
        const val RESYNC_ATTEMPTS = 4
        const val MIN_VOLTAGE = 5.0
        const val MAX_VOLTAGE = 20.0
        private val VOLTAGE = Regex("^\\d{1,2}(\\.\\d{1,2})?V$", RegexOption.IGNORE_CASE)
        private val BANNER = Regex("ELM327\\s*v?\\d", RegexOption.IGNORE_CASE)

        /**
         * Requests that only read, so asking again after `7F <sid> 78` is safe: exactly the requests the write
         * guard lets through without a permit ([ReadOnlyServices]), one list for both decisions.
         */
        fun isRepeatable(payload: ByteArray): Boolean = payload.isNotEmpty() && ReadOnlyServices.isReadOnly(payload)
    }
}

/** A multi-frame answer of which only a part arrived. */
class IncompleteAnswerException(message: String) : LinkException(message)
