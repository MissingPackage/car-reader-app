package io.carreader.brands.vag

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object VagMessages : MessageSet() {
    init {
        message("mileage_note_snapshot", VagCounters.SNAPSHOT_NOTE)
        message("mileage_note_units", VagCounters.UNITS_NOTE)
        message("history_note_vag_service_count", VagHistory.SERVICE_COUNT_NOTE)
        message("history_note_vag_deployment", VagHistory.DEPLOYMENT_NOTE)
        message("note_vag_kline", VagBrandModule.KLINE_NOTE)
        message("note_vag_tp20", VagBrandModule.TP20_NOTE)
        message("ecu_vag_03", "Brakes (ABS/ESC)")
        message("ecu_vag_09", "Central electronics")
        message("ecu_vag_13", "Adaptive cruise control")
        message("ecu_vag_16", "Steering column electronics")
        message("ecu_vag_17", "Instruments")
        message("ecu_vag_19", "Gateway")
        message("ecu_vag_42", "Door electronics, driver")
        message("ecu_vag_44", "Steering assist")
        message("ecu_vag_52", "Door electronics, passenger")
        message("ecu_vag_5f", "Information electronics")
        message("ecu_vag_76", "Park assist")
        message("ecu_vag_22", "All-wheel drive")
        message("ecu_vag_75", "Telematics / emergency call")
        message("ecu_vag_8c", "Hybrid battery management")
        message("ecu_vag_c6", "High-voltage battery charger")
        message("ecu_vag_742", "Thermal management (unconfirmed)")
        message("ecu_vag_0076", "Electric drive (unconfirmed)")
        message("ecu_vag_007b", "High-voltage battery (unconfirmed)")
        message("ecu_vag_00b9", "DC-DC converter (unconfirmed)")
    }
}
