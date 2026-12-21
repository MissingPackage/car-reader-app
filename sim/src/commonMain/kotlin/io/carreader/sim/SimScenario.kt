package io.carreader.sim

import io.carreader.core.link.BusProtocol

/**
 * How the simulated adapter identifies itself and which commands it lacks.
 * [unsupported] holds command prefixes (no spaces, upper case, e.g. "ATCRA", "AT@1") answered with `?`.
 * ST commands are answered only when [sti] is set.
 */
data class SimAdapterProfile(
    val ati: String,
    val at1: String?,
    val sti: String? = null,
    val stdi: String? = null,
    val unsupported: Set<String> = emptySet(),
    /** Accepts `STP 53` (the transceiver on pins 3/11), like OBDLink MX/MX+/EX. Needs [sti]. */
    val msCan: Boolean = false,
    /**
     * Keeps listening by itself after `7F xx 78` until the final answer (STN, genuine ELM327 v2.x). A clone
     * without it prints the pending notice and gives up when its `ATST` time ends: the final answer is then seen
     * only when that time is long enough ([SimTransport.PATIENT_TIMEOUT]).
     */
    val waitsForPending: Boolean = true,
    /**
     * With adaptive timing on (`ATAT1`/`ATAT2`, the default) the adapter ends its wait before a slow unit has sent
     * every consecutive frame: only the first [adaptiveTimingKeepsFrames] frames of a long answer arrive. Null for
     * an adapter that never does this. `ATAT0` cures it.
     */
    val adaptiveTimingKeepsFrames: Int? = null,
    /**
     * A bit rate set with `STPBR` stays when the preset changes (`STP`). The OBDLink documents do not say whether
     * it does, so the driver is tested against both.
     */
    val bitRateSticks: Boolean = false,
    /**
     * Holds the whole reply to a request to the car (frames and prompt) until its `ATST` wait after the last frame
     * has ended, then delivers it [heldReplyLatencyMs] later: what a Carista EVO (STN1151 over BLE) did on an Audi
     * Q5 and a Skoda Enyaq (logs of 2026-12-20), where even a single-frame answer took the full `ATST` time plus
     * about 50 ms. Null for an adapter that prints frames as they arrive.
     */
    val heldReplyLatencyMs: Long? = null,
    /**
     * How long the automatic protocol search (`ATSP0`) takes before the adapter prints `UNABLE TO CONNECT` when no
     * bus answers. Null: at once. The ELM327 v1.5 clone of the Fiat 500 log (2026-12-21) took about 5.3 s, because
     * its search walks every protocol, the slow 5-baud K-line initialisations included.
     */
    val failedSearchMs: Long? = null,
    /** How long a successful automatic search takes before the first answer (the same clone: about 0.6 s). */
    val searchMs: Long? = null,
) {
    companion object {
        /** The app's own simulator identity: classified as SIMULATOR (certified) by the driver. */
        val SIMULATOR = SimAdapterProfile(ati = "ELM327 v2.3", at1 = "Car Reader Simulator")

        /** Behaves like an OBDLink MX+ (STN chip). Use it in tests of STN-specific paths, never in demo mode. */
        val OBDLINK_MX = SimAdapterProfile(
            ati = "ELM327 v1.4b",
            at1 = "OBDLink MX+",
            sti = "STN2255 v5.10.3",
            stdi = "OBDLink MX+ r2",
            msCan = true,
        )

        /**
         * The app's simulator with STN commands and MS-CAN, for demo cars that need the second Ford bus: still
         * classified SIMULATOR (identity text), with the STN paths of an OBDLink MX+.
         */
        val SIMULATOR_MS_CAN = SimAdapterProfile(
            ati = "ELM327 v2.3",
            at1 = "Car Reader Simulator",
            sti = "STN2255 v5.10.3",
            stdi = "OBDLink MX+ (simulated)",
            msCan = true,
        )

        /** A typical cheap "v1.5" clone: no ST commands, no AT@1, no adaptive timing, no CAN receive filter. */
        val CLONE_V15 = SimAdapterProfile(
            ati = "ELM327 v1.5",
            at1 = null,
            unsupported = setOf("AT@1", "AT@2", "ATAT", "ATCRA", "ATCP", "ATPP", "ATCSM", "ATKW"),
            waitsForPending = false,
        )

        /**
         * The ELM327 v1.5 clone of the Fiat 500 log (2026-12-21): `AT@1` answers "OBDII to RS232 Interpreter",
         * `ATCP` works, no ST commands; a failed automatic search takes about 5.3 s and a successful one 0.6 s.
         */
        val CLONE_V15_FIELD = SimAdapterProfile(
            ati = "ELM327 v1.5",
            at1 = "OBDII to RS232 Interpreter",
            waitsForPending = false,
            failedSearchMs = 5_300,
            searchMs = 600,
        )

        /** A "v2.1" clone: no ST commands, otherwise the usual AT set. */
        val CLONE_V21 = SimAdapterProfile(ati = "ELM327 v2.1", at1 = "OBDII to RS232 Interpreter")

        /** Carista EVO r2 over BLE, as its logs show it (identity and timing, [heldReplyLatencyMs]). */
        val CARISTA_EVO = SimAdapterProfile(
            ati = "ELM327 v2.2",
            at1 = "OBDII to RS232 Interpreter",
            sti = "STN1151 v4.3.2",
            stdi = "Carista EVO r2",
            heldReplyLatencyMs = 50,
        )
    }
}

/**
 * A simulated car behind a simulated adapter. [vehicle] is live state that ECUs read (and tests or the
 * demo UI may change); [ecus] are reached by CAN id or, on serial buses, all answer the OBD broadcast.
 * [canPadding] fills unused CAN data bytes (VAG pads with 0xAA, many others with 0x00 or 0x55).
 *
 * The physical side of the buses, which an adapter can get wrong:
 * - [secondBusBitRate] is the bit rate of the bus on pins 3/11 (125 000 for Ford MS-CAN, 500 000 for HS2-CAN),
 *   null when the car has nothing there. A frame transmitted there at another rate is a bus error
 *   ([SimTransport.wrongRateTransmissions]); a silent listener at another rate hears nothing.
 * - [backgroundTraffic] lists the identifiers the units broadcast unasked on each bus. Pins 6/14 are silent on a
 *   car with a gateway behind the connector (the default) and busy on a car whose connector sits on a
 *   production bus; a request sent with an identifier a unit broadcasts collides with it
 *   ([SimTransport.idCollisions]).
 */
class SimScenario(
    val name: String,
    val description: String,
    val protocol: BusProtocol,
    val adapter: SimAdapterProfile,
    val ecus: List<SimEcu>,
    val vehicle: SimVehicleState = SimVehicleState(),
    val canPadding: Int = 0x00,
    /** The live values the ECUs report, for tests and UI that want to compare against what was read. */
    val signals: SignalSource? = null,
    val secondBusBitRate: Int? = if (ecus.any { it.bus == SimBus.SECOND_CAN }) MS_CAN_BIT_RATE else null,
    val backgroundTraffic: Map<SimBus, List<Int>> =
        if (secondBusBitRate != null) mapOf(SimBus.SECOND_CAN to DEFAULT_SECOND_BUS_TRAFFIC) else emptyMap(),
) {
    init {
        require(protocol != BusProtocol.UNKNOWN) { "Scenario needs a concrete protocol" }
    }

    fun ecu(requestId: Int): SimEcu? = ecus.firstOrNull { it.requestId == requestId }

    companion object {
        const val MS_CAN_BIT_RATE = 125_000
        const val HS2_CAN_BIT_RATE = 500_000
        /** Body-bus broadcast identifiers, only so that a listener hears something. */
        val DEFAULT_SECOND_BUS_TRAFFIC = listOf(0x3B3, 0x3C3, 0x430)
    }

    /** The behaviour of type [T] in the ECU at [requestId], e.g. to inspect DTCs after a clear. */
    inline fun <reified T : EcuBehavior> behavior(requestId: Int): T? = (ecu(requestId) as? ComposedEcu)?.behavior<T>()
}
