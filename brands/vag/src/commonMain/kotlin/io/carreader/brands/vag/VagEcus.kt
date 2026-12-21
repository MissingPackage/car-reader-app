package io.carreader.brands.vag

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.link.EcuAddress
import io.carreader.core.text.CoreMessages

/**
 * VAG control units on 11-bit CAN (MQB / MLB-evo, UDS). Response id = request id + 0x6A, except the
 * OBD range (0x7E0-0x7E7, response +8).
 *
 * The first block is docs/CONTRACTS.md. The second block comes from headers seen in OBDb signal sets
 * (Volkswagen-Passat, Audi-Q5); their address labels are the usual VAG ones, still to confirm on a car.
 */
object VagEcus {
    private fun ecu(code: String, name: String, request: Int, response: Int = if (request in 0x7E0..0x7E7) request + 8 else request + 0x6A) =
        EcuDescriptor(code, name, EcuAddress(request, response))

    val ENGINE = ecu("01", "Engine", 0x7E0)
    val TRANSMISSION = ecu("02", "Transmission", 0x7E1)
    val BRAKES = ecu("03", "Brakes (ABS/ESC)", 0x713)
    val AIR_CONDITIONING = ecu("08", "Air conditioning", 0x746)
    val CENTRAL_ELECTRONICS = ecu("09", "Central electronics", 0x70E)
    val ADAPTIVE_CRUISE = ecu("13", "Adaptive cruise control", 0x757)
    val AIRBAG = ecu("15", "Airbag", 0x715)
    val STEERING_COLUMN = ecu("16", "Steering column electronics", 0x70C)
    val INSTRUMENTS = ecu("17", "Instruments", 0x714)
    val GATEWAY = ecu("19", "Gateway", 0x710)
    val DOOR_DRIVER = ecu("42", "Door electronics, driver", 0x74A)
    val STEERING_ASSIST = ecu("44", "Steering assist", 0x712)
    val DOOR_PASSENGER = ecu("52", "Door electronics, passenger", 0x74B)
    val INFORMATION_ELECTRONICS = ecu("5F", "Information electronics", 0x773)
    val PARK_ASSIST = ecu("76", "Park assist", 0x70A)

    // Seen in OBDb headers, not in CONTRACTS.md.
    val ALL_WHEEL_DRIVE = ecu("22", "All-wheel drive", 0x70F)
    val TELEMATICS = ecu("75", "Telematics / emergency call", 0x767)
    val HYBRID_BATTERY = ecu("8C", "Hybrid battery management", 0x7E5)
    val BATTERY_CHARGER = ecu("C6", "High-voltage battery charger", 0x744)
    /** OBDb (Audi-Q5) reads outside temperature and water pump values here; the VAG address label is unknown. */
    val THERMAL_742 = ecu("?742", "Thermal management (unconfirmed)", 0x742)

    // 29-bit units of the electric platform (MEB: Enyaq, ID.4, Q4 e-tron) and of the Q5 plug-in hybrid, seen in
    // OBDb headers (priority 17, header FC00, target byte; answers on 17FE00xx). The VAG address labels are unknown.
    private fun ecu29(code: String, name: String, target: Int) =
        EcuDescriptor(code, name, EcuAddress(0x17FC0000 or target, 0x17FE0000 or target, extendedId = true))

    /** OBDb (Enyaq, ID.4, Q4 e-tron) reads the odometer, motor torque and speed here. */
    val ELECTRIC_DRIVE = ecu29("?0076", "Electric drive (unconfirmed)", 0x76)
    /** OBDb reads the high-voltage battery here (MEB cars and the Q5 plug-in hybrid). */
    val HV_BATTERY = ecu29("?007B", "High-voltage battery (unconfirmed)", 0x7B)
    /** OBDb reads the DC-DC converter here (MEB cars). */
    val DC_DC_CONVERTER = ecu29("?00B9", "DC-DC converter (unconfirmed)", 0xB9)

    /** Most important first: engine, gateway (tells MQB from TP2.0 cars early), then the rest. */
    val all: List<EcuDescriptor> = listOf(
        ENGINE, GATEWAY, TRANSMISSION, BRAKES, AIRBAG, INSTRUMENTS, CENTRAL_ELECTRONICS, AIR_CONDITIONING,
        STEERING_ASSIST, STEERING_COLUMN, ADAPTIVE_CRUISE, PARK_ASSIST, DOOR_DRIVER, DOOR_PASSENGER,
        INFORMATION_ELECTRONICS, ALL_WHEEL_DRIVE, TELEMATICS, HYBRID_BATTERY, BATTERY_CHARGER, THERMAL_742,
        ELECTRIC_DRIVE, HV_BATTERY, DC_DC_CONVERTER,
    )

    /** The 29-bit units: probed only on cars that may have them ([VagBrandModule.units]). */
    val extended29: Set<EcuDescriptor> = setOf(ELECTRIC_DRIVE, HV_BATTERY, DC_DC_CONVERTER)

    /** Units an ELM327 can reach even on a pre-MQB car: the OBD range is plain ISO 15765-4. */
    val obdRange: Set<Int> = setOf(0x7E0, 0x7E1, 0x7E5)

    /**
     * The 11-bit request ids searched after the listed units: VW group units take requests on 0x700-0x7DF and answer
     * 0x6A higher, so every id up to 0x769 is a request id whose answer cannot be a request of another unit; ids
     * from 0x76A up are answers of the units at 0x700-0x715 and are not sent (a frame on one would look like that
     * unit's answer). The OBD range (0x7E0-0x7E7) is in the list already.
     */
    val searchRange: IntRange = 0x700..0x769

    fun searchCandidates(): List<EcuDescriptor> = searchRange.map { id ->
        val hex = id.toString(16).uppercase()
        EcuDescriptor("#$hex", CoreMessages.UNIT_FOUND.text(), EcuAddress(id, id + 0x6A))
    }
}
