package io.carreader.core.link.elm

import io.carreader.core.link.CanExtendedAddress
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException

/** One adapter setting the driver wants: [key] groups settings that overwrite each other. */
data class ElmSetting(val key: Key, val value: String, val command: String) {
    enum class Key { EXT_ADDRESS, EXT_RX, HEADER, PRIORITY, RECEIVE_FILTER, FC_HEADER, FC_DATA, FC_MODE, TIMEOUT }
}

/**
 * Pure planner for CAN addressing and timing commands, with a cache of what the adapter currently has, so
 * `ATSH` & co. are sent only when they change. Reset it whenever the adapter is reset (`ATZ`).
 *
 * Rules (ELM327 datasheet conventions):
 * - functional 0x7DF (or 29-bit 18DB33F1): `ATAR` (automatic receive) and `ATFCSM0` (automatic flow control);
 * - physical 0x7E0-0x7E7: automatic flow control works (the adapter answers 0x7E8-0x7EF itself), receive
 *   filter `ATCRA <response id>` when known;
 * - any other physical id: explicit flow control `ATFCSH <request id>`, `ATFCSD 300000`, `ATFCSM1`, then
 *   `ATCRA <response id>`. Without it the ECU sends only the first frame of a long answer. STmin is 0
 *   (`ATFCSD300000`) until the adapter reports `BUFFER FULL`, then [RAISED_STMIN] (`ATFCSD30000A`);
 * - 29-bit: `ATCP <priority>` + `ATSH <low 24 bits>`, automatic flow control (the adapter handles 18DAF1xx).
 * - ISO 15765-2 extended addressing ([EcuAddress.extendedAddress], 11-bit only), where every frame starts with
 *   an address byte:
 *   - STN: `STCAF 2,tt` (mixed: the ECU answers with the same byte, e.g. Toyota 750/2A) or `STCAF 1,tt`
 *     (extended: the ECU answers to the tester address F1), with the STN's automatic flow control, which
 *     answers a first frame from id N on N - 8 with the address byte (OBDLink FRPM, sections 12 and 13);
 *   - ELM327: `ATCEA tt` and `ATCER rr`, and explicit flow control whose data starts with the address byte
 *     (`ATFCSD tt 30 00 00`), as in the datasheet's "Using CAN Extended Addresses" example;
 *   - every other target turns the mode off again (`STCAF 0` / `ATCEA`).
 * - timing: `ATST32` (about 200 ms, the adapter default) for OBD services 0x01-0x0A, longer for UDS/KWP
 *   requests (`ATSTFF` = about 1 s) since ECUs take longer to answer them.
 */
class ElmAddressing {
    private val current = HashMap<ElmSetting.Key, String>()

    /**
     * STmin (ISO-TP separation time, ms) the adapter asks for in its flow control frames. 0 = as fast as the
     * ECU can; raised once after `BUFFER FULL` (slow clones cannot print back-to-back frames). Survives
     * [reset]: it describes the adapter, not its settings.
     */
    var flowControlStmin: Int = 0
        private set

    /** Raises STmin after a `BUFFER FULL`. Returns false when it was already raised (do not retry again). */
    fun raiseStmin(): Boolean {
        if (flowControlStmin >= RAISED_STMIN) return false
        flowControlStmin = RAISED_STMIN
        return true
    }

    /** True when [plan] for this target uses explicit flow control (ATFCSH/ATFCSD/ATFCSM1). */
    fun usesExplicitFlowControl(target: EcuAddress, extendedBus: Boolean, profile: AdapterProfile): Boolean {
        val r = runCatching { resolve(target, extendedBus) }.getOrNull() ?: return false
        if (r.functional) return false
        if (r.extended) return needsExplicitFlowControl29(r)
        return if (target.extendedAddress != null) !profile.supportsStAddressingFormat else r.requestId !in OBD_PHYSICAL
    }

    /** Forget every cached value, then record the adapter defaults after `ATZ`. */
    fun reset() {
        current.clear()
        current[ElmSetting.Key.RECEIVE_FILTER] = AUTO
        current[ElmSetting.Key.FC_MODE] = "0"
        current[ElmSetting.Key.TIMEOUT] = "32"
        current[ElmSetting.Key.EXT_ADDRESS] = OFF
        current[ElmSetting.Key.EXT_RX] = hex2(CanExtendedAddress.TESTER)
    }

    /**
     * Forget every cached value without assuming defaults: after a protocol preset change (`STP`), which may or
     * may not keep headers, filters and flow control, every setting is sent again before the next request.
     */
    fun invalidate() {
        current.clear()
    }

    /** Record that [setting] is now active (call after the adapter answered OK). */
    fun applied(setting: ElmSetting) {
        current[setting.key] = setting.value
    }

    /** Forget one key, e.g. after the adapter rejected it, so it is retried next time. */
    fun forget(key: ElmSetting.Key) {
        current.remove(key)
    }

    /** Settings needed before sending [payload] to [target] on a CAN bus; only the ones that change. */
    fun plan(target: EcuAddress, payload: ByteArray, timeoutMs: Long, extendedBus: Boolean, profile: AdapterProfile): List<ElmSetting> {
        val wanted = ArrayList<ElmSetting>()
        val resolved = resolve(target, extendedBus)
        if (resolved.extended) {
            val id = resolved.requestId
            val priority = ((id ushr 24) and 0x1F).toString(16).uppercase().padStart(2, '0')
            val low = (id and 0xFFFFFF).toString(16).uppercase().padStart(6, '0')
            wanted += extendedOff(profile)
            if (profile.supportsCanPriority) wanted += ElmSetting(ElmSetting.Key.PRIORITY, priority, "ATCP$priority")
            wanted += ElmSetting(ElmSetting.Key.HEADER, low, "ATSH$low")
            if (needsExplicitFlowControl29(resolved)) {
                // Automatic flow control answers a 29-bit unit on its id with the last two bytes swapped (the
                // ISO 15765-4 18DA scheme). A unit outside that scheme (VW MEB 17FC00xx answering on 17FE00xx)
                // would never receive it: the flow control goes to the request id, set in full.
                val full = id.toString(16).uppercase().padStart(8, '0')
                requireFlowControl(profile, full)
                wanted += explicitFlowControl(full, "")
            } else {
                wanted += fcMode("0")
            }
            wanted += receiveFilter(if (resolved.functional) null else resolved.responseId?.let { it.toString(16).uppercase().padStart(8, '0') }, profile)
        } else if (target.extendedAddress != null && !resolved.functional) {
            wanted += extendedAddressing(resolved, target.extendedAddress, profile)
        } else {
            val id = resolved.requestId
            val header = id.toString(16).uppercase().padStart(3, '0')
            wanted += extendedOff(profile)
            wanted += ElmSetting(ElmSetting.Key.HEADER, header, "ATSH$header")
            when {
                resolved.functional -> {
                    wanted += receiveFilter(null, profile)
                    wanted += fcMode("0")
                }
                id in OBD_PHYSICAL -> {
                    wanted += fcMode("0")
                    wanted += receiveFilter(resolved.responseId?.toString(16)?.uppercase()?.padStart(3, '0'), profile)
                }
                else -> {
                    requireFlowControl(profile, header)
                    wanted += explicitFlowControl(header, "")
                    wanted += receiveFilter(resolved.responseId?.toString(16)?.uppercase()?.padStart(3, '0'), profile)
                }
            }
        }
        if (profile.supportsTimeout) {
            val st = timeoutFor(payload, timeoutMs)
            wanted += ElmSetting(ElmSetting.Key.TIMEOUT, st, "ATST$st")
        }
        return wanted.filter { current[it.key] != it.value }
    }

    private fun fcMode(mode: String) = ElmSetting(ElmSetting.Key.FC_MODE, mode, "ATFCSM$mode")

    private fun requireFlowControl(profile: AdapterProfile, header: String) {
        if (!profile.supportsFlowControl) {
            throw LinkException("Adapter cannot set CAN flow control (ATFCSH): ECU 0x$header is unreachable with it")
        }
    }

    /** `ATFCSH`, `ATFCSD [address byte] 30 00 <STmin>`, `ATFCSM1`: flow control frames sent to [header]. */
    private fun explicitFlowControl(header: String, addressByte: String): List<ElmSetting> {
        val fcData = addressByte + "3000" + hex2(flowControlStmin)
        return listOf(
            ElmSetting(ElmSetting.Key.FC_HEADER, header, "ATFCSH$header"),
            ElmSetting(ElmSetting.Key.FC_DATA, fcData, "ATFCSD$fcData"),
            fcMode("1"),
        )
    }

    private fun extendedOff(profile: AdapterProfile): ElmSetting {
        return ElmSetting(ElmSetting.Key.EXT_ADDRESS, OFF, if (profile.supportsStAddressingFormat) "STCAF0" else "ATCEA")
    }

    private fun extendedAddressing(resolved: Resolved, ext: CanExtendedAddress, profile: AdapterProfile): List<ElmSetting> {
        val header = resolved.requestId.toString(16).uppercase().padStart(3, '0')
        val tt = hex2(ext.target)
        val rx = resolved.responseId?.toString(16)?.uppercase()?.padStart(3, '0')
        val out = ArrayList<ElmSetting>()
        if (profile.supportsStAddressingFormat) {
            val format = when (ext.response) {
                ext.target -> 2
                CanExtendedAddress.TESTER -> 1
                else -> throw LinkException(
                    "ECU 0x$header answers with extended address ${hex2(ext.response)}, which the adapter's addressing formats cannot receive",
                )
            }
            out += ElmSetting(ElmSetting.Key.EXT_ADDRESS, "$format,$tt", "STCAF$format,$tt")
            out += ElmSetting(ElmSetting.Key.HEADER, header, "ATSH$header")
            out += fcMode("0")
        } else {
            if (!profile.supportsExtendedAddressing) {
                throw LinkException("Adapter cannot use CAN extended addressing (ATCEA): ECU 0x$header/$tt is unreachable with it")
            }
            requireFlowControl(profile, header)
            out += ElmSetting(ElmSetting.Key.EXT_ADDRESS, tt, "ATCEA$tt")
            out += ElmSetting(ElmSetting.Key.EXT_RX, hex2(ext.response), "ATCER${hex2(ext.response)}")
            out += ElmSetting(ElmSetting.Key.HEADER, header, "ATSH$header")
            out += explicitFlowControl(header, tt)
        }
        out += receiveFilter(rx, profile)
        return out
    }

    private fun receiveFilter(id: String?, profile: AdapterProfile): ElmSetting =
        if (id == null || !profile.supportsReceiveFilter) ElmSetting(ElmSetting.Key.RECEIVE_FILTER, AUTO, "ATAR")
        else ElmSetting(ElmSetting.Key.RECEIVE_FILTER, id, "ATCRA$id")

    /** A target after mapping 11-bit OBD ids onto 29-bit ones when the bus is extended. */
    data class Resolved(val requestId: Int, val responseId: Int?, val extended: Boolean, val functional: Boolean)

    companion object {
        const val AUTO = "auto"
        /** Extended addressing off. */
        const val OFF = "off"
        /** STmin after a BUFFER FULL: 10 ms between consecutive frames. */
        const val RAISED_STMIN = 0x0A
        val OBD_PHYSICAL = 0x7E0..0x7E7
        const val FUNCTIONAL_11 = 0x7DF
        const val FUNCTIONAL_29 = 0x18DB33F1
        /** The 11-bit OBD-II ids that [resolve] maps onto 29-bit ones on a 29-bit car. */
        val OBD_ALIASES: Set<Int> = setOf(FUNCTIONAL_11, 0x7E0, 0x7E1)

        fun resolve(target: EcuAddress, extendedBus: Boolean): Resolved {
            if (!extendedBus) {
                if (target.extendedId) throw LinkException("29-bit target 0x${target.requestId.toString(16)} on an 11-bit CAN bus")
                return Resolved(target.requestId, target.responseId, false, target.requestId == FUNCTIONAL_11)
            }
            if (target.extendedId) {
                return Resolved(target.requestId, target.responseId ?: physicalResponse29(target.requestId), true, target.requestId == FUNCTIONAL_29)
            }
            // 11-bit OBD addresses used by the OBD layer, mapped onto ISO 15765-4 29-bit normal fixed addressing.
            return when (target.requestId) {
                FUNCTIONAL_11 -> Resolved(FUNCTIONAL_29, null, true, true)
                0x7E0 -> Resolved(0x18DA10F1, 0x18DAF110, true, false)
                0x7E1 -> Resolved(0x18DA18F1, 0x18DAF118, true, false)
                else -> throw LinkException("No 29-bit mapping for 11-bit id 0x${target.requestId.toString(16)}")
            }
        }

        /** A physical 29-bit request outside the 18DA<tgt><src> scheme, whose answers the adapter cannot flow-control itself. */
        fun needsExplicitFlowControl29(r: Resolved): Boolean =
            r.extended && !r.functional && (r.requestId ushr 16) and 0xFF != 0xDA

        /** 18DA<tgt><src> → 18DA<src><tgt>. */
        private fun physicalResponse29(requestId: Int): Int? {
            if ((requestId ushr 16) and 0xFF != 0xDA) return null
            val tgt = (requestId ushr 8) and 0xFF
            val src = requestId and 0xFF
            return (requestId and 0xFFFF0000.toInt()) or (src shl 8) or tgt
        }

        private fun hex2(v: Int) = v.toString(16).uppercase().padStart(2, '0')

        /** The adapter's timeout after `ATZ`: `ATST 32`. */
        const val DEFAULT_ADAPTER_TIMEOUT_MS = 200L

        /** The time the adapter itself waits for an answer with the `ATST` value of [timeoutFor]. */
        fun adapterTimeoutMs(payload: ByteArray, timeoutMs: Long): Long = timeoutFor(payload, timeoutMs).toLong(16) * 4

        /** ATST value in 4 ms units, as two hex digits. */
        fun timeoutFor(payload: ByteArray, timeoutMs: Long): String {
            val sid = if (payload.isEmpty()) 0 else payload[0].toInt() and 0xFF
            if (sid in 0x01..0x0A) return "32"
            val units = (timeoutMs / 4).coerceIn(0x32L, 0xFFL).toInt()
            return units.toString(16).uppercase().padStart(2, '0')
        }
    }
}
