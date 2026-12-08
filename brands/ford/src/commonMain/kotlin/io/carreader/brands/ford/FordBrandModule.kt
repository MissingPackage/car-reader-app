package io.carreader.brands.ford

import io.carreader.brands.ford.data.ObdbFordEcoSport
import io.carreader.brands.ford.data.ObdbFordExplorer
import io.carreader.brands.ford.data.ObdbFordFiesta
import io.carreader.brands.ford.data.ObdbFordFocus
import io.carreader.brands.ford.data.ObdbFordKuga
import io.carreader.brands.ford.data.ObdbFordMondeo
import io.carreader.brands.ford.data.ObdbFordMustang
import io.carreader.brands.ford.data.ObdbFordMustangMachE
import io.carreader.brands.ford.data.ObdbFordPuma
import io.carreader.brands.ford.data.ObdbFordRanger
import io.carreader.brands.ford.data.ObdbFordTransit
import io.carreader.brands.ford.data.ObdbFordTransitConnect
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbBrandModule
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.link.CanBus
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterRole

/**
 * Ford, read-only, UDS on 11-bit high-speed CAN. Every unit address comes from the bundled OBDb Ford signal sets
 * (request header and "rax", reply = request + 8); unit names follow Ford's usual module names (PCM, IPC, BCM,
 * ABS, PSCM...). Many Ford units return the odometer under the same DID DD01. This app takes those as copies of
 * one network value, not as independent counts (see [counterEntries]): the mileage check compares the instrument
 * panel total with the values a unit keeps itself (the PCM's F4A6 and F817), and says so when there are too few.
 *
 * Ford's second bus on pins 3 and 11 is probed too when the adapter can switch to it (OBDLink MX, MX+, EX: see
 * [VehicleContext.adapterBuses]). What those pins carry depends on the car: MS-CAN at 125 kbit/s on many models
 * before about 2015 (instrument cluster and body units), a second high-speed bus at 500 kbit/s (HS2-CAN) on newer
 * ones, or nothing. No model table says which, so the driver measures it: it listens without transmitting, and
 * requests go out only at a bit rate where valid frames were heard ([VehicleContext.secondBus]); with no traffic
 * nothing is sent there. The same unit ids are asked on that bus with the identifiers OBDb gives for them on the
 * high-speed bus. Whether the older MS-CAN clusters answer those identifiers is not documented publicly; an
 * identifier they refuse is simply missing. [brandScanNotes] says what was found on the second bus.
 */
class FordBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : ObdbBrandModule(TABLES, genericText) {
    override val id: String = ID
    override val displayName: String = "Ford"

    override fun supports(vehicle: VehicleContext): Boolean = vehicle.manufacturer?.groupId == ID

    override fun units(vehicle: VehicleContext): List<EcuDescriptor> = when {
        !vehicle.canBus || vehicle.extendedCan -> emptyList()
        CanBus.SECOND_CAN in vehicle.adapterBuses -> ALL_UNITS + MS_CAN_UNITS
        else -> ALL_UNITS
    }

    override fun unreachableNote(vehicle: VehicleContext): String? = when {
        !vehicle.canBus -> NO_CAN_NOTE
        vehicle.extendedCan -> EXTENDED_CAN_NOTE
        else -> null
    }

    override val accessDeniedNote: String = GATEWAY_DENIED_NOTE

    override val counterEntries: List<ObdbCounterEntry> = listOf(
        // Instrument panel totals: what the driver sees. 720 is the cluster; OBDb reads the same total at 726.
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER, 0x404C, label = "Odometer, instrument cluster"),
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER, 0x6180, label = "Odometer, instrument cluster"),
        ObdbCounterEntry(CounterRole.DASHBOARD, BODY_CONTROL, 0xDD01, label = "Odometer, instrument panel (BCM)", sharedSignal = NETWORK_ODOMETER),
        // The same units on the second bus (pins 3/11), when the adapter can reach it and the bus is there.
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER_MS, 0x404C, label = "Odometer, instrument cluster (second bus)"),
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER_MS, 0x6180, label = "Odometer, instrument cluster (second bus)"),
        ObdbCounterEntry(CounterRole.DASHBOARD, BODY_CONTROL_MS, 0xDD01, label = "Odometer, instrument panel (BCM, second bus)", sharedSignal = NETWORK_ODOMETER),
        // DD01 in the other units, and the PCM's own totals. DD01 is treated as one network value (the total a unit
        // receives from the cluster), not as a count each unit keeps: where the copies agree with the dashboard they
        // are one witness, not five. Whether a given unit stores its own value is not documented publicly; a copy
        // that differs from the dashboard is reported as a difference all the same.
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xDD01, label = "Odometer, powertrain (PCM)", sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xF4A6, label = "Vehicle odometer, powertrain (PCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xF817, label = "Total distance, lifetime (PCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, TRANSMISSION, 0xDD01, label = "Odometer, transmission (TCM)", sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, ABS, 0xDD01, label = "Odometer, brake module (ABS)", sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, POWER_STEERING, 0xDD01, label = "Odometer, power steering (PSCM)", sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, CRUISE_CONTROL, 0xDD01, label = "Odometer, forward sensing module", sharedSignal = NETWORK_ODOMETER),
    )

    override fun counterNotes(vehicle: VehicleContext): List<String> = when {
        CanBus.SECOND_CAN !in vehicle.adapterBuses -> listOf(MS_CAN_COUNTER_NOTE)
        vehicle.secondBus?.let { it.bitRate == null } == true -> listOf(SECOND_BUS_QUIET_COUNTER_NOTE)
        else -> listOf(MS_CAN_COUNTER_READ_NOTE)
    }

    override fun brandScanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        val notes = ArrayList<String>()
        val second = vehicle.secondBus
        val secondAnswered = reports.any { it.present && it.ecu.address.bus == CanBus.SECOND_CAN }
        val present = reports.filter { it.present }.map { it.ecu.address.requestId }.toSet()
        val probedBody = reports.filter { it.ecu.address.requestId in BODY_IDS }
        val bodyMissing = probedBody.isNotEmpty() && probedBody.none { it.present }
        // Pins 3/11 carry a high-speed bus: worth saying whatever answered, it is what the driver measured.
        second?.bitRate?.takeIf { it != MS_CAN_BIT_RATE }?.let { notes += secondHighSpeedNote(it, secondAnswered) }
        val powertrainOnly = present.isNotEmpty() && present.all { it in openUnits }
        if (powertrainOnly && bodyMissing) {
            notes += when {
                CanBus.SECOND_CAN !in vehicle.adapterBuses -> MS_CAN_NOTE
                second == null -> MS_CAN_NOTE
                second.bitRate == null -> SECOND_BUS_QUIET_NOTE
                else -> MS_CAN_SILENT_NOTE
            }
        }
        return notes
    }

    companion object {
        const val ID = "ford"

        /** [io.carreader.core.mileage.CounterSource.sharedSignal] of DID DD01: the odometer as broadcast on the network. */
        const val NETWORK_ODOMETER = "ford.DD01"

        private fun unit(name: String, request: Int) =
            EcuDescriptor(request.toString(16).uppercase(), name, EcuAddress(request, request + 8))

        val POWERTRAIN = unit("Powertrain control (PCM)", 0x7E0)
        val TRANSMISSION = unit("Transmission (TCM)", 0x7E1)
        val INSTRUMENT_CLUSTER = unit("Instrument cluster (IPC)", 0x720)
        val BODY_CONTROL = unit("Body control (BCM)", 0x726)
        val ABS = unit("ABS / brakes", 0x760)
        val POWER_STEERING = unit("Power steering (PSCM)", 0x730)
        val CRUISE_CONTROL = unit("Cruise control / forward sensing", 0x764)
        val INFOTAINMENT = unit("Infotainment / navigation (APIM)", 0x7D0)
        val HV_BATTERY = unit("High-voltage battery (BECM)", 0x7E4)
        val CHARGER = unit("High-voltage charger", 0x7E2)
        val ELECTRIC_DRIVE = unit("Hybrid / electric drive", 0x7E6)
        val SECONDARY_MOTOR = unit("Secondary electric motor", 0x7E7)
        val DC_DC = unit("DC-DC converter", 0x746)
        val DC_CHARGING = unit("DC fast-charging unit", 0x6F5)

        /** MS-CAN: the bit rate that identifies Ford's medium-speed bus on pins 3/11. */
        const val MS_CAN_BIT_RATE = 125_000

        private fun msUnit(name: String, request: Int) =
            EcuDescriptor("${request.toString(16).uppercase()}-B2", name, EcuAddress(request, request + 8, bus = CanBus.SECOND_CAN))

        val INSTRUMENT_CLUSTER_MS = msUnit("Instrument cluster (IPC, second bus)", 0x720)
        val BODY_CONTROL_MS = msUnit("Body control (BCM, second bus)", 0x726)

        /**
         * Units probed on the bus of pins 3/11 when the adapter can reach it and the driver heard traffic there: the
         * cluster and body units of older (MS-CAN) models.
         */
        val MS_CAN_UNITS: List<EcuDescriptor> = listOf(INSTRUMENT_CLUSTER_MS, BODY_CONTROL_MS)

        val ALL_UNITS: List<EcuDescriptor> = listOf(
            POWERTRAIN, TRANSMISSION, INSTRUMENT_CLUSTER, BODY_CONTROL, ABS, POWER_STEERING, CRUISE_CONTROL,
            INFOTAINMENT, HV_BATTERY, CHARGER, ELECTRIC_DRIVE, SECONDARY_MOTOR, DC_DC, DC_CHARGING,
        )

        /** Units that sit on MS-CAN on many older models (same ids on both buses). */
        private val BODY_IDS = setOf(INSTRUMENT_CLUSTER.address.requestId, BODY_CONTROL.address.requestId)

        internal val TABLES = listOf(
            ObdbFordFiesta, ObdbFordFocus, ObdbFordPuma, ObdbFordKuga, ObdbFordEcoSport, ObdbFordMondeo,
            ObdbFordTransit, ObdbFordTransitConnect, ObdbFordRanger, ObdbFordMustangMachE, ObdbFordExplorer, ObdbFordMustang,
        )

        const val NO_CAN_NOTE = "This car does not use CAN for diagnostics: Ford control units on older buses " +
            "(J1850 PWM, K-line) are not supported yet. Standard OBD-II data is still available."

        const val EXTENDED_CAN_NOTE = "This car diagnoses on 29-bit CAN, where no public source gives the Ford " +
            "control unit addresses, so they were not probed. Standard OBD-II data is still available."

        const val GATEWAY_DENIED_NOTE = "Some control units refused to be read (security access denied or " +
            "authentication required). Recent Ford models can have a security gateway that needs a registered, " +
            "authenticated tool. What is shown was read normally; the refused values are missing, and clearing fault " +
            "codes will probably be refused too."

        const val MS_CAN_NOTE = "Only the powertrain units answered. Many Ford models up to about 2015 keep the " +
            "instrument cluster and body units on a second, slower CAN bus (MS-CAN, pins 3 and 11) that this adapter " +
            "cannot switch to: an OBDLink MX, MX+ or EX can. It can also mean the ignition is not fully on. Standard " +
            "OBD-II data above is still valid."

        const val MS_CAN_SILENT_NOTE = "Only the powertrain units answered, on both the high-speed bus and the " +
            "second bus of the connector (pins 3 and 11). The ignition may not be fully on, or this model's cluster " +
            "and body units use addresses not known yet. Standard OBD-II data above is still valid."

        const val SECOND_BUS_QUIET_NOTE = "Only the powertrain units answered. The adapter listened on the second " +
            "bus of the diagnostic connector (pins 3 and 11) at 125, 500 and 250 kbit/s and heard no traffic, so " +
            "nothing was sent there: this car has no bus on those pins, or it was asleep (ignition not fully on). " +
            "Standard OBD-II data above is still valid."

        private const val SECOND_BUS_HIGH_SPEED = "The second bus of the diagnostic connector (pins 3 and 11) runs at "

        /** Pins 3/11 carry a high-speed bus (HS2-CAN on newer models), not MS-CAN. */
        fun secondHighSpeedNote(bitRate: Int, answered: Boolean): String =
            SECOND_BUS_HIGH_SPEED + "${bitRate / 1000} kbit/s on this car: a second high-speed bus, not the older MS-CAN. " +
                "It was measured by listening before anything was sent, and the control units were asked at that speed." +
                (if (answered) "" else " None of the unit addresses known for the second bus answered there.")

        const val SECOND_BUS_QUIET_COUNTER_NOTE = "No traffic was heard on the second bus of the diagnostic " +
            "connector (pins 3 and 11), so the instrument cluster was not asked there. If this model keeps its " +
            "cluster on that bus, the dashboard total is missing and only the other units' values are compared."

        const val MS_CAN_COUNTER_NOTE = "On Ford models whose instrument cluster sits on the slower MS-CAN bus " +
            "(many before about 2015), the dashboard total cannot be read with this adapter (an OBDLink MX, MX+ or EX " +
            "can reach that bus) and only the other units' copies are compared."

        const val MS_CAN_COUNTER_READ_NOTE = "On older Ford models the instrument cluster on the MS-CAN bus is read " +
            "with the identifiers known from newer models: if it does not answer them, its total is missing and only " +
            "the other units' copies are compared."
    }
}
