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
 * ABS, PSCM...). Ford keeps a copy of the odometer in many units under the same DID DD01, which makes the mileage
 * check meaningful: the instrument panel total is compared with the engine, gearbox, brake and steering copies.
 *
 * Ford's second, slower bus (MS-CAN, pins 3 and 11, 125 kbit/s), where many models before about 2015 keep the
 * instrument cluster and body units, is probed too when the adapter can switch to it (OBDLink MX, MX+, EX: see
 * [VehicleContext.adapterBuses]): the same unit ids answer there, and they are read with the identifiers OBDb
 * gives for those ids on the high-speed bus. Whether the older MS-CAN clusters answer those identifiers is not
 * documented publicly; an identifier they refuse is simply missing. [brandScanNotes] explains a scan where only
 * the powertrain answered.
 */
class FordBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : ObdbBrandModule(TABLES, genericText) {
    override val id: String = ID
    override val displayName: String = "Ford"

    override fun supports(vehicle: VehicleContext): Boolean = vehicle.manufacturer?.groupId == ID

    override fun units(vehicle: VehicleContext): List<EcuDescriptor> = when {
        !vehicle.canBus || vehicle.extendedCan -> emptyList()
        CanBus.MS_CAN in vehicle.adapterBuses -> ALL_UNITS + MS_CAN_UNITS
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
        ObdbCounterEntry(CounterRole.DASHBOARD, BODY_CONTROL, 0xDD01, label = "Odometer, instrument panel (BCM)"),
        // The same units on MS-CAN (older models), when the adapter can reach that bus.
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER_MS, 0x404C, label = "Odometer, instrument cluster (MS-CAN)"),
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER_MS, 0x6180, label = "Odometer, instrument cluster (MS-CAN)"),
        ObdbCounterEntry(CounterRole.DASHBOARD, BODY_CONTROL_MS, 0xDD01, label = "Odometer, instrument panel (BCM, MS-CAN)"),
        // Running copies in other units (Ford DID DD01 in each), and the PCM's own totals.
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xDD01, label = "Odometer, powertrain (PCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xF4A6, label = "Vehicle odometer, powertrain (PCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, POWERTRAIN, 0xF817, label = "Total distance, lifetime (PCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, TRANSMISSION, 0xDD01, label = "Odometer, transmission (TCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, ABS, 0xDD01, label = "Odometer, brake module (ABS)"),
        ObdbCounterEntry(CounterRole.TOTAL, POWER_STEERING, 0xDD01, label = "Odometer, power steering (PSCM)"),
        ObdbCounterEntry(CounterRole.TOTAL, CRUISE_CONTROL, 0xDD01, label = "Odometer, forward sensing module"),
    )

    override fun counterNotes(vehicle: VehicleContext): List<String> =
        listOf(if (CanBus.MS_CAN in vehicle.adapterBuses) MS_CAN_COUNTER_READ_NOTE else MS_CAN_COUNTER_NOTE)

    override fun brandScanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        val present = reports.filter { it.present }.map { it.ecu.address.requestId }.toSet()
        val probedBody = reports.filter { it.ecu.address.requestId in BODY_IDS }
        val powertrainOnly = present.isNotEmpty() && present.all { it in openUnits }
        if (!powertrainOnly || probedBody.isEmpty() || probedBody.any { it.present }) return emptyList()
        val msProbed = probedBody.any { it.ecu.address.bus == CanBus.MS_CAN }
        return listOf(if (msProbed) MS_CAN_SILENT_NOTE else MS_CAN_NOTE)
    }

    companion object {
        const val ID = "ford"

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

        private fun msUnit(name: String, request: Int) =
            EcuDescriptor("${request.toString(16).uppercase()}-MS", name, EcuAddress(request, request + 8, bus = CanBus.MS_CAN))

        val INSTRUMENT_CLUSTER_MS = msUnit("Instrument cluster (IPC, MS-CAN)", 0x720)
        val BODY_CONTROL_MS = msUnit("Body control (BCM, MS-CAN)", 0x726)

        /** Units probed on MS-CAN when the adapter can reach it: the cluster and body units of older models. */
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

        const val MS_CAN_SILENT_NOTE = "Only the powertrain units answered, on both the high-speed and the MS-CAN " +
            "bus. The ignition may not be fully on, or this model's cluster and body units use addresses not known " +
            "yet. Standard OBD-II data above is still valid."

        const val MS_CAN_COUNTER_NOTE = "On Ford models whose instrument cluster sits on the slower MS-CAN bus " +
            "(many before about 2015), the dashboard total cannot be read with this adapter (an OBDLink MX, MX+ or EX " +
            "can reach that bus) and only the other units' copies are compared."

        const val MS_CAN_COUNTER_READ_NOTE = "On older Ford models the instrument cluster on the MS-CAN bus is read " +
            "with the identifiers known from newer models: if it does not answer them, its total is missing and only " +
            "the other units' copies are compared."
    }
}
