package io.carreader.core.link

/**
 * Port: an adapter driver that delivers diagnostic requests to ECUs and returns their reassembled responses.
 * ELM327/STN is the first implementation; J2534 or native CAN interfaces can implement it later.
 *
 * Concurrency: [request] is atomic. Implementations serialize calls (a mutex covering header/filter setup AND
 * the exchange), so concurrent callers can never send a payload to an address set up by another caller.
 *
 * Addressing scope: ISO 15765-4 CAN (11/29 bit, normal and extended addressing), Ford MS-CAN on adapters that
 * support it, and the default OBD functional address on K-line/J1850. Physical KWP2000 on K-line and VW TP2.0
 * still need an addressing extension of [EcuAddress] before brand modules can reach those ECUs.
 *
 * Payloads never include transport framing (no ISO-TP PCI, no CAN header): a request is the service id plus
 * its parameters (e.g. `01 0C`), a response is the positive or negative response (e.g. `41 0C 1A F8`).
 */
interface DiagnosticLink {
    /** Opens the transport and initializes the adapter (reset, echo off, protocol search...). */
    suspend fun initialize(): AdapterInfo

    /** The bus protocol the adapter settled on. Null before the first successful exchange. */
    val busProtocol: BusProtocol?

    val adapterInfo: AdapterInfo?

    /**
     * Sends [payload] to [target] and returns one [EcuResponse] per answering ECU (functional requests can get
     * several). An empty list means no ECU answered ("NO DATA"). Implementations reassemble multi-frame
     * responses and wait through UDS "response pending" (7F xx 78) negative responses.
     */
    suspend fun request(target: EcuAddress, payload: ByteArray, options: RequestOptions = RequestOptions()): List<EcuResponse>

    /** Battery voltage measured at the OBD connector (pin 16), or null if the adapter cannot measure it. */
    suspend fun readBatteryVoltage(): Double?

    /**
     * Looks for the car's OBD protocol once more when none was found yet (ignition off at connection) and returns
     * it, or null when no bus answered. Exactly one search: callers decide whether and when to try again, so a car
     * without a live bus does not cost one slow search per request. Returns [busProtocol] at once when it is known.
     */
    suspend fun searchProtocol(): BusProtocol? = busProtocol

    /**
     * Listens to [bus] for about [durationMs] without transmitting anything and reports the traffic seen, or null
     * when the adapter cannot monitor a bus. On [CanBus.HS_CAN] it tells a connector wired to a production bus
     * (frames arrive unasked) from one behind a gateway (silence until the tester speaks). On [CanBus.SECOND_CAN]
     * it also measures the bit rate, because pins 3 and 11 carry different buses on different cars.
     */
    suspend fun listen(bus: CanBus = CanBus.HS_CAN, durationMs: Long = DEFAULT_LISTEN_MS): BusActivity? = null

    /**
     * What the last measurement of the bus on pins 3 and 11 found ([BusActivity.bitRate] null = no traffic at any
     * rate, so nothing was transmitted there); null while it has not been measured in this connection.
     */
    val secondBusActivity: BusActivity? get() = null

    suspend fun close()

    companion object {
        const val DEFAULT_LISTEN_MS = 300L
    }
}

/**
 * What passive listening on a CAN bus showed: nothing is transmitted to obtain it. [bitRate] is the rate the
 * frames were received at (null when no frame arrived at any rate tried); [ids] are the identifiers seen.
 */
data class BusActivity(
    val bus: CanBus,
    val bitRate: Int?,
    val frames: Int,
    val ids: Set<Int>,
    val listenedMs: Long,
) {
    /** No frame arrived unasked: the connector is behind a gateway (or the bus is asleep). */
    val quiet: Boolean get() = frames == 0
}

data class RequestOptions(
    val timeoutMs: Long = 2000,
    /** Expect a single answering ECU: lets the driver stop early. */
    val singleResponse: Boolean = false,
    /**
     * Wait as long as the adapter can: its own adaptive timing off and its longest timeout. For the second probe
     * of a unit that stayed silent, which a slow unit behind a gateway may only seem to be.
     */
    val patient: Boolean = false,
)

/**
 * Where a request goes. [requestId] is the CAN identifier (11 or 29 bit) used on CAN buses; on K-line/J1850
 * buses the driver maps the default functional address itself and ignores the ids.
 * [responseId] is the expected reply id, null to accept any.
 *
 * [bus] is the physical CAN bus: the diagnostic bus on pins 6/14 (every car), or Ford's second bus on pins 3/11,
 * which only some adapters can switch to ([AdapterInfo.canBuses]) and whose bit rate the driver measures first.
 * [extendedId] marks a 29-bit identifier. Both identifier lengths share one bus, so a 29-bit target is reachable
 * on a car whose OBD protocol uses 11-bit identifiers: the driver switches the preset to the 29-bit one and back.
 * [extendedAddress] is set for ECUs that use ISO 15765-2 extended (or mixed) addressing, where the first data
 * byte of every CAN frame is an address (e.g. Toyota's body sub-units behind 0x750).
 */
data class EcuAddress(
    val requestId: Int,
    val responseId: Int? = null,
    val extendedId: Boolean = false,
    val bus: CanBus = CanBus.HS_CAN,
    val extendedAddress: CanExtendedAddress? = null,
) {
    init {
        require(extendedAddress == null || !extendedId) { "Extended addressing is supported on 11-bit CAN only" }
        require(bus == CanBus.HS_CAN || !extendedId) { "The bus on pins 3 and 11 is addressed with 11-bit identifiers" }
    }

    companion object {
        /** ISO 15765-4 functional broadcast for OBD-II on 11-bit CAN. */
        val OBD_FUNCTIONAL = EcuAddress(0x7DF)
        /** Engine ECU, physical addressing on 11-bit CAN. */
        val OBD_ENGINE = EcuAddress(0x7E0, 0x7E8)
    }
}

/** The CAN buses an OBD connector can carry. */
enum class CanBus {
    /** ISO 15765-4 diagnostic CAN on pins 6 and 14 (500 or 250 kbit/s): every CAN car. */
    HS_CAN,

    /**
     * Ford's second CAN bus on pins 3 and 11, 11-bit identifiers: MS-CAN at 125 kbit/s on older models (body and
     * cluster units), a second high-speed bus at 500 kbit/s (HS2-CAN) on newer ones. A driver never transmits on it
     * before it has heard valid frames at one bit rate: a frame sent at the wrong rate disturbs every unit on the bus.
     */
    SECOND_CAN,
}

/**
 * ISO 15765-2 extended addressing: the first data byte of each frame to the ECU is [target]; the ECU's frames
 * start with [response] (the tester address 0xF1 in the standard "extended" format, the same byte as [target]
 * in "mixed"-style schemes such as Toyota's).
 */
data class CanExtendedAddress(val target: Int, val response: Int = TESTER) {
    init {
        require(target in 0..0xFF && response in 0..0xFF) { "Extended addresses are one byte" }
    }

    companion object {
        /** The scan tool's default address. */
        const val TESTER = 0xF1
    }
}

/** One ECU's answer. [sourceId] is the CAN id of the sender when known (e.g. 0x7E8). */
class EcuResponse(val sourceId: Int?, val payload: ByteArray) {
    val isNegative: Boolean get() = payload.isNotEmpty() && (payload[0].toInt() and 0xFF) == 0x7F
    override fun toString(): String = "EcuResponse(${sourceId?.toString(16)}: ${payload.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }})"
}

/** The 12 ELM327 protocol codes (AT SP h), plus UNKNOWN for adapters that report something else. */
enum class BusProtocol(val elmCode: Char, val label: String, val isCan: Boolean, val extendedId: Boolean = false) {
    J1850_PWM('1', "SAE J1850 PWM 41.6k", false),
    J1850_VPW('2', "SAE J1850 VPW 10.4k", false),
    ISO_9141_2('3', "ISO 9141-2 5-baud init", false),
    KWP_5BAUD('4', "ISO 14230-4 KWP 5-baud init", false),
    KWP_FAST('5', "ISO 14230-4 KWP fast init", false),
    CAN_11_500('6', "ISO 15765-4 CAN 11-bit 500k", true),
    CAN_29_500('7', "ISO 15765-4 CAN 29-bit 500k", true, true),
    CAN_11_250('8', "ISO 15765-4 CAN 11-bit 250k", true),
    CAN_29_250('9', "ISO 15765-4 CAN 29-bit 250k", true, true),
    J1939('A', "SAE J1939 CAN 29-bit 250k", true, true),
    USER1('B', "USER1 CAN", true),
    USER2('C', "USER2 CAN", true),
    UNKNOWN('?', "Unknown", false);

    companion object {
        fun fromElmCode(code: Char): BusProtocol = entries.firstOrNull { it.elmCode == code.uppercaseChar() } ?: UNKNOWN
    }
}

/** What the adapter is and can do, discovered at init. Drives feature gating (e.g. writes need [certified]). */
data class AdapterInfo(
    val identity: String,
    val firmware: String?,
    val chip: AdapterChip,
    val supportsStCommands: Boolean,
    val supportsVoltage: Boolean,
    val supportsHeaders: Boolean,
    /** Allowed to perform mutating operations (genuine STN/OBDLink-class adapters). */
    val certified: Boolean,
    val notes: List<String> = emptyList(),
    /** CAN buses the adapter can reach: always pins 6/14, pins 3/11 only on adapters wired for them. */
    val canBuses: Set<CanBus> = setOf(CanBus.HS_CAN),
)

enum class AdapterChip { ELM327_GENUINE, STN, ELM327_CLONE, SIMULATOR, UNKNOWN }

open class LinkException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The bus a request was meant for is not usable on this car (no traffic on it at any bit rate, or the adapter
 * cannot listen to it without transmitting): nothing was sent. Units on it are reported as not reachable.
 */
class BusUnavailableException(message: String) : LinkException(message)
