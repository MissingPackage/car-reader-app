package io.carreader.core.uds

import io.carreader.core.guard.GatedDiagnosticLink

import io.carreader.core.guard.ReadOnlyServices
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.EcuResponse
import io.carreader.core.link.RequestOptions
import io.carreader.core.util.toHex
import io.carreader.core.util.u8
import kotlinx.coroutines.delay

/** The ECU answered, but the answer does not fit the request (wrong service id, wrong echo, too short). */
class UdsProtocolException(message: String) : Exception(message)

/**
 * Optional capability of a [UdsClient]: a copy of the client that waits at most [timeoutMs] per request.
 * Brand modules use it to probe for absent ECUs quickly; clients without it are used as they are.
 */
interface UdsTimeoutAdjustable {
    fun withTimeout(timeoutMs: Long): UdsClient

    /**
     * A copy of the client that asks the adapter to wait as long as it can ([RequestOptions.patient]): the second
     * probe of a unit that did not answer the quick one.
     */
    fun patiently(): UdsClient = withTimeout(PATIENT_TIMEOUT_MS)

    companion object {
        /** The adapter's longest wait (ATST FF, 1020 ms) and some margin. */
        const val PATIENT_TIMEOUT_MS = 1_200L
    }
}

/**
 * ISO 14229-1 client over a [DiagnosticLink]. Physical requests only, one answering ECU per request.
 * Read services plus ClearDiagnosticInformation and WriteDataByIdentifier (which the gated link refuses outside
 * WriteGuard). RoutineControl and SecurityAccess are deliberately not implemented.
 */
class DefaultUdsClient(
    private val link: GatedDiagnosticLink,
    private val timeoutMs: Long = 2000,
    /** Retries when "response pending" (0x78) or "busy, repeat request" (0x21) still reaches this layer. */
    private val maxRetries: Int = 3,
    private val busyRetryDelayMs: Long = 100,
    /** Every request with [RequestOptions.patient]. */
    private val patient: Boolean = false,
) : UdsClient, UdsTimeoutAdjustable {

    override fun withTimeout(timeoutMs: Long): UdsClient = DefaultUdsClient(link, timeoutMs, maxRetries, busyRetryDelayMs, patient)

    override fun patiently(): UdsClient =
        DefaultUdsClient(link, maxOf(timeoutMs, UdsTimeoutAdjustable.PATIENT_TIMEOUT_MS), maxRetries, busyRetryDelayMs, patient = true)

    override suspend fun startSession(target: EcuAddress, session: UdsSession) {
        val response = exchange(target, byteArrayOf(SID_SESSION.toByte(), session.id.toByte()))
        expectEcho(response, 1, session.id, "session")
    }

    override suspend fun testerPresent(target: EcuAddress) {
        val response = exchange(target, byteArrayOf(SID_TESTER_PRESENT.toByte(), 0x00))
        expectEcho(response, 1, 0x00, "tester present sub-function")
    }

    override suspend fun readDataByIdentifier(target: EcuAddress, did: Int): ByteArray {
        val response = exchange(target, byteArrayOf(SID_READ_DID.toByte(), (did shr 8).toByte(), did.toByte()))
        if (response.size < 3) throw UdsProtocolException("Response to 22 ${did.toString(16)} too short: ${response.toHex()}")
        val echo = (response.u8(1) shl 8) or response.u8(2)
        if (echo != (did and 0xFFFF)) {
            throw UdsProtocolException("Response echoes DID ${echo.toString(16)}, expected ${did.toString(16)}")
        }
        return response.copyOfRange(3, response.size)
    }

    override suspend fun readDataByLocalIdentifier(target: EcuAddress, localId: Int): ByteArray {
        require(localId in 0..0xFF) { "Local identifier must be one byte: $localId" }
        val response = exchange(target, byteArrayOf(SID_READ_LOCAL_ID.toByte(), localId.toByte()))
        expectEcho(response, 1, localId, "local identifier")
        return response.copyOfRange(2, response.size)
    }

    override suspend fun readDtcsByStatus(target: EcuAddress, statusMask: Int): List<UdsDtcRecord> {
        val response = exchange(target, byteArrayOf(SID_READ_DTC.toByte(), REPORT_DTC_BY_STATUS_MASK.toByte(), statusMask.toByte()))
        expectEcho(response, 1, REPORT_DTC_BY_STATUS_MASK, "ReadDTCInformation sub-function")
        return parseDtcRecords(response)
    }

    override suspend fun readDtcSnapshotIdentification(target: EcuAddress): List<Pair<Int, Int>> {
        val response = exchange(target, byteArrayOf(SID_READ_DTC.toByte(), REPORT_SNAPSHOT_IDENTIFICATION.toByte()))
        expectEcho(response, 1, REPORT_SNAPSHOT_IDENTIFICATION, "ReadDTCInformation sub-function")
        val out = ArrayList<Pair<Int, Int>>()
        var i = 2
        while (i + 4 <= response.size) {
            out += ((response.u8(i) shl 16) or (response.u8(i + 1) shl 8) or response.u8(i + 2)) to response.u8(i + 3)
            i += 4
        }
        return out
    }

    override suspend fun readDtcSnapshotRecords(target: EcuAddress, dtc: Int, record: Int): ByteArray =
        readByDtcNumber(target, REPORT_SNAPSHOT_BY_DTC, dtc, record)

    override suspend fun readDtcExtendedData(target: EcuAddress, dtc: Int, record: Int): ByteArray =
        readByDtcNumber(target, REPORT_EXTENDED_DATA_BY_DTC, dtc, record)

    /** `19 <sub> <DTC> <record>`; the answer must echo the sub-function and the DTC. Returns what follows `59 <sub>`. */
    private suspend fun readByDtcNumber(target: EcuAddress, sub: Int, dtc: Int, record: Int): ByteArray {
        val request = byteArrayOf(
            SID_READ_DTC.toByte(), sub.toByte(), (dtc shr 16).toByte(), (dtc shr 8).toByte(), dtc.toByte(), record.toByte(),
        )
        val response = exchange(target, request)
        expectEcho(response, 1, sub, "ReadDTCInformation sub-function")
        if (response.size < 6) throw UdsProtocolException("ReadDTCInformation ${sub.toString(16)} response too short: ${response.toHex()}")
        val echoed = (response.u8(2) shl 16) or (response.u8(3) shl 8) or response.u8(4)
        if (echoed != (dtc and 0xFFFFFF)) {
            throw UdsProtocolException("Response echoes DTC ${echoed.toString(16)}, expected ${dtc.toString(16)}")
        }
        return response.copyOfRange(2, response.size)
    }

    override suspend fun readKwpDtcs(target: EcuAddress): List<KwpDtcRecord> {
        var refused: NegativeResponseException? = null
        // 0x00: identified 2-byte codes with status, the standard request; 0x02 is what some makers answer instead.
        for (statusRequest in KWP_STATUS_REQUESTS) {
            val response = try {
                exchange(target, byteArrayOf(SID_KWP_READ_DTC.toByte(), statusRequest.toByte(), (KWP_ALL_GROUPS shr 8).toByte(), KWP_ALL_GROUPS.toByte()))
            } catch (e: NegativeResponseException) {
                if (e.nrc == 0x12 || e.nrc == 0x31) { refused = e; continue }
                throw e
            }
            return parseKwpDtcRecords(response)
        }
        throw refused ?: NegativeResponseException(SID_KWP_READ_DTC, 0x11)
    }

    override suspend fun writeDataByIdentifier(target: EcuAddress, did: Int, data: ByteArray) {
        require(did in 0..0xFFFF) { "Data identifier must be two bytes: $did" }
        val response = exchange(target, byteArrayOf(SID_WRITE_DID.toByte(), (did shr 8).toByte(), did.toByte()) + data)
        if (response.size < 3 || ((response.u8(1) shl 8) or response.u8(2)) != did) {
            throw UdsProtocolException("Response ${response.toHex()} does not echo DID ${did.toString(16)}")
        }
    }

    override suspend fun clearDiagnosticInformation(target: EcuAddress, group: Int) {
        exchange(
            target,
            byteArrayOf(SID_CLEAR_DTC.toByte(), (group shr 16).toByte(), (group shr 8).toByte(), group.toByte()),
        )
    }

    /** Sends [payload], returns the positive response (service id + 0x40 first). */
    private suspend fun exchange(target: EcuAddress, payload: ByteArray): ByteArray {
        val sid = payload.u8(0)
        var attempt = 0
        while (true) {
            val responses = link.request(target, payload, RequestOptions(timeoutMs = timeoutMs, singleResponse = true, patient = patient))
            val response = pick(target, responses) ?: throw NoResponseException(target)
            val data = response.payload
            if (data.isEmpty()) throw NoResponseException(target)
            if (data.u8(0) == NEGATIVE_RESPONSE) {
                if (data.size < 3) throw UdsProtocolException("Truncated negative response: ${data.toHex()}")
                if (data.u8(1) != sid) {
                    throw UdsProtocolException("Negative response for service ${data.u8(1).toString(16)}, expected ${sid.toString(16)}")
                }
                val nrc = data.u8(2)
                // Never re-send a state-changing request: only reads are repeated. A session change is not one
                // (the gate passes it once, for a stated reason).
                val repeatable = ReadOnlyServices.isReadOnly(payload)
                if (repeatable && (nrc == NRC_RESPONSE_PENDING || nrc == NRC_BUSY_REPEAT) && attempt < maxRetries) {
                    attempt++
                    if (nrc == NRC_BUSY_REPEAT) delay(busyRetryDelayMs)
                    continue
                }
                throw NegativeResponseException(sid, nrc)
            }
            if (data.u8(0) != sid + POSITIVE_OFFSET) {
                throw UdsProtocolException("Unexpected response ${data.toHex()} to service ${sid.toString(16)}")
            }
            return data
        }
    }

    private fun pick(target: EcuAddress, responses: List<EcuResponse>): EcuResponse? {
        if (responses.isEmpty()) return null
        // Adapters without a hardware receive filter can pass other ECUs' traffic: never attribute it to the target.
        val candidates = responses.filter { target.responseId == null || it.sourceId == null || it.sourceId == target.responseId }
        if (candidates.isEmpty()) return null
        // A final answer wins over a pending notice that slipped through the driver.
        return candidates.firstOrNull { !isPending(it) } ?: candidates.first()
    }

    private fun isPending(r: EcuResponse): Boolean =
        r.payload.size >= 3 && r.payload.u8(0) == NEGATIVE_RESPONSE && r.payload.u8(2) == NRC_RESPONSE_PENDING

    private fun expectEcho(response: ByteArray, index: Int, expected: Int, what: String) {
        if (response.size <= index) throw UdsProtocolException("Response ${response.toHex()} lacks the $what echo")
        if (response.u8(index) != (expected and 0xFF)) {
            throw UdsProtocolException("Response ${response.toHex()} echoes $what ${response.u8(index).toString(16)}, expected ${expected.toString(16)}")
        }
    }

    companion object {
        const val SID_SESSION = 0x10
        const val SID_CLEAR_DTC = 0x14
        const val SID_READ_DTC = 0x19
        const val SID_READ_LOCAL_ID = 0x21
        const val SID_READ_DID = 0x22
        const val SID_WRITE_DID = 0x2E
        const val SID_TESTER_PRESENT = 0x3E
        const val REPORT_DTC_BY_STATUS_MASK = 0x02
        const val REPORT_SNAPSHOT_IDENTIFICATION = 0x03
        const val REPORT_SNAPSHOT_BY_DTC = 0x04
        const val REPORT_EXTENDED_DATA_BY_DTC = 0x06
        private val KWP_STATUS_REQUESTS = listOf(0x00, 0x02)
        private const val NEGATIVE_RESPONSE = 0x7F
        private const val POSITIVE_OFFSET = 0x40
        private const val NRC_BUSY_REPEAT = 0x21
        private const val NRC_RESPONSE_PENDING = 0x78

        /**
         * Parses a positive 0x59 0x02 response: `59 02 <availability mask> (<DTC hi> <DTC mid> <DTC lo> <status>)*`.
         * A trailing incomplete record (some ECUs pad or truncate) is ignored.
         *
         * The availability mask names the status bits the unit implements. A bit it does not implement carries no
         * information whatever its value, so it is cleared from every status: a unit without "confirmed" must not
         * show confirmed faults. A mask of zero (units that leave the byte empty) is taken as "not stated".
         */
        fun parseDtcRecords(response: ByteArray): List<UdsDtcRecord> {
            if (response.size < 3) throw UdsProtocolException("ReadDTCInformation response too short: ${response.toHex()}")
            val available = response.u8(2).takeIf { it != 0 } ?: 0xFF
            val records = ArrayList<UdsDtcRecord>()
            var i = 3
            while (i + 4 <= response.size) {
                val dtc = (response.u8(i) shl 16) or (response.u8(i + 1) shl 8) or response.u8(i + 2)
                val sent = response.u8(i + 3)
                records += UdsDtcRecord(dtc, sent and available, rawStatus = sent)
                i += 4
            }
            return records
        }

        const val SID_KWP_READ_DTC = 0x18
        private const val KWP_ALL_GROUPS = 0xFF00

        /**
         * Parses a positive KWP2000 0x58 response: `58 <number of DTCs> (<DTC hi> <DTC lo> <status>)*`
         * (ISO 14230-3 readDiagnosticTroubleCodesByStatus, 2-byte codes). A response whose length does not fit
         * that layout is refused rather than guessed at.
         */
        fun parseKwpDtcRecords(response: ByteArray): List<KwpDtcRecord> {
            if (response.size < 2) throw UdsProtocolException("KWP2000 DTC response too short: ${response.toHex()}")
            val count = response.u8(1)
            if (response.size - 2 != count * 3) {
                throw UdsProtocolException("KWP2000 DTC response announces $count codes but holds ${(response.size - 2) / 3}: ${response.toHex()}")
            }
            return List(count) { n ->
                val i = 2 + n * 3
                KwpDtcRecord((response.u8(i) shl 8) or response.u8(i + 1), response.u8(i + 2))
            }
        }
    }
}
