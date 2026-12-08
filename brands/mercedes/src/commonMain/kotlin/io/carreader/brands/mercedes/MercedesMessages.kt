package io.carreader.brands.mercedes

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object MercedesMessages : MessageSet() {
    init {
        message("mileage_note_mb_cluster_only", MercedesBrandModule.COUNTER_NOTE)
        message("mileage_note_mb_renault_based", MercedesBrandModule.RENAULT_BASED_COUNTER_NOTE)
        message("note_mb_extended_can", MercedesBrandModule.EXTENDED_CAN_NOTE)
        message("note_mb_gateway_denied", MercedesBrandModule.GATEWAY_DENIED_NOTE)
        message("note_mb_no_can", MercedesBrandModule.NO_CAN_NOTE)
        message("note_mb_renault_based", MercedesBrandModule.RENAULT_BASED_NOTE)
        message("ecu_mb_esp", "ESP / brakes")
        message("ecu_mb_energy", "Battery / energy management")
    }
}
