package io.carreader.brands.ford

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object FordMessages : MessageSet() {
    private const val SECOND_HIGH_SPEED = "The second bus of the diagnostic connector (pins 3 and 11) runs at {0} kbit/s on " +
        "this car: a second high-speed bus, not the older MS-CAN. It was measured by listening before anything was " +
        "sent, and the control units were asked at that speed."

    /** Pins 3/11 carry a high-speed bus (HS2-CAN on newer models), not MS-CAN, and units answered there. */
    val SECOND_HIGH_SPEED_NOTE = message("note_ford_second_hs", SECOND_HIGH_SPEED)

    /** The same, when none of the known addresses answered on that bus. */
    val SECOND_HIGH_SPEED_SILENT_NOTE = message(
        "note_ford_second_hs_silent",
        "$SECOND_HIGH_SPEED None of the unit addresses known for the second bus answered there.",
    )

    init {
        message("mileage_note_ford_ms_can", FordBrandModule.MS_CAN_COUNTER_NOTE)
        message("mileage_note_ford_ms_can_read", FordBrandModule.MS_CAN_COUNTER_READ_NOTE)
        message("mileage_note_ford_second_bus_quiet", FordBrandModule.SECOND_BUS_QUIET_COUNTER_NOTE)
        message("note_ford_extended_can", FordBrandModule.EXTENDED_CAN_NOTE)
        message("note_ford_gateway_denied", FordBrandModule.GATEWAY_DENIED_NOTE)
        message("note_ford_ms_can", FordBrandModule.MS_CAN_NOTE)
        message("note_ford_ms_can_silent", FordBrandModule.MS_CAN_SILENT_NOTE)
        message("note_ford_no_can", FordBrandModule.NO_CAN_NOTE)
        message("note_ford_second_bus_quiet", FordBrandModule.SECOND_BUS_QUIET_NOTE)
        message("ecu_ford_pcm", "Powertrain control (PCM)")
        message("ecu_ford_tcm", "Transmission (TCM)")
        message("ecu_ford_ipc", "Instrument cluster (IPC)")
        message("ecu_ford_bcm", "Body control (BCM)")
        message("ecu_ford_ipc_ms", "Instrument cluster (IPC, second bus)")
        message("ecu_ford_bcm_ms", "Body control (BCM, second bus)")
        message("ecu_ford_abs", "ABS / brakes")
        message("ecu_ford_pscm", "Power steering (PSCM)")
        message("ecu_ford_ccm", "Cruise control / forward sensing")
        message("ecu_ford_apim", "Infotainment / navigation (APIM)")
        message("ecu_ford_becm", "High-voltage battery (BECM)")
        message("ecu_ford_charger", "High-voltage charger")
        message("ecu_ford_edrive", "Hybrid / electric drive")
        message("ecu_ford_motor2", "Secondary electric motor")
        message("ecu_ford_dcdc", "DC-DC converter")
        message("ecu_ford_dcfc", "DC fast-charging unit")
    }
}
