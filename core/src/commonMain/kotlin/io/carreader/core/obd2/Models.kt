package io.carreader.core.obd2

/** Where a trouble code came from. */
enum class DtcSource { STORED, PENDING, PERMANENT, ECU }

/**
 * A diagnostic trouble code in SAE J2012 display form ("P0301", "U0100").
 * [failureType] is the UDS failure-type byte (third DTC byte), null for 2-byte OBD codes.
 * [statusByte] is the UDS DTC status mask (ISO 14229 bit field), null when not reported.
 */
data class Dtc(
    val code: String,
    val source: DtcSource,
    val description: String? = null,
    val failureType: Int? = null,
    val statusByte: Int? = null,
    /** Which ECU reported it, e.g. "7E8" or "01 Engine". */
    val ecu: String? = null,
) {
    /** Where the fault stands, from the UDS status bits; null when the unit reported no status (OBD-II, KWP2000). */
    val state: DtcState? get() = statusByte?.let(DtcState::of)

    val isConfirmed: Boolean? get() = statusByte?.let { it and 0x08 != 0 }
    val isTestFailed: Boolean? get() = statusByte?.let { it and 0x01 != 0 }
    val isMilOn: Boolean? get() = statusByte?.let { it and 0x80 != 0 }
}

/**
 * One live value, decoded. [value] is null when the ECU answered but the value is not numeric (enums, bit fields).
 * [text] is the English rendering; [state] says what kind of text it is, so a UI can word it in its own language
 * without matching the English.
 */
data class LiveValue(
    val key: String,
    val name: String,
    val value: Double?,
    val unit: String,
    val text: String,
    val ecu: String? = null,
    val state: ValueState = ValueState.OK,
)

/** What a [LiveValue] is, beyond a number with a unit. */
enum class ValueState {
    /** A number with its unit, or an enumeration label from the table. */
    OK,

    /** The unit answered with its "no value" marker. */
    NOT_AVAILABLE,

    /** Outside the range its table gives: shown as read, and to be doubted. */
    OUT_OF_RANGE,

    /** The table's unit is not known to this app: the number is shown without one. */
    UNKNOWN_UNIT,

    /** A code the table's enumeration does not list. */
    UNKNOWN_CODE,

    ON, OFF, YES, NO,
}

/**
 * Where a fault stands, in the order a reader cares about. One state per code: the strongest that applies.
 * From the ISO 14229 status bits: testFailed 0x01, testFailedThisOperationCycle 0x02, pendingDTC 0x04,
 * confirmedDTC 0x08, testFailedSinceLastClear 0x20.
 */
enum class DtcState {
    /** The test is failing now (testFailed). */
    ACTIVE,

    /** Stored in the fault memory (confirmedDTC), the test is not failing at the moment. */
    CONFIRMED,

    /** Seen in this or the last driving cycle, not yet confirmed (pendingDTC or failed this cycle). */
    PENDING,

    /** Failed at some point since the memory was last cleared and passed since: it came and went. */
    HISTORIC,

    /** Listed by the unit with no fault bit set. */
    NOT_FAILED,
    ;

    companion object {
        fun of(status: Int): DtcState = when {
            status and 0x01 != 0 -> ACTIVE
            status and 0x08 != 0 -> CONFIRMED
            status and 0x06 != 0 -> PENDING
            status and 0x20 != 0 -> HISTORIC
            else -> NOT_FAILED
        }
    }
}

/** Readiness monitor (service 01 PID 01). */
data class MonitorStatus(val name: String, val supported: Boolean, val complete: Boolean)

data class ReadinessReport(
    val milOn: Boolean,
    val storedDtcCount: Int,
    val compressionIgnition: Boolean,
    val monitors: List<MonitorStatus>,
)

data class FreezeFrame(val frameIndex: Int, val triggerDtc: String?, val values: List<LiveValue>)

/** Service 09 identification. */
data class VehicleIdentification(
    val vin: String?,
    val calibrationIds: List<String> = emptyList(),
    val cvns: List<String> = emptyList(),
    val ecuNames: List<String> = emptyList(),
    /** CAN ids of the units that answered the OBD-II requests (7E8, 18DAF110...), when the bus shows them. */
    val responders: List<Int> = emptyList(),
    /**
     * Where [vin] came from when service 09 02 had none: a unit read by physical request ([VinSource]). Null when
     * the VIN came from service 09, or there is none.
     */
    val vinSource: VinSource? = null,
)

/** A VIN read from one unit with a manufacturer read service, because OBD-II service 09 02 gave none. */
data class VinSource(
    /** The id the unit answered from, e.g. 0x18DAF110. */
    val responseId: Int,
    /** The request that gave it, e.g. "22 F190" or "1A 90". */
    val request: String,
)

/** A decodable standard PID. [bytes] is the expected data length after the PID echo. */
interface PidDefinition {
    val service: Int get() = 0x01
    val pid: Int
    val key: String
    val name: String
    val unit: String
    val bytes: Int
    fun decode(data: ByteArray): LiveValue
}
