package io.carreader.brands.mercedes

import io.carreader.brands.mercedes.data.ObdbMercedesCClass
import io.carreader.brands.mercedes.data.ObdbMercedesEClass
import io.carreader.brands.mercedes.data.ObdbMercedesEQA
import io.carreader.brands.mercedes.data.ObdbMercedesEQB
import io.carreader.brands.mercedes.data.ObdbMercedesEQV
import io.carreader.brands.mercedes.data.ObdbMercedesGClass
import io.carreader.brands.mercedes.data.ObdbMercedesGLA
import io.carreader.brands.mercedes.data.ObdbMercedesGLC
import io.carreader.brands.mercedes.data.ObdbMercedesGLE
import io.carreader.brands.mercedes.data.ObdbMercedesGLK
import io.carreader.brands.mercedes.data.ObdbMercedesMClass
import io.carreader.brands.mercedes.data.ObdbMercedesSClass
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbBrandModule
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterRole

/**
 * Mercedes-Benz passenger cars and vans, read-only, UDS on 11-bit CAN. Every unit address comes from the bundled
 * OBDb Mercedes-Benz signal sets (request header and "rax"); OBDb's verified rows cover the engine, transmission,
 * ESP, energy management and instrument cluster units, so only those are probed. The cluster is the one unit
 * whose reply id is not request + 8 (request 60A, reply 481).
 *
 * Mileage: the cluster total (60A DID 0001) is the only odometer row OBDb marks as verified. The engine copy
 * (7E0 DID 016B) is still flagged as under investigation in every Mercedes set and is not bundled, so the check
 * shows the dashboard value without a comparison ([COUNTER_NOTE]).
 *
 * smart cars are served by their own module (brands/smart): the fortwo / forfour 453 shares its electronics with
 * the Renault Twingo, not with Mercedes-Benz.
 */
class MercedesBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : ObdbBrandModule(TABLES, genericText) {
    override val id: String = ID
    override val displayName: String = "Mercedes-Benz"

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
        ObdbCounterEntry(CounterRole.DASHBOARD, INSTRUMENT_CLUSTER, 0x0001, label = "Odometer, instrument cluster"),
    )

    override fun counterNotes(vehicle: VehicleContext): List<String> = listOf(COUNTER_NOTE)

    companion object {
        const val ID = "mercedes"

        private fun unit(name: String, request: Int, reply: Int = request + 8) =
            EcuDescriptor(request.toString(16).uppercase(), name, EcuAddress(request, reply))

        val ENGINE = unit("Engine", 0x7E0)
        val TRANSMISSION = unit("Transmission", 0x7E1)
        val ESP = unit("ESP / brakes", 0x7E2)
        val ENERGY_MANAGEMENT = unit("Battery / energy management", 0x7E5)
        val INSTRUMENT_CLUSTER = unit("Instrument cluster", 0x60A, 0x481)

        val ALL_UNITS: List<EcuDescriptor> = listOf(ENGINE, TRANSMISSION, ESP, ENERGY_MANAGEMENT, INSTRUMENT_CLUSTER)

        internal val TABLES = listOf(
            ObdbMercedesCClass, ObdbMercedesEClass, ObdbMercedesSClass, ObdbMercedesGClass, ObdbMercedesGLA,
            ObdbMercedesGLC, ObdbMercedesGLE, ObdbMercedesGLK, ObdbMercedesMClass, ObdbMercedesEQA, ObdbMercedesEQB,
            ObdbMercedesEQV,
        )

        const val NO_CAN_NOTE = "This car does not use CAN for diagnostics: Mercedes-Benz control units on the older " +
            "K-line are not supported yet. Standard OBD-II data is still available."

        const val EXTENDED_CAN_NOTE = "This car diagnoses on 29-bit CAN, where no public source gives the Mercedes-Benz " +
            "control unit addresses, so they were not probed. Standard OBD-II data is still available."

        const val GATEWAY_DENIED_NOTE = "Some control units refused to be read (security access denied or " +
            "authentication required). Recent Mercedes-Benz models route diagnostics through a central gateway that " +
            "can require an authenticated tool. What is shown was read normally; the refused values are missing, and " +
            "clearing fault codes will probably be refused too."

        const val COUNTER_NOTE = "Mercedes-Benz: only the instrument cluster total has a verified public decoding. The " +
            "engine unit's copy is still unverified, so no second copy is compared and a rolled-back odometer cannot " +
            "be detected on this car yet."
    }
}
