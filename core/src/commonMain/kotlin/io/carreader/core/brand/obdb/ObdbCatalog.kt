package io.carreader.core.brand.obdb

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.DataSource
import io.carreader.core.brand.DataServices
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.VehicleContext
import io.carreader.core.mileage.CounterKind
import io.carreader.core.mileage.CounterOrigin
import io.carreader.core.mileage.CounterRole
import io.carreader.core.mileage.CounterSource

/**
 * The bundled OBDb tables of one brand (or platform), parsed once. Reused by every OBDb-backed brand adapter:
 * measurements for a unit come from [dataItems], mileage counters from [counterSources].
 */
class ObdbCatalog(private val tables: List<ObdbTable>) {
    private val parsed: Map<ObdbTable, List<ObdbSignal>> by lazy { tables.associateWith { ObdbSignalTable.parse(it) } }

    val signals: List<List<ObdbSignal>> get() = tables.map(parsed::getValue)

    /** Where each bundled table comes from. */
    val sources: List<DataSource> get() = tables.map { DataSource(it.source, it.url) }

    /** Every signal of every table, for tests and counter catalogs. */
    fun allSignals(): List<ObdbSignal> = signals.flatten()

    /** The signals of the car's own [model] tables when the model is known, else of every table. */
    private fun signalsFor(model: List<ObdbTable>?): List<List<ObdbSignal>> =
        (model ?: tables).map { parsed[it] ?: ObdbSignalTable.parse(it) }

    /**
     * Measurements of the unit at [ecu]. [model] holds the tables of the car's own model when the brand could tell
     * it (from the VIN); with null every table is merged and each item says how far the tables agree on it
     * (see [ObdbSignalTable.merged]).
     */
    fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext, model: List<ObdbTable>? = null): List<DataItem> =
        ObdbSignalTable.merged(
            signalsFor(model), ecu.address.requestId, vehicle.modelYear, ecu.address.extendedAddress?.target,
            modelKnown = model != null,
        )

    /**
     * Counters for the [entries] whose unit is in [probed] (request ids the brand probes on this car). An entry is
     * offered only when at least one table has a row for it and every table that has one decodes it the same way:
     * an identifier read with two layouts is too doubtful to compare. Rows whose unit is not a distance (for
     * [CounterKind.DISTANCE]) or a time (for [CounterKind.OPERATING_TIME]) are ignored, so a "unit" byte that
     * shares the identifier does not count as a rival layout.
     *
     * With a known [model] only its own tables are consulted. [commonOnly] asks more of an unknown model: the row
     * must be in two tables or more. Each counter's item carries its [DataFit], so a total read through a row the
     * source has not verified for this model year is shown as such ([CounterSource.fit]).
     */
    fun counterSources(
        idPrefix: String,
        entries: List<ObdbCounterEntry>,
        probed: Set<Int>,
        vehicle: VehicleContext,
        model: List<ObdbTable>? = null,
        commonOnly: Boolean = false,
    ): List<CounterSource> = entries.mapNotNull { entry ->
        if (entry.ecu.address.requestId !in probed) return@mapNotNull null
        val units = if (entry.kind == CounterKind.DISTANCE) DISTANCE_UNITS else TIME_UNITS
        val year = vehicle.modelYear
        val rows = signalsFor(model).flatten().filter {
            it.header == entry.ecu.address.requestId && it.extendedAddress == entry.ecu.address.extendedAddress?.target &&
                it.service == entry.service && it.did == entry.did &&
                (entry.bitOffset == null || it.format.bitOffset == entry.bitOffset) &&
                it.format.unit in units && it.appliesTo(year)
        }
        val signal = rows.firstOrNull() ?: return@mapNotNull null
        if (rows.any { it.format.decoding() != signal.format.decoding() || it.session != signal.session }) return@mapNotNull null
        val tableCount = rows.map { it.source }.distinct().size
        if (model == null && commonOnly && tableCount < 2) return@mapNotNull null
        val agreement = when {
            model != null -> DataFit.MATCHED
            tableCount >= 2 -> DataFit.COMMON
            else -> DataFit.SINGLE_MODEL
        }
        // The doubt of the row that will be read; a row verified for the year in any table settles it.
        val doubt = rows.map { it.yearDoubt(year) }.let { doubts -> if (doubts.any { it == null }) null else doubts.first() }
        val base = signal.toDataItem().with(fit = if (agreement.verified) doubt ?: agreement else agreement)
        val item = entry.label?.let { base.with(name = it) } ?: base
        CounterSource(
            id = if (entry.idFromRow) "$idPrefix.${signal.id}" else "$idPrefix.${entry.ecu.code}.${signal.identifierText.substringAfter(' ')}",
            kind = entry.kind,
            role = entry.role,
            label = entry.label ?: signal.name,
            origin = CounterOrigin.BrandData(entry.ecu, item),
            provenance = "${rows.map { it.source }.distinct().joinToString(", ")}, ${entry.ecu.code}/${signal.identifierText.removePrefix("DID ")}",
            // The field with every bit set, not OBDb's display maximum: see ScaledDataItem.counterCeiling.
            ceiling = base.counterCeiling,
            sharedSignal = entry.sharedSignal,
        )
    }

    private fun io.carreader.core.brand.SignalFormat.decoding() = copy(min = null, max = null, nullMin = null, nullMax = null)

    companion object {
        /** OBDb units that are distances the mileage check can convert. */
        val DISTANCE_UNITS = setOf("kilometers", "miles")

        /** OBDb units that are operating times the mileage check can convert. */
        val TIME_UNITS = setOf("hours", "minutes", "seconds")
    }
}

/**
 * One mileage or operating-time counter a brand reads from its OBDb rows: the unit, the read service and the
 * identifier. Scaling and name come from the row; [label] replaces the name when tables word it differently.
 */
data class ObdbCounterEntry(
    val role: CounterRole,
    val ecu: EcuDescriptor,
    val did: Int,
    val service: Int = DataServices.READ_DATA_BY_IDENTIFIER,
    val label: String? = null,
    /** See [CounterSource.sharedSignal]: set when the identifier reports a value the unit receives from the network. */
    val sharedSignal: String? = null,
    /** Pins one signal when the identifier carries several values of the same kind (two mileage stamps in one DID). */
    val bitOffset: Int? = null,
    /** Name the counter after the table row ("vag.PASSAT_ODO") instead of unit and identifier. */
    val idFromRow: Boolean = false,
) {
    val kind: CounterKind get() = if (role == CounterRole.OPERATING_TIME) CounterKind.OPERATING_TIME else CounterKind.DISTANCE
}
