package io.carreader.core.text

/**
 * Every message the core shows to people, with its code. Code that produces one of these texts takes it from here
 * (`CoreMessages.CONNECTION_LOST.text(cause)`), so the wording exists in one place and an interface can translate
 * it by code. Texts for developers (protocol errors with frame dumps, adapter command details) are not messages:
 * they stay plain English strings and an interface shows them as they are.
 */
object CoreMessages : MessageSet() {
    // ---- connection and adapter
    val INITIALIZING = message("msg_initializing", "Initializing adapter")
    val CONNECTION_FAILED = message("msg_connection_failed", "Connection failed")
    val CONNECTION_LOST = message("msg_connection_lost", "Connection lost: {0}")
    val ADAPTER_UNREACHABLE = message("msg_adapter_unreachable", "adapter not reachable")
    val NO_ANSWER_ROUNDS = message("msg_no_answer_rounds", "No answer from the car for {0} consecutive rounds (ignition off or adapter lost?)")
    val ADAPTER_NO_ANSWER = message("msg_adapter_no_answer", "No answer from the adapter to {0}")
    val ADAPTER_NOT_CLEAN = message("msg_adapter_not_clean", "The adapter does not answer cleanly (no prompt after {0} attempts): reconnect it")
    val ADAPTER_NOT_INITIALIZED = message("reason_adapter_missing", "Adapter not initialized")
    val SECOND_BUS_ADAPTER = message("msg_second_bus_adapter", "This adapter cannot reach the bus on pins 3 and 11: an OBDLink MX, MX+ or EX is needed")
    val SECOND_BUS_PRESET_REJECTED = message("msg_second_bus_preset_rejected", "The adapter rejected the preset for pins 3 and 11 (STP {0}): {1}")
    val SECOND_BUS_RATE_MISMATCH = message(
        "msg_second_bus_rate_mismatch",
        "The adapter runs pins 3 and 11 at {0} bit/s instead of the {1} bit/s measured: nothing was sent there",
    )
    val SECOND_BUS_RATE_UNVERIFIED = message(
        "msg_second_bus_rate_unverified",
        "The adapter cannot confirm that it runs pins 3 and 11 at {0} kbit/s: nothing was sent there",
    )
    val NO_VEHICLE_BUS = message(
        "msg_no_vehicle_bus",
        "The adapter has not found the car's protocol yet (is the ignition on?): control units are not asked until it has",
    )
    val BRAND_NOT_CONFIRMED = message(
        "msg_brand_not_confirmed",
        "The VIN could not be read, so the car's brand is not confirmed: the app only reads from its control units and does not clear or change anything in them",
    )
    val ECU_BUSY_TIME = message("msg_ecu_busy_time", "ECU {0} still busy (response pending) after {1} ms")
    val ECU_BUSY_ASKS = message("msg_ecu_busy_asks", "ECU {0} still busy (response pending) after {1} repeated requests")
    val NEGATIVE_RESPONSE = message("msg_negative_response", "Negative response to 0x{0}: 0x{1} {2}")
    val NO_RESPONSE = message("msg_no_response", "No response from 0x{0}")
    val LONG_REQUEST_ADAPTER = message(
        "msg_long_request_adapter",
        "This request is {0} bytes long and needs more than one CAN frame, which only OBDLink (STN) adapters can send: nothing was sent",
    )

    // ---- module scan
    val SCAN_FAILED = message("scan_error_failed", "Scan failed")
    val UNSUPPORTED_PROTOCOL = message("scan_error_unsupported_protocol", "{0} control units are not supported yet")
    val PROBE_FAILED = message("scan_error_probe", "Probe failed: {0}")
    val IDENTIFICATION_FAILED = message("scan_error_identification", "Identification failed: {0}")
    val DTC_READ_FAILED = message("scan_error_dtcs", "DTC read failed: {0}")

    // ---- identification values
    val ID_PART_NUMBER = message("ecu_id_part_number", "Part number")
    val ID_SOFTWARE_VERSION = message("ecu_id_software_version", "Software version")
    val ID_HARDWARE_NUMBER = message("ecu_id_hardware_number", "Hardware number")
    val ID_HARDWARE_VERSION = message("ecu_id_hardware_version", "Hardware version")
    val ID_SYSTEM_NAME = message("ecu_id_system_name", "System name")
    val ID_SERIAL_NUMBER = message("ecu_id_serial_number", "Serial number")
    val ID_CODING = message("ecu_id_coding", "Coding")
    val ID_SUPPLIER = message("ecu_id_supplier", "Supplier")
    val ID_SUPPLIER_SW_NUMBER = message("ecu_id_supplier_sw_number", "Supplier software number")
    val ID_SUPPLIER_SW_VERSION = message("ecu_id_supplier_sw_version", "Supplier software version")
    val ID_VIN = message("ecu_id_vin", "VIN")

    // ---- safety checks before an operation that changes the car
    val CHECK_STATIONARY = message("check_stationary", "Vehicle stationary")
    val CHECK_ENGINE_OFF = message("check_engine_off", "Engine off")
    val CHECK_ADAPTER = message("check_adapter", "Adapter suitable")
    val CHECK_BATTERY = message("check_battery", "Battery voltage ≥ {0} V")
    val SPEED_UNKNOWN = message("reason_speed_unknown", "Vehicle speed unavailable: cannot confirm the car is stopped")
    val MOVING = message("reason_moving", "Vehicle is moving ({0} km/h)")
    val BATTERY_UNKNOWN = message("reason_battery_unknown", "Battery voltage unavailable")
    val LOW_BATTERY = message("reason_low_battery", "Battery voltage too low ({0} V)")
    val CERTIFIED_ADAPTER = message("reason_certified_adapter", "This operation requires a certified adapter (OBDLink, vLinker); found {0}")
    val RPM_UNKNOWN_WARN = message("reason_rpm_unknown_warn", "Engine speed unavailable: make sure the engine is off")
    val RPM_UNKNOWN = message("reason_rpm_unknown", "Engine speed unavailable: cannot confirm the engine is off")
    val ENGINE_RUNNING = message("reason_engine_running", "Engine running ({0} rpm): switch it off, keep ignition on")
    val NOT_VERIFIED = message("reason_not_verified", "{0}: could not be verified ({1})")
    val DISABLED = message("reason_disabled", "Operations that modify the vehicle are disabled in Settings")
    val CANCELLED = message("reason_cancelled", "Cancelled by user")

    // ---- clearing fault codes: the records are read and saved first
    val NO_EVIDENCE = message("reason_no_evidence", "The records this operation erases were not read first")
    val EVIDENCE_UNREADABLE = message("reason_evidence_unreadable", "The records this operation erases could not be read, so they would be lost ({0})")
    val EVIDENCE_NOT_SAVED = message("reason_evidence_not_saved", "The records this operation erases could not be saved ({0})")
    val CLEAR_NO_STATUS = message("clear_no_status", "the car did not answer the status request (service 01, PID 01)")
    val CLEAR_CODES_UNREADABLE = message("clear_codes_unreadable", "the car reports {0} stored fault code(s) but none could be read")
    val CLEAR_CODES_PARTLY_READ = message("clear_codes_partly_read", "the car reports {0} stored fault code(s) but only {1} could be read")
    val CLEAR_PENDING_UNREADABLE = message("clear_pending_unreadable", "the pending fault codes could not be read: {0}")
    val CLEAR_FRAME_UNREADABLE = message("clear_frame_unreadable", "the freeze frame could not be read: {0}")
    val CLEAR_NO_BRAND = message("clear_no_brand", "no brand module for this car")
    val CLEAR_UNIT_SILENT = message("clear_unit_silent", "the control unit did not answer")
    val CLEAR_MEMORY_UNREADABLE = message("clear_memory_unreadable", "the fault memory could not be read: {0}")
    val CLEAR_KWP_UNSUPPORTED = message("clear_kwp_unsupported", "this unit keeps its fault memory the KWP2000 way; clearing it is not supported")
    val CLEAR_REFUSED = message("clear_refused", "the unit refused the clear in the extended session too, so nothing was erased. Its answer: {0}")
    val CLEAR_REFUSED_OBD = message(
        "clear_refused_obd",
        "the unit refused the clear in the extended session too, so nothing was erased. Its emission codes can be cleared from Fault codes (Clear fault codes). Its answer: {0}",
    )
    val TARGET_ALL_EMISSION = message("confirm_target_all_emission", "All emission ECUs")
    val DESC_CLEAR_EMISSION = message(
        "confirm_desc_clear_emission",
        "Clear stored, pending fault codes and freeze frames; turns off the MIL; resets readiness monitors",
    )
    val DESC_CLEAR_ECU = message("confirm_desc_clear_ecu", "Clear the fault memory of this control module")

    // ---- readiness monitors (SAE J1979 service 01 PID 01)
    val MONITOR_MISFIRE = message("monitor_misfire", "Misfire")
    val MONITOR_FUEL_SYSTEM = message("monitor_fuel_system", "Fuel system")
    val MONITOR_COMPONENTS = message("monitor_components", "Comprehensive components")
    val MONITOR_CATALYST = message("monitor_catalyst", "Catalyst")
    val MONITOR_HEATED_CATALYST = message("monitor_heated_catalyst", "Heated catalyst")
    val MONITOR_EVAP = message("monitor_evap", "Evaporative system")
    val MONITOR_SECONDARY_AIR = message("monitor_secondary_air", "Secondary air system")
    val MONITOR_GPF = message("monitor_gpf", "Gasoline particulate filter")
    val MONITOR_O2_SENSOR = message("monitor_o2_sensor", "Oxygen sensor")
    val MONITOR_O2_HEATER = message("monitor_o2_heater", "Oxygen sensor heater")
    val MONITOR_EGR_VVT = message("monitor_egr_vvt", "EGR / VVT system")
    val MONITOR_NMHC_CATALYST = message("monitor_nmhc_catalyst", "NMHC catalyst")
    val MONITOR_NOX_SCR = message("monitor_nox_scr", "NOx / SCR aftertreatment")
    val MONITOR_BOOST = message("monitor_boost", "Boost pressure")
    val MONITOR_EXHAUST_SENSOR = message("monitor_exhaust_sensor", "Exhaust gas sensor")
    val MONITOR_PM_FILTER = message("monitor_pm_filter", "Particulate filter")

    // ---- values that are words, and where a counter came from
    val VALUE_NOT_AVAILABLE = message("value_not_available", "not available")
    val VALUE_ON = message("value_on", "On")
    val VALUE_OFF = message("value_off", "Off")
    val VALUE_YES = message("value_yes", "Yes")
    val VALUE_NO = message("value_no", "No")

    // What a value is when it is not a plain number with its unit (see ValueState): worded here, once, so a user
    // interface translates the remark by its code and keeps the number.
    val VALUE_OUT_OF_RANGE = message("value_out_of_range", "{0} (out of range)")
    val VALUE_UNKNOWN_UNIT = message("value_unknown_unit", "{0} (unit not recognized)")
    val VALUE_UNKNOWN_CODE = message("value_unknown_code", "Unknown ({0})")
    val VALUE_UNKNOWN_UNIT_CODE = message("value_unknown_unit_code", "{0} (unknown unit code {1})")
    val OBD_MODULE_UNIT = message("mileage_obd_module", "OBD-II ({0})")

    // ---- vehicle history (fault snapshots, crash counters, service resets)
    val HISTORY_NO_SNAPSHOT = message("history_no_snapshot", "The unit keeps no stored records for this fault")
    val HISTORY_SNAPSHOT_REFUSED = message("history_snapshot_refused", "The unit did not give the stored records of this fault: {0}")
    val HISTORY_SNAPSHOT_PARTIAL = message(
        "history_snapshot_partial",
        "Part of the stored records could not be split: the length of identifier {0} is not known",
    )
    val HISTORY_FAULT_STAMP = message("history_fault_stamp", "Fault {0}, stored record {1}")
    val HISTORY_MEASURED_NOTE = message(
        "history_measured_note",
        "The mileage and date stored with faults are found by measurement: the same identifier read live from the " +
            "unit must give today's mileage or date. Where none does, the stored records are shown as raw bytes.",
    )
    val HISTORY_NO_CURRENT_KM = message(
        "history_no_current_km",
        "No confirmed dashboard mileage was read, so the mileage stored with faults could not be found.",
    )
    val HISTORY_NO_SCAN = message("history_no_scan", "No control unit with a fault memory was found: scan the modules first.")

    // ---- control unit names every brand uses
    val UNIT_ENGINE = message("unit_engine", "Engine")
    val UNIT_TRANSMISSION = message("unit_transmission", "Transmission")
    val UNIT_INSTRUMENT_CLUSTER = message("unit_instrument_cluster", "Instrument cluster")
    val UNIT_AIRBAG = message("unit_airbag", "Airbag")
    val UNIT_AIR_CONDITIONING = message("unit_air_conditioning", "Air conditioning")
    val UNIT_HV_BATTERY = message("unit_hv_battery", "High-voltage battery")
    /** A unit the catalog does not list, which answered when its address was searched. */
    val UNIT_FOUND = message("unit_found", "Control unit found by address search")
}
