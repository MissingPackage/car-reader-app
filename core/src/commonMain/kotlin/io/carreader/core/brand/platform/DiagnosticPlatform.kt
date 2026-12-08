package io.carreader.core.brand.platform

import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.IdentificationDid
import io.carreader.core.brand.UdsBrandModule
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.IsoIdentification
import io.carreader.core.brand.obdb.ObdbCatalog
import io.carreader.core.brand.obdb.ObdbSignal
import io.carreader.core.brand.obdb.ObdbTable

/**
 * Port: one electrical architecture inside a brand whose cars do not all share one (Stellantis: FCA and PSA;
 * smart: the Mercedes-based 451 and the Renault-based 453). An implementation supplies the units it can reach on
 * the connected bus and the measurements of each. The scan algorithm stays the shared [UdsBrandModule].
 */
interface DiagnosticPlatform {
    /** Short name for logs and tests ("PSA", "GEN_453"). */
    val name: String

    /** Units to probe on this car's bus, most important first. Empty when the platform cannot be reached on it. */
    fun ecus(vehicle: VehicleContext): List<EcuDescriptor>

    fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem>

    /** Request ids every car answers without gateway authentication (the OBD emission units). */
    val openUnits: Set<Int>
}

/**
 * The platforms whose request ids are sent to a car, in probing order, and whether the choice is [certain]
 * (the VIN or a measurement settles it) or a cautious attempt. A silent scan is explained differently in the
 * two cases.
 */
data class PlatformChoice<out P : DiagnosticPlatform>(val platforms: List<P>, val certain: Boolean)

/** A platform whose measurements come from bundled OBDb tables, merged when the exact model is unknown. */
abstract class ObdbBackedPlatform(tables: List<ObdbTable>) : DiagnosticPlatform {
    val catalog = ObdbCatalog(tables)

    /** Every signal of every table, for tests and catalogs. */
    fun allSignals(): List<ObdbSignal> = catalog.allSignals()

    override fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> {
        if (ecus(vehicle).none { it.address == ecu.address }) return emptyList()
        return catalog.dataItems(ecu, vehicle)
    }
}

/**
 * Reusable base for a brand with several architectures. The brand supplies its platforms and one decision,
 * [choosePlatforms]: which of them this car is asked on, from what is known and measured about the car (VIN,
 * bus, traffic heard on the connector). Units and measurements then follow from the chosen platforms.
 */
abstract class PlatformBrandModule<P : DiagnosticPlatform>(genericText: GenericDtcText = GenericDtcText.Sae) : UdsBrandModule(genericText) {

    /** Which platforms' request ids are sent to this car. Never returns a platform the car's bus cannot reach. */
    abstract fun choosePlatforms(vehicle: VehicleContext): PlatformChoice<P>

    /** Platforms worth probing for this car, in probing order. */
    fun platformsFor(vehicle: VehicleContext): List<P> = choosePlatforms(vehicle).platforms

    public override fun ecuCatalog(vehicle: VehicleContext): List<EcuDescriptor> =
        platformsFor(vehicle).flatMap { it.ecus(vehicle) }.distinctBy { it.address }

    /** ISO 14229-1 identification DIDs; units that lack one answer 0x31 and the value is skipped. */
    override val identificationDids: List<IdentificationDid> = IsoIdentification.DIDS

    override fun dataCatalog(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> =
        platformsFor(vehicle).firstNotNullOfOrNull { p -> p.dataItems(ecu, vehicle).ifEmpty { null } } ?: emptyList()
}
