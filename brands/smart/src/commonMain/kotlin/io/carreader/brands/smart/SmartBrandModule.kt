package io.carreader.brands.smart

import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.platform.DiagnosticPlatform
import io.carreader.core.brand.platform.PlatformBrandModule
import io.carreader.core.brand.platform.PlatformChoice
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.mileage.CounterSource
import io.carreader.core.text.MessageSet

/**
 * smart (Mercedes-Benz group), read-only, UDS and KWP2000 on 11-bit CAN. Two diagnostic architectures, told
 * apart by the model code in VIN positions 4-6 ([platformOf]):
 * - [SmartPlatform.GEN_451]: fortwo 451 (2007-2014, incl. electric drive), Mercedes-style units: engine 7E0,
 *   gearbox 7E1 and, on the electric drive, the drive cooling unit 7E5, HV battery 7E7 and charger 61A (reply 483);
 * - [SmartPlatform.GEN_453]: fortwo / forfour 453 (2014-2024, incl. EQ), built with Renault on the Twingo III
 *   platform, Renault-style units: engine 7E0, cluster 743, body control 745, EV supervisor 7E4, HV battery 79B
 *   (reply 7BB), charger 792 (reply 793).
 *
 * The unit addresses come from the OBDb smart fortwo signal set. Every measurement row in it is still flagged as
 * under investigation (and a few were copied from the Mercedes EQA), so no live data is bundled: the scan reads
 * identification and fault codes, and [NO_LIVE_DATA_NOTE] says why measurements are missing. Without a VIN, or
 * with a model code this module does not know (fortwo 450, roadster 452, forfour 454), no smart unit is probed:
 * the two architectures use different ids and the older models other buses.
 *
 * Not served: smart #1 / #3 (2022+, built by Geely in China), whose WMI and diagnostics have no public source yet.
 */
class SmartBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : PlatformBrandModule<SmartPlatform>(genericText) {
    override val id: String = ID
    override val displayName: String = "smart"
    override val messages: MessageSet = SmartMessages

    override fun supports(vehicle: VehicleContext): Boolean = vehicle.manufacturer?.groupId == ID

    /** The model code in the VIN names the architecture; without it no smart unit is asked. */
    override fun choosePlatforms(vehicle: VehicleContext): PlatformChoice<SmartPlatform> =
        PlatformChoice(listOfNotNull(platformOf(vehicle)).filter { it.ecus(vehicle).isNotEmpty() }, certain = true)

    private fun unreachableNote(vehicle: VehicleContext): String? = when {
        !vehicle.canBus -> NO_CAN_NOTE
        vehicle.extendedCan -> EXTENDED_CAN_NOTE
        vehicle.vin == null -> NO_VIN_NOTE
        platformOf(vehicle) == null -> UNKNOWN_MODEL_NOTE
        else -> null
    }

    override fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        unreachableNote(vehicle)?.let { if (ecuCatalog(vehicle).isEmpty()) return listOf(it) }
        return if (reports.any { it.present }) listOf(NO_LIVE_DATA_NOTE) else emptyList()
    }

    override val counterCatalog: CounterCatalog = object : CounterCatalog {
        override fun sources(vehicle: VehicleContext): List<CounterSource> = emptyList()
        override fun notes(vehicle: VehicleContext): List<String> = listOf(COUNTER_NOTE)
    }

    companion object {
        const val ID = "smart"

        /** The architecture of this car from its model code (VIN positions 4-6), null when unknown. */
        fun platformOf(vehicle: VehicleContext): SmartPlatform? {
            val code = vehicle.vin?.vds?.take(3) ?: return null
            return SmartPlatform.entries.firstOrNull { code == it.modelCode }
        }

        const val NO_CAN_NOTE = "This car does not use CAN for diagnostics (older smart models use the K-line): " +
            "smart control units are not supported on it. Standard OBD-II data is still available."

        const val EXTENDED_CAN_NOTE = "This car diagnoses on 29-bit CAN, where no public source gives the smart " +
            "control unit addresses, so they were not probed. Standard OBD-II data is still available."

        const val NO_VIN_NOTE = "The car did not report its VIN, so the smart model (fortwo 451 or 453 generation) " +
            "could not be told and no smart control unit was probed. Standard OBD-II data is still available."

        const val UNKNOWN_MODEL_NOTE = "This smart model is not covered yet: only the fortwo 451 (2007-2014) and the " +
            "fortwo / forfour 453 (2014-2024) are known. No smart control unit was probed; standard OBD-II data is " +
            "still available."

        const val NO_LIVE_DATA_NOTE = "smart: identification and fault codes are read, but no live measurements are " +
            "shown for smart control units yet. The only public source for them still marks every value as unverified."

        const val COUNTER_NOTE = "smart: no control unit odometer has a verified public decoding yet, so the " +
            "dashboard total cannot be compared with other units on this car."
    }
}

/** A smart diagnostic architecture, keyed by the model code in VIN positions 4-6. */
enum class SmartPlatform(val modelCode: String, val units: List<EcuDescriptor>) : DiagnosticPlatform {
    GEN_451(
        "451",
        listOf(
            unit("Engine", 0x7E0),
            unit("Transmission", 0x7E1),
            unit("Electric drive cooling", 0x7E5),
            unit("High-voltage battery", 0x7E7),
            unit("On-board charger", 0x61A, 0x483),
        ),
    ),
    GEN_453(
        "453",
        listOf(
            unit("Engine", 0x7E0),
            unit("Instrument cluster", 0x743, 0x763),
            unit("Body control (UCH)", 0x745, 0x765),
            unit("EV supervisor (EVC)", 0x7E4),
            unit("High-voltage battery (LBC)", 0x79B, 0x7BB),
            unit("On-board charger", 0x792, 0x793),
        ),
    ),
    ;

    /** Both generations diagnose on 11-bit CAN only. */
    override fun ecus(vehicle: VehicleContext): List<EcuDescriptor> =
        if (vehicle.canBus && !vehicle.extendedCan) units else emptyList()

    /** Every measurement row of the only public source is still unverified, so none is bundled. */
    override fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> = emptyList()

    override val openUnits: Set<Int> = (0x7E0..0x7E7).toSet()
}

private fun unit(name: String, request: Int, reply: Int = request + 8) =
    EcuDescriptor(request.toString(16).uppercase(), name, EcuAddress(request, reply))
