package io.carreader.brands.toyota

import io.carreader.core.text.MessageSet

/**
 * The texts this brand module shows to people, with their codes: its notes and the names of its control units.
 * Names every brand shares (Engine, Transmission...) are the core's and are not repeated here.
 */
object ToyotaMessages : MessageSet() {
    init {
        message("mileage_note_toy_cluster", ToyotaBrandModule.CLUSTER_NOTE)
        message("note_toy_extended_can", ToyotaBrandModule.EXTENDED_CAN_NOTE)
        message("note_toy_gateway_denied", ToyotaBrandModule.GATEWAY_DENIED_NOTE)
        message("note_toy_no_can", ToyotaBrandModule.NO_CAN_NOTE)
        message("ecu_toy_hybrid", "Hybrid control")
        message("ecu_toy_engine_new", "Engine (2019+ models)")
        message("ecu_toy_transmission_new", "Transmission (2019+ models)")
        message("ecu_toy_hv_battery_new", "High-voltage battery (2019+ models)")
        message("ecu_toy_hybrid_new", "Hybrid control (2019+ models)")
        message("ecu_toy_charging", "Charging control (electric models)")
        message("ecu_toy_abs", "ABS / stability control")
        message("ecu_toy_drivetrain", "Drivetrain unit (wheel speeds, torque)")
        message("ecu_toy_steering_angle", "Steering angle sensor")
        message("ecu_toy_parking_brake", "Parking brake unit")
        message("ecu_toy_tpms", "Tire pressure monitor")
    }
}
