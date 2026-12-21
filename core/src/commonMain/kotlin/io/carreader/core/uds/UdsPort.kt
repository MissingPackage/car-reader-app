package io.carreader.core.uds

import io.carreader.core.link.EcuAddress
import io.carreader.core.text.CoreMessages

/** UDS diagnostic sessions (ISO 14229-1 0x10). Programming (0x02) is intentionally absent: no flashing. */
enum class UdsSession(val id: Int) { DEFAULT(0x01), EXTENDED(0x03) }

/** Why the extended session is opened on a unit: the only two reasons this app accepts. */
enum class SessionReason(val text: String) {
    /** The table row being read says it is answered in the extended session only. */
    DECLARED_BY_TABLE("the data row declares it"),

    /** The unit answered 0x7F or 0x7E: service or sub-function not supported in the active session. */
    REQUESTED_BY_UNIT("the unit answered that the active session does not allow the read"),

    /** The unit refused to clear its fault memory (0x14) in the default session; the clear itself is guarded. */
    CLEAR_REFUSED("the unit refused to clear its fault memory in the default session"),

    /** A long coding is read and written in the extended session; the write itself is guarded. */
    CODING("the long coding is written in the extended session"),
}

/**
 * A UDS DTC record from ReadDTCInformation 0x19 sub-function 0x02. [status] holds only the bits the unit says it
 * implements (its availability mask); [rawStatus] is the byte as the unit sent it, which is what gets written
 * down before a fault memory is cleared.
 */
data class UdsDtcRecord(val dtc: Int, val status: Int, val rawStatus: Int = status) {
    /** High 16 bits as SAE J2012 code ("P0301"), low byte = failure type. */
    val failureType: Int get() = dtc and 0xFF
}

/** One KWP2000 fault record: a 2-byte code in SAE J2012 layout and the unit's status byte (ISO 14230-3). */
data class KwpDtcRecord(val dtc: Int, val status: Int)

/** ISO 14229 negative response, with the NRC name for logs and UI. */
class NegativeResponseException(val serviceId: Int, val nrc: Int) :
    Exception(CoreMessages.NEGATIVE_RESPONSE.text(serviceId.toString(16), nrc.toString(16), Nrc.name(nrc)))

/** The ECU did not answer at all. */
class NoResponseException(val target: EcuAddress) : Exception(CoreMessages.NO_RESPONSE.text(target.requestId.toString(16)))

object Nrc {
    private val names = mapOf(
        0x10 to "generalReject",
        0x11 to "serviceNotSupported",
        0x12 to "subFunctionNotSupported",
        0x13 to "incorrectMessageLengthOrInvalidFormat",
        0x14 to "responseTooLong",
        0x21 to "busyRepeatRequest",
        0x22 to "conditionsNotCorrect",
        0x24 to "requestSequenceError",
        0x31 to "requestOutOfRange",
        0x33 to "securityAccessDenied",
        0x35 to "invalidKey",
        0x36 to "exceedNumberOfAttempts",
        0x37 to "requiredTimeDelayNotExpired",
        0x72 to "generalProgrammingFailure",
        0x78 to "requestCorrectlyReceivedResponsePending",
        0x7E to "subFunctionNotSupportedInActiveSession",
        0x7F to "serviceNotSupportedInActiveSession",
    )
    fun name(nrc: Int): String = names[nrc] ?: "unknown"
}

/**
 * Port: UDS client bound to one link. Read services plus ClearDiagnosticInformation and WriteDataByIdentifier,
 * which the gated link refuses outside WriteGuard (and the second only for the identifiers the guard approved).
 * RoutineControl (0x31), SecurityAccess (0x27) and programming are not part of it.
 */
interface UdsClient {
    suspend fun startSession(target: EcuAddress, session: UdsSession)

    /**
     * Opens the extended session on [target] for [reason]. Clients that track sessions ([SessionTrackingUdsClient])
     * send `10 03` only when the unit is not in that session already; a plain client sends it every time.
     */
    suspend fun enterExtendedSession(target: EcuAddress, reason: SessionReason) = startSession(target, UdsSession.EXTENDED)

    /**
     * Hands [target] back in the default session. Tracking clients send `10 01` only to a unit they opened the
     * extended session on.
     */
    suspend fun leaveExtendedSession(target: EcuAddress) = startSession(target, UdsSession.DEFAULT)

    suspend fun testerPresent(target: EcuAddress)

    /** 0x22: returns the data after the 2-byte DID echo. */
    suspend fun readDataByIdentifier(target: EcuAddress, did: Int): ByteArray

    /**
     * KWP2000 0x21 ReadDataByLocalIdentifier (1-byte identifier), answered on CAN by Toyota units: returns the
     * data after the 1-byte echo. Clients that cannot send it refuse it as "service not supported".
     */
    suspend fun readDataByLocalIdentifier(target: EcuAddress, localId: Int): ByteArray =
        throw NegativeResponseException(0x21, 0x11)

    /** 0x19 0x02 with [statusMask]. */
    suspend fun readDtcsByStatus(target: EcuAddress, statusMask: Int = 0xFF): List<UdsDtcRecord>

    /**
     * KWP2000 0x18 ReadDiagnosticTroubleCodesByStatus, all groups: what a unit that does not know UDS 0x19 is
     * asked instead. Clients that cannot send it refuse it as "service not supported".
     */
    suspend fun readKwpDtcs(target: EcuAddress): List<KwpDtcRecord> = throw NegativeResponseException(0x18, 0x11)

    /**
     * 0x2E WriteDataByIdentifier. Must run inside WriteGuard.execute with a permit for [did] on [target]; the gate
     * refuses it otherwise. Never repeated by the client: a write whose answer was lost may have happened.
     */
    suspend fun writeDataByIdentifier(target: EcuAddress, did: Int, data: ByteArray): Unit = throw NegativeResponseException(0x2E, 0x11)

    /**
     * 0x19 0x03 reportDTCSnapshotIdentification: every (3-byte DTC, snapshot record number) pair the unit holds.
     * Clients that cannot send it refuse it as "sub-function not supported".
     */
    suspend fun readDtcSnapshotIdentification(target: EcuAddress): List<Pair<Int, Int>> =
        throw NegativeResponseException(0x19, 0x12)

    /**
     * 0x19 0x04 reportDTCSnapshotRecordByDTCNumber for the 3-byte [dtc]; [record] 0xFF asks for every record.
     * Returns the positive response after `59 04`: the DTC, its status byte, then the records as the unit sent them
     * (parsed by [io.carreader.core.history.SnapshotParser], which needs the length of each data identifier).
     */
    suspend fun readDtcSnapshotRecords(target: EcuAddress, dtc: Int, record: Int = 0xFF): ByteArray =
        throw NegativeResponseException(0x19, 0x12)

    /**
     * 0x19 0x06 reportDTCExtDataRecordByDTCNumber for the 3-byte [dtc]; [record] 0xFF asks for every record.
     * Returns the positive response after `59 06`: the DTC, its status byte, then (record number, data)* whose
     * lengths only the maker's description gives.
     */
    suspend fun readDtcExtendedData(target: EcuAddress, dtc: Int, record: Int = 0xFF): ByteArray =
        throw NegativeResponseException(0x19, 0x12)

    /** 0x14 with group 0xFFFFFF (all). Must run inside WriteGuard.execute. */
    suspend fun clearDiagnosticInformation(target: EcuAddress, group: Int = 0xFFFFFF)
}
