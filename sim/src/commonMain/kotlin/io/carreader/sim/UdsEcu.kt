package io.carreader.sim

/** A UDS DTC as stored in the ECU: 3-byte code (SAE 2 bytes + failure type) and ISO 14229 status byte. */
data class SimUdsDtc(val code: String, val failureType: Int = 0x00, val status: Int = 0x2F) {
    val dtc3: Int get() = (dtcCode(code) shl 8) or (failureType and 0xFF)
}

/**
 * One stored snapshot record of a fault: its record number and the (identifier, data) pairs, in the order the unit
 * sends them (ISO 14229-1 DTCSnapshotRecord).
 */
data class SimSnapshot(val record: Int, val fields: List<Pair<Int, ByteArray>>)

/**
 * ISO 14229 read services plus ClearDiagnosticInformation for one ECU.
 *
 * - 0x10 01/03: default / extended session (`50 xx 00 32 01 F4`); 02 (programming) → 0x22.
 * - 0x3E 00: tester present; the suppress-positive-response bit (0x80) is honoured for 0x10 and 0x3E.
 * - 0x22: one or more DIDs from [dids] (static) and [extraDids] (computed per read, e.g. live values);
 *   unknown DID → 0x31; a DID in [extendedSessionDids] read in the default session → 0x31.
 * - 0x21: KWP2000 ReadDataByLocalIdentifier from [localIds] (Toyota); unknown identifier → 0x31, a unit
 *   without local identifiers → 0x11.
 * - 0x19 01 / 02 / 0A: DTC count, DTCs by status mask, all DTCs.
 * - 0x19 03 / 04 / 06: snapshot identification, snapshot records by DTC ([snapshots], keyed by the 3-byte DTC;
 *   record 0xFF = all, an unknown DTC or record → 0x31) and extended data ([extendedData], the bytes after the
 *   DTC and status). With [snapshotIdentification] false, 0x19 03 → 0x12. A clear erases both.
 * - 0x14 FFFFFF (or a group): clears [dtcs]; refused with [clearRefusal] when it is set.
 * - with [kwpStatusRequest], the unit keeps its fault memory the KWP2000 way: 0x19 → 0x11 and
 *   `18 <kwpStatusRequest> FF 00` → `58 <count> (<hi> <lo> <status>)*`; another status request → 0x12.
 * - a DID in [refusedDids] → 0x33 securityAccessDenied (a unit behind a secure gateway or locked);
 * - with [refuseDtcReads], 0x19 → 0x33 (a gateway that blocks fault memory access);
 * - 0x2E: refused in the default session (0x7F); in the extended one a DID of [writableDids] is stored and read
 *   back by 0x22, any other DID gets 0x33. With [codingLogin], the DID [codingLogin] names is refused with 0x24
 *   (requestSequenceError) until F198 and F199 were written in the same extended session, as VW units do; a coding
 *   of another length than the stored one gets 0x13. With [dropWrites] the unit answers positively and keeps nothing.
 * - 0x31, 0x27: refused, 0x7F in the default session, 0x33 in the extended one.
 * - anything else → 0x11.
 *
 * Response pending: [pendingCount] `7F <sid> 78` messages precede each answer in the same exchange;
 * the first [pendingRepeats] requests get ONLY `7F <sid> 78` (the answer comes on a later re-send),
 * which exercises a driver that must re-issue the request.
 *
 * Deferred answers, what a slow real unit does: the first [deferredAnswers] requests get `7F <sid> 78` at once and
 * the answer later, unasked ([lateAnswers]), after [latePendingNotices] further notices. An adapter that waits
 * for pending answers delivers it in the same exchange; one that gave up only shows it to a listener. While the
 * answer is outstanding the unit is busy: the same request again gets `7F <sid> 21` (busyRepeatRequest,
 * [busyAnswers] counts them) [busyBeforeDone] times, after which the unit has finished unheard and answers anew.
 */
class UdsEcu(
    val dids: Map<Int, ByteArray> = emptyMap(),
    val extraDids: Map<Int, () -> ByteArray> = emptyMap(),
    val localIds: Map<Int, () -> ByteArray> = emptyMap(),
    val extendedSessionDids: Set<Int> = emptySet(),
    val refusedDids: Set<Int> = emptySet(),
    val refuseDtcReads: Boolean = false,
    dtcs: List<SimUdsDtc> = emptyList(),
    val availabilityMask: Int = 0xFF,
    val kwpStatusRequest: Int? = null,
    var pendingCount: Int = 0,
    var pendingRepeats: Int = 0,
    var deferredAnswers: Int = 0,
    var latePendingNotices: Int = 0,
    var busyBeforeDone: Int = 1,
    /** 0x14 is refused with this NRC in every session (the Audi Q5 2020 engine answered `7F 14 11`, also in 03). */
    val clearRefusal: Int? = null,
    val writableDids: Set<Int> = emptySet(),
    /** The DID that needs the VW coding login (F198 then F199) first, e.g. 0x0600. */
    val codingLogin: Int? = null,
    val dropWrites: Boolean = false,
    snapshots: Map<Int, List<SimSnapshot>> = emptyMap(),
    extendedData: Map<Int, ByteArray> = emptyMap(),
    val snapshotIdentification: Boolean = true,
) : EcuBehavior {
    val snapshots = snapshots.toMutableMap()
    val extendedData = extendedData.toMutableMap()
    private val written = HashMap<Int, ByteArray>()
    private var loginWorkshop = false
    private var loginDate = false

    /** Every positive 0x2E, as "DID=hex", in order. */
    val writes = ArrayList<String>()
    private var late: ByteArray? = null
    private var lateSid = 0
    private var noticesLeft = 0
    private var busyLeft = 0

    /** `7F <sid> 21` answers given to a request repeated while the unit was still working. */
    var busyAnswers = 0
        private set

    val dtcs = dtcs.toMutableList()
    var session = 0x01
        private set
    var clearCount = 0
        private set

    override fun accepts(request: ByteArray): Boolean = request.isNotEmpty() && request.u8(0) !in 0x01..0x0A

    override fun respond(request: ByteArray): List<ByteArray> {
        val sid = request.u8(0)
        if (late != null && sid != 0x3E) {
            if (busyLeft > 0) {
                busyLeft--
                busyAnswers++
                return listOf(negative(sid, Nrcs.BUSY_REPEAT_REQUEST))
            }
            late = null // finished and sent its answer while nobody listened
        }
        if (deferredAnswers > 0 && sid != 0x3E) {
            deferredAnswers--
            late = answer(request) ?: return emptyList()
            lateSid = sid
            noticesLeft = latePendingNotices
            busyLeft = busyBeforeDone
            return listOf(negative(sid, Nrcs.RESPONSE_PENDING))
        }
        if (pendingRepeats > 0 && sid != 0x3E) {
            pendingRepeats--
            return listOf(negative(sid, Nrcs.RESPONSE_PENDING))
        }
        val answer = answer(request) ?: return emptyList()
        if (sid == 0x3E || pendingCount == 0) return listOf(answer)
        return List(pendingCount) { negative(sid, Nrcs.RESPONSE_PENDING) } + listOf(answer)
    }

    override fun lateAnswers(): List<ByteArray> {
        val answer = late ?: return emptyList()
        if (noticesLeft > 0) {
            noticesLeft--
            return listOf(negative(lateSid, Nrcs.RESPONSE_PENDING))
        }
        late = null
        return listOf(answer)
    }

    private fun answer(request: ByteArray): ByteArray? {
        val sid = request.u8(0)
        return when (sid) {
            0x10 -> sessionControl(request)
            0x3E -> {
                if (request.size != 2) return negative(sid, Nrcs.INCORRECT_LENGTH)
                if (request.u8(1) and 0x80 != 0) null else bytesOf(0x7E, request.u8(1))
            }
            0x22 -> readData(request)
            0x21 -> readLocalData(request)
            0x19 -> when {
                refuseDtcReads -> negative(sid, Nrcs.SECURITY_ACCESS_DENIED)
                kwpStatusRequest != null -> negative(sid, Nrcs.SERVICE_NOT_SUPPORTED)
                else -> readDtcInformation(request)
            }
            0x18 -> readKwpDtcs(request)
            0x14 -> {
                if (request.size != 4) return negative(sid, Nrcs.INCORRECT_LENGTH)
                clearRefusal?.let { return negative(sid, it) }
                dtcs.clear()
                snapshots.clear()
                extendedData.clear()
                clearCount++
                bytesOf(0x54)
            }
            0x2E -> writeData(request)
            0x31, 0x27 ->
                negative(sid, if (session == 0x01) Nrcs.SERVICE_NOT_SUPPORTED_IN_SESSION else Nrcs.SECURITY_ACCESS_DENIED)
            else -> negative(sid, Nrcs.SERVICE_NOT_SUPPORTED)
        }
    }

    private fun writeData(request: ByteArray): ByteArray {
        if (session == 0x01) return negative(0x2E, Nrcs.SERVICE_NOT_SUPPORTED_IN_SESSION)
        if (request.size < 4) return negative(0x2E, Nrcs.INCORRECT_LENGTH)
        val did = (request.u8(1) shl 8) or request.u8(2)
        val data = request.copyOfRange(3, request.size)
        if (did !in writableDids) return negative(0x2E, Nrcs.SECURITY_ACCESS_DENIED)
        if (did == codingLogin && !(loginWorkshop && loginDate)) return negative(0x2E, Nrcs.REQUEST_SEQUENCE_ERROR)
        val current = written[did] ?: dids[did]
        if (did == codingLogin && current != null && current.size != data.size) return negative(0x2E, Nrcs.INCORRECT_LENGTH)
        if (did == 0xF198) loginWorkshop = true
        if (did == 0xF199) loginDate = true
        writes += "${did.toString(16).uppercase().padStart(4, '0')}=" + data.joinToString("") { (it.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0') }
        if (!dropWrites) written[did] = data
        return bytesOf(0x6E) + did.u16()
    }

    private fun sessionControl(request: ByteArray): ByteArray? {
        if (request.size != 2) return negative(0x10, Nrcs.INCORRECT_LENGTH)
        val sub = request.u8(1) and 0x7F
        val suppress = request.u8(1) and 0x80 != 0
        return when (sub) {
            0x01, 0x03 -> {
                if (sub != session) { loginWorkshop = false; loginDate = false }
                session = sub
                if (suppress) null else bytesOf(0x50, sub, 0x00, 0x32, 0x01, 0xF4)
            }
            0x02 -> negative(0x10, Nrcs.CONDITIONS_NOT_CORRECT)
            else -> negative(0x10, Nrcs.SUB_FUNCTION_NOT_SUPPORTED)
        }
    }

    private fun readData(request: ByteArray): ByteArray {
        if (request.size < 3 || (request.size - 1) % 2 != 0) return negative(0x22, Nrcs.INCORRECT_LENGTH)
        var out = bytesOf(0x62)
        for (i in 1 until request.size step 2) {
            val did = (request.u8(i) shl 8) or request.u8(i + 1)
            if (did in refusedDids) return negative(0x22, Nrcs.SECURITY_ACCESS_DENIED)
            if (did in extendedSessionDids && session == 0x01) return negative(0x22, Nrcs.REQUEST_OUT_OF_RANGE)
            val data = extraDids[did]?.invoke() ?: written[did] ?: dids[did] ?: return negative(0x22, Nrcs.REQUEST_OUT_OF_RANGE)
            out += did.u16() + data
        }
        return out
    }

    private fun readLocalData(request: ByteArray): ByteArray {
        if (localIds.isEmpty()) return negative(0x21, Nrcs.SERVICE_NOT_SUPPORTED)
        if (request.size != 2) return negative(0x21, Nrcs.INCORRECT_LENGTH)
        val data = localIds[request.u8(1)]?.invoke() ?: return negative(0x21, Nrcs.REQUEST_OUT_OF_RANGE)
        return bytesOf(0x61, request.u8(1)) + data
    }

    private fun readDtcInformation(request: ByteArray): ByteArray {
        if (request.size < 2) return negative(0x19, Nrcs.INCORRECT_LENGTH)
        return when (request.u8(1)) {
            0x01 -> {
                if (request.size != 3) return negative(0x19, Nrcs.INCORRECT_LENGTH)
                val n = dtcs.count { it.status and request.u8(2) != 0 }
                bytesOf(0x59, 0x01, availabilityMask, 0x01, (n shr 8) and 0xFF, n and 0xFF)
            }
            0x02 -> {
                if (request.size != 3) return negative(0x19, Nrcs.INCORRECT_LENGTH)
                records(dtcs.filter { it.status and availabilityMask and request.u8(2) != 0 }, 0x02)
            }
            0x0A -> records(dtcs, 0x0A)
            0x03 -> {
                if (!snapshotIdentification) return negative(0x19, Nrcs.SUB_FUNCTION_NOT_SUPPORTED)
                var out = bytesOf(0x59, 0x03)
                for ((dtc, list) in snapshots) for (snap in list) out += bytesOf((dtc shr 16) and 0xFF, (dtc shr 8) and 0xFF, dtc and 0xFF, snap.record)
                out
            }
            0x04, 0x06 -> {
                if (request.size != 6) return negative(0x19, Nrcs.INCORRECT_LENGTH)
                val dtc = (request.u8(2) shl 16) or (request.u8(3) shl 8) or request.u8(4)
                val record = request.u8(5)
                val stored = dtcs.firstOrNull { it.dtc3 == dtc } ?: return negative(0x19, Nrcs.REQUEST_OUT_OF_RANGE)
                var out = bytesOf(0x59, request.u8(1), (dtc shr 16) and 0xFF, (dtc shr 8) and 0xFF, dtc and 0xFF, stored.status and 0xFF)
                if (request.u8(1) == 0x06) return out + (extendedData[dtc] ?: ByteArray(0))
                val list = snapshots[dtc].orEmpty().filter { record == 0xFF || it.record == record }
                if (record != 0xFF && list.isEmpty()) return negative(0x19, Nrcs.REQUEST_OUT_OF_RANGE)
                for (snap in list) {
                    out += bytesOf(snap.record, snap.fields.size)
                    for ((did, data) in snap.fields) out += did.u16() + data
                }
                out
            }
            else -> negative(0x19, Nrcs.SUB_FUNCTION_NOT_SUPPORTED)
        }
    }

    private fun readKwpDtcs(request: ByteArray): ByteArray {
        val statusRequest = kwpStatusRequest ?: return negative(0x18, Nrcs.SERVICE_NOT_SUPPORTED)
        if (refuseDtcReads) return negative(0x18, Nrcs.SECURITY_ACCESS_DENIED)
        if (request.size != 4) return negative(0x18, Nrcs.INCORRECT_LENGTH)
        if (request.u8(1) != statusRequest) return negative(0x18, Nrcs.SUB_FUNCTION_NOT_SUPPORTED)
        var out = bytesOf(0x58, dtcs.size)
        for (d in dtcs) out += bytesOf((d.dtc3 shr 16) and 0xFF, (d.dtc3 shr 8) and 0xFF, d.status and 0xFF)
        return out
    }

    private fun records(list: List<SimUdsDtc>, sub: Int): ByteArray {
        var out = bytesOf(0x59, sub, availabilityMask)
        for (d in list) out += bytesOf((d.dtc3 shr 16) and 0xFF, (d.dtc3 shr 8) and 0xFF, d.dtc3 and 0xFF, d.status and 0xFF)
        return out
    }
}
