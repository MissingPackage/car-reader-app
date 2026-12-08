package io.carreader.core.brand.obdb

import io.carreader.core.brand.DataItem
import io.carreader.core.brand.DataSource
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.GatewayFinding
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.IdentificationDid
import io.carreader.core.brand.SecureGatewayCheck
import io.carreader.core.brand.UdsBrandModule
import io.carreader.core.brand.VehicleContext
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.mileage.CounterSource
import io.carreader.core.text.CoreMessages

/**
 * Reusable base for a brand with one diagnostic architecture whose unit addresses and measurements come from
 * bundled OBDb tables (Toyota, Ford). A brand supplies only data: its [tables], the [units] it probes, its
 * mileage [counterEntries] and the texts of its notes. Scan, identification, DTCs and reads are the shared
 * [UdsBrandModule] algorithms; measurements are the tables merged (the session does not know the model).
 */
abstract class ObdbBrandModule(
    tables: List<ObdbTable>,
    genericText: GenericDtcText = GenericDtcText.Sae,
) : UdsBrandModule(genericText) {

    val catalog = ObdbCatalog(tables)

    override val dataSources: List<DataSource> get() = catalog.sources

    /** Units to probe on this car, most important first; empty when the car's bus cannot reach them. */
    protected abstract fun units(vehicle: VehicleContext): List<EcuDescriptor>

    /**
     * The tables of this car's own model, when the brand can tell the model (usually from the VIN's model code);
     * null when it cannot. With a known model only its tables are used and their rows count as this car's; with
     * null all tables are merged and every row says how far they agree ([io.carreader.core.brand.DataFit]).
     */
    protected open fun modelTables(vehicle: VehicleContext): List<ObdbTable>? = null

    /** For an unknown model, offer a counter only when two model tables or more have its row. */
    protected open val commonCountersOnly: Boolean = false

    /** Mileage and operating-time counters, in the order the analyzer should prefer them. */
    protected open val counterEntries: List<ObdbCounterEntry> = emptyList()

    /**
     * Counters that need more than one OBDb row to decode (e.g. a value whose unit sits in another byte),
     * read after [counterEntries]. [probed] holds the request ids probed on this car.
     */
    protected open fun extraCounterSources(vehicle: VehicleContext, probed: Set<Int>): List<CounterSource> = emptyList()

    /** What the brand's mileage check cannot read (English, shown with the result). */
    protected open fun counterNotes(vehicle: VehicleContext): List<String> = emptyList()

    /** Request ids every car answers without gateway authentication (the OBD emission units). */
    protected open val openUnits: Set<Int> = (0x7E0..0x7E7).toSet()

    /** Note when a unit refused to be read with an access-control answer; null when the brand has none. */
    protected open val accessDeniedNote: String? = null

    /** Note when the car does not diagnose on a bus the brand's units use (e.g. K-line, or 29-bit CAN). */
    protected open fun unreachableNote(vehicle: VehicleContext): String? = null

    public override fun ecuCatalog(vehicle: VehicleContext): List<EcuDescriptor> = units(vehicle)

    override val identificationDids: List<IdentificationDid> = IsoIdentification.DIDS

    override fun dataCatalog(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> {
        if (units(vehicle).none { it.address == ecu.address }) return emptyList()
        return catalog.dataItems(ecu, vehicle, modelTables(vehicle))
    }

    override val counterCatalog: CounterCatalog by lazy {
        object : CounterCatalog {
            override fun sources(vehicle: VehicleContext): List<CounterSource> {
                val units = units(vehicle)
                val probed = units.map { it.address.requestId }.toSet()
                // Same id on another bus or extended address is another unit: offer only the entries of probed units.
                val entries = counterEntries.filter { entry -> units.any { it.address == entry.ecu.address } }
                return catalog.counterSources(id, entries, probed, vehicle, modelTables(vehicle), commonCountersOnly) +
                    extraCounterSources(vehicle, probed)
            }

            override fun notes(vehicle: VehicleContext): List<String> = counterNotes(vehicle)
        }
    }

    override fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        unreachableNote(vehicle)?.let { if (units(vehicle).isEmpty()) return listOf(it) }
        val notes = ArrayList<String>()
        val denied = accessDeniedNote
        if (denied != null && SecureGatewayCheck.assess(reports, openUnits, obdReachable = vehicle.vin != null) == GatewayFinding.ACCESS_DENIED) {
            notes += denied
        }
        notes += brandScanNotes(vehicle, reports)
        return notes
    }

    /** Further brand observations over a whole scan. */
    protected open fun brandScanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> = emptyList()
}

/** ISO 14229-1 identification DIDs; units that lack one answer 0x31 and the value is skipped. */
object IsoIdentification {
    val DIDS: List<IdentificationDid> = listOf(
        IdentificationDid(CoreMessages.ID_PART_NUMBER.text(), 0xF187),
        IdentificationDid(CoreMessages.ID_SUPPLIER.text(), 0xF18A),
        IdentificationDid(CoreMessages.ID_HARDWARE_NUMBER.text(), 0xF191),
        IdentificationDid(CoreMessages.ID_SUPPLIER_SW_NUMBER.text(), 0xF194),
        IdentificationDid(CoreMessages.ID_SUPPLIER_SW_VERSION.text(), 0xF195),
        IdentificationDid(CoreMessages.ID_SYSTEM_NAME.text(), 0xF197),
        IdentificationDid(CoreMessages.ID_SERIAL_NUMBER.text(), 0xF18C),
        IdentificationDid(CoreMessages.ID_VIN.text(), 0xF190),
    )
}
