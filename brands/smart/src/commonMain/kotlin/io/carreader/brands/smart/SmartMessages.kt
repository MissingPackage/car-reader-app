package io.carreader.brands.smart

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object SmartMessages : MessageSet() {
    init {
        message("mileage_note_smart_none", SmartBrandModule.COUNTER_NOTE)
        message("note_smart_extended_can", SmartBrandModule.EXTENDED_CAN_NOTE)
        message("note_smart_no_can", SmartBrandModule.NO_CAN_NOTE)
        message("note_smart_no_live_data", SmartBrandModule.NO_LIVE_DATA_NOTE)
        message("note_smart_no_vin", SmartBrandModule.NO_VIN_NOTE)
        message("note_smart_unknown_model", SmartBrandModule.UNKNOWN_MODEL_NOTE)
        message("ecu_smart_drive_cooling", "Electric drive cooling")
        message("ecu_smart_charger", "On-board charger")
        message("ecu_smart_uch", "Body control (UCH)")
        message("ecu_smart_evc", "EV supervisor (EVC)")
        message("ecu_smart_lbc", "High-voltage battery (LBC)")
    }
}
