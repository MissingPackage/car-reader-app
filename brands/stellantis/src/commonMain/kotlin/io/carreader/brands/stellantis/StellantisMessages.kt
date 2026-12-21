package io.carreader.brands.stellantis

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object StellantisMessages : MessageSet() {
    init {
        message("mileage_note_stla_cluster", StellantisCounters.CLUSTER_NOTE)
        message("mileage_note_stla_no_units", StellantisCounters.NO_UNITS_NOTE)
        message("mileage_note_stla_fca29", StellantisCounters.FCA_NOTE)
        message("mileage_note_stla_unverified", StellantisCounters.UNVERIFIED_NOTE)
        message("note_stla_gateway_denied", StellantisBrandModule.GATEWAY_DENIED_NOTE)
        message("note_stla_gateway_silent", StellantisBrandModule.GATEWAY_SILENT_NOTE)
        message("note_stla_no_can", StellantisBrandModule.NO_CAN_NOTE)
        message("note_stla_no_vin", StellantisBrandModule.NO_VIN_NOTE)
        message("note_stla_no_vin_fca", StellantisBrandModule.NO_VIN_FCA_NOTE)
        message("note_stla_old_fca", StellantisBrandModule.OLD_FCA_NOTE)
        message("note_stla_not_listened", StellantisBrandModule.NOT_LISTENED_NOTE)
        message("note_stla_production_bus", StellantisBrandModule.PRODUCTION_BUS_NOTE)
        message("note_stla_unknown_units", StellantisBrandModule.UNKNOWN_UNITS_NOTE)
        message("note_stla_body_units_held", StellantisBrandModule.BODY_UNITS_HELD_NOTE)
        message("ecu_stla_bsi", "Body computer (BSI)")
        message("ecu_stla_gearbox", "Automatic gearbox")
        message("ecu_stla_power_steering", "Power steering")
        message("ecu_stla_gear_selector", "Gear selector")
        message("ecu_stla_electric_powertrain", "Electric powertrain control")
        message("ecu_stla_electric_motor", "Electric motor")
        message("ecu_stla_bcm", "Body computer (BCM)")
        message("ecu_stla_chassis", "Chassis unit (steering angle, wheel speeds)")
        message("ecu_stla_tires_body", "Tire pressure and body unit")
        message("ecu_stla_tpms", "Tire pressure monitoring")
        message("ecu_stla_tpms_old", "Tire pressure monitoring (older models)")
        message("ecu_stla_lighting", "Lighting and wipers unit")
        message("ecu_stla_telematics", "Telematics / GPS")
    }
}
