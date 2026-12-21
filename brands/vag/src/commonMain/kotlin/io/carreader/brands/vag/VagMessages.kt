package io.carreader.brands.vag

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object VagMessages : MessageSet() {
    val CODING_LOCKED = message(
        "coding_vag_locked",
        "The unit refused the coding: access denied. On 2020+ MQB-evo and MEB cars (Golf 8, Octavia IV, A3 8Y, ID., Enyaq...) VW's SFD protection locks coding until it is unlocked online, which this app cannot do. The coding was not changed. Its answer: {0}",
    )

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
        // Named long-coding settings (VagCodingCatalog): names, notes and option labels.
        message("coding_vag_lap_timer", "Lap timer")
        message("coding_vag_g_meter", "G-meter (acceleration display)")
        message("coding_vag_engine_data", "Engine data (power and torque)")
        message("coding_vag_oil_temp_a", "Oil temperature (variant A)")
        message("coding_vag_oil_temp_b", "Oil temperature on all menus (variant B)")
        message("coding_vag_variant", "Car variant (whole byte)")
        message("coding_vag_variant_stock", "Stock (18)")
        message("coding_vag_note_g_meter", "Can show 0 on cars without the sensor data.")
        message("coding_vag_note_engine_data", "Some owners got the G-meter here instead.")
        message("coding_vag_note_oil_a", "One list puts oil temperature here, another in byte 10 bit 1.")
        message("coding_vag_note_oil_b", "One list puts oil temperature here, another in byte 1 bit 0.")
        message("coding_vag_note_variant", "Changing it changed the range estimate on clusterleg's reference car.")
        message("coding_vag_profile_a3", "Audi A3 8V virtual cockpit (FPK gen 1)")
        message("coding_vag_profile_gen1", "Audi virtual cockpit, first generation (TT 8S, A4 B9, A5 F5, Q5 FY, Q7 4M, Q2)")
    }
}
