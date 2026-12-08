package io.carreader.brands.toyota

import io.carreader.brands.toyota.data.ObdbToyotaAuris
import io.carreader.brands.toyota.data.ObdbToyotaAygo
import io.carreader.brands.toyota.data.ObdbToyotaBZ4X
import io.carreader.brands.toyota.data.ObdbToyotaCHR
import io.carreader.brands.toyota.data.ObdbToyotaCamry
import io.carreader.brands.toyota.data.ObdbToyotaCorolla
import io.carreader.brands.toyota.data.ObdbToyotaHighlander
import io.carreader.brands.toyota.data.ObdbToyotaPrius
import io.carreader.brands.toyota.data.ObdbToyotaRAV4
import io.carreader.brands.toyota.data.ObdbToyotaYaris
import io.carreader.brands.toyota.data.ObdbToyotaYarisCross
import io.carreader.core.brand.DataServices
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbBrandModule
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.link.CanExtendedAddress
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterRole
import io.carreader.core.mileage.CounterSource
import io.carreader.core.text.MessageSet

/**
 * Toyota and Lexus, read-only, on 11-bit CAN. Every unit address comes from the bundled OBDb Toyota signal sets
 * (request header and "rax", reply = request + 8). Toyota units answer two read services: UDS 0x22 (2-byte DID,
 * mostly the 2019+ TNGA units at 700, 701, 747, 7D2) and KWP2000 0x21 (1-byte local identifier, the classic engine,
 * ABS, cluster and climate blocks); both are read-only and on the WriteGuard allow-list.
 *
 * The tire pressure monitor sits behind the body gateway at 750 and is reached with ISO 15765-2 extended
 * addressing: every frame to it starts with 0x2A (OBDb "eax") and its frames back from 758 start with 0x2A too
 * (OBDb "tst" on most rows; ScanGauge's published Toyota TPMS filter checks the same byte). Other sub-units of 750
 * and units no source names are not probed. Unit names describe what OBDb reads there; Toyota's own labels are
 * not public.
 */
class ToyotaBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : ObdbBrandModule(TABLES, genericText) {
    override val id: String = ID
    override val displayName: String = "Toyota / Lexus"
    override val messages: MessageSet = ToyotaMessages

    override fun supports(vehicle: VehicleContext): Boolean = vehicle.manufacturer?.groupId == ID

    override fun units(vehicle: VehicleContext): List<EcuDescriptor> =
        if (vehicle.canBus && !vehicle.extendedCan) ALL_UNITS else emptyList()

    override fun unreachableNote(vehicle: VehicleContext): String? = when {
        !vehicle.canBus -> NO_CAN_NOTE
        vehicle.extendedCan -> EXTENDED_CAN_NOTE
        else -> null
    }

    override val accessDeniedNote: String = GATEWAY_DENIED_NOTE

    override val counterEntries: List<ObdbCounterEntry> = listOf(
        // Engine ECU copy of the odometer (KWP2000 local identifier 0x28), most models up to about 2019.
        ObdbCounterEntry(CounterRole.TOTAL, ENGINE, 0x28, DataServices.READ_DATA_BY_LOCAL_IDENTIFIER, "Odometer, engine"),
        // Hybrid control unit of the Yaris Cross and bZ4X: kilometres, 0.1 km steps.
        ObdbCounterEntry(CounterRole.TOTAL, HYBRID_CONTROL_NEW, 0x1FA6, label = "Odometer, hybrid control"),
        // Operating time: engine run time first (average speed), then the hybrid "ready" time.
        ObdbCounterEntry(CounterRole.OPERATING_TIME, ENGINE_NEW, 0x15E8, label = "Integrated engine run time"),
        ObdbCounterEntry(CounterRole.OPERATING_TIME, HYBRID_CONTROL_NEW, 0x15E8, label = "Ready-on time, total"),
    )

    /** DID 0103 "odometer in the cluster's unit" kept by the 2019+ units: value and unit byte from two OBDb rows. */
    override fun extraCounterSources(vehicle: VehicleContext, probed: Set<Int>): List<CounterSource> =
        CLUSTER_UNIT_ODOMETER_UNITS.filter { it.address.requestId in probed }.mapNotNull {
            ClusterUnitOdometer.source(it, catalog.allSignals(), vehicle.modelYear)
        }

    override fun counterNotes(vehicle: VehicleContext): List<String> = listOf(CLUSTER_NOTE)

    companion object {
        const val ID = "toyota"

        private fun unit(name: String, request: Int, obdResponse: Int? = null) =
            EcuDescriptor(request.toString(16).uppercase(), name, EcuAddress(request, request + 8), obdResponseId = obdResponse)

        val ENGINE = unit("Engine", 0x7E0)
        val TRANSMISSION = unit("Transmission", 0x7E1)
        val HYBRID_CONTROL = unit("Hybrid control", 0x7E2)
        val HV_BATTERY = unit("High-voltage battery", 0x7E3)
        // The 2019+ ids reach the same engine and transmission units that answer OBD-II on 7E8 and 7E9: in the
        // mileage check their values and the OBD-II ones are one unit each, not two witnesses.
        val ENGINE_NEW = unit("Engine (2019+ models)", 0x700, obdResponse = 0x7E8)
        val TRANSMISSION_NEW = unit("Transmission (2019+ models)", 0x701, obdResponse = 0x7E9)
        val HV_BATTERY_NEW = unit("High-voltage battery (2019+ models)", 0x747)
        val HYBRID_CONTROL_NEW = unit("Hybrid control (2019+ models)", 0x7D2)
        val CHARGING = unit("Charging control (electric models)", 0x745)
        val ABS = unit("ABS / stability control", 0x7B0)
        val DRIVETRAIN = unit("Drivetrain unit (wheel speeds, torque)", 0x7B1)
        val STEERING_ANGLE = unit("Steering angle sensor", 0x7B3)
        val INSTRUMENT_CLUSTER = unit("Instrument cluster", 0x7C0)
        val CLIMATE = unit("Air conditioning", 0x7C4)
        val PARKING_BRAKE = unit("Parking brake unit", 0x7D0)
        val AIRBAG = unit("Airbag", 0x780)

        /** Tire pressure monitor: sub-unit 0x2A behind the body gateway 750, answering from 758 with 0x2A. */
        val TIRE_PRESSURE = EcuDescriptor(
            "750/2A",
            "Tire pressure monitor",
            EcuAddress(0x750, 0x758, extendedAddress = CanExtendedAddress(0x2A, 0x2A)),
        )

        val ALL_UNITS: List<EcuDescriptor> = listOf(
            ENGINE, ENGINE_NEW, TRANSMISSION, TRANSMISSION_NEW, HYBRID_CONTROL, HYBRID_CONTROL_NEW, HV_BATTERY,
            HV_BATTERY_NEW, CHARGING, ABS, DRIVETRAIN, STEERING_ANGLE, INSTRUMENT_CLUSTER, CLIMATE, PARKING_BRAKE, AIRBAG,
            TIRE_PRESSURE,
        )

        /** Units whose DID 0103 holds the odometer in the cluster's unit (OBDb Toyota tables). */
        val CLUSTER_UNIT_ODOMETER_UNITS: List<EcuDescriptor> = listOf(ENGINE_NEW, TRANSMISSION_NEW, HV_BATTERY_NEW, HYBRID_CONTROL_NEW)

        internal val TABLES = listOf(
            ObdbToyotaYaris, ObdbToyotaYarisCross, ObdbToyotaCorolla, ObdbToyotaCHR, ObdbToyotaRAV4, ObdbToyotaPrius,
            ObdbToyotaAygo, ObdbToyotaAuris, ObdbToyotaCamry, ObdbToyotaHighlander, ObdbToyotaBZ4X,
        )

        const val NO_CAN_NOTE = "This car does not use CAN for diagnostics: Toyota control units on K-line are not " +
            "supported yet. Standard OBD-II data is still available."

        const val EXTENDED_CAN_NOTE = "This car diagnoses on 29-bit CAN, where no public source gives the Toyota " +
            "control unit addresses, so they were not probed. Standard OBD-II data is still available."

        const val GATEWAY_DENIED_NOTE = "Some control units refused to be read (security access denied or " +
            "authentication required). Recent Toyota and Lexus models can have a security gateway that needs a " +
            "registered, authenticated tool. What is shown was read normally; the refused values are missing, and " +
            "clearing fault codes will probably be refused too."

        const val CLUSTER_NOTE = "The instrument cluster's own total is not read: no public identifier is known for " +
            "it on Toyota, so the copies kept by the engine, transmission and hybrid units are compared with each other."
    }
}
