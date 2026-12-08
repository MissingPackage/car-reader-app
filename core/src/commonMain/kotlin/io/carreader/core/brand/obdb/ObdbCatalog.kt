package io.carreader.core.brand.obdb

import io.carreader.core.brand.DataItem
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
    val signals: List<List<ObdbSignal>> by lazy { tables.map { ObdbSignalTable.parse(it) } }

    /** Every signal of every table, for tests and counter catalogs. */
    fun allSignals(): List<ObdbSignal> = signals.flatten()

    /** Measurements of the unit at [ecu], the tables merged (see [ObdbSignalTable.merged]). */
    fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> =
        ObdbSignalTable.merged(signals, ecu.address.requestId, vehicle.modelYear, ecu.address.extendedAddress?.target)

    /**
     * Counters for the [entries] whose unit is in [probed] (request ids the brand probes on this car). An entry is
     * offered only when at least one table has a row for it and every table that has one decodes it the same way:
     * an identifier read with two layouts is too doubtful to compare. Rows whose unit is not a distance (for
     * [CounterKind.DISTANCE]) or a time (for [CounterKind.OPERATING_TIME]) are ignored, so a "unit" byte that
     * shares the identifier does not count as a rival layout.
     */
    fun counterSources(
        idPrefix: String,
        entries: List<ObdbCounterEntry>,
        probed: Set<Int>,
        vehicle: VehicleContext,
    ): List<CounterSource> = entries.mapNotNull { entry ->
        if (entry.ecu.address.requestId !in probed) return@mapNotNull null
        val units = if (entry.kind == CounterKind.DISTANCE) DISTANCE_UNITS else TIME_UNITS
        val rows = allSignals().filter {
            it.header == entry.ecu.address.requestId && it.extendedAddress == entry.ecu.address.extendedAddress?.target &&
                it.service == entry.service && it.did == entry.did &&
                it.format.unit in units && it.appliesTo(vehicle.modelYear)
        }
        val signal = rows.firstOrNull() ?: return@mapNotNull null
        if (rows.any { it.format.decoding() != signal.format.decoding() || it.session != signal.session }) return@mapNotNull null
        val base = signal.toDataItem()
        val item = entry.label?.let { base.withName(it) } ?: base
        CounterSource(
            id = "$idPrefix.${entry.ecu.code}.${signal.identifierText.substringAfter(' ')}",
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

    private fun io.carreader.core.brand.ScaledDataItem.withName(newName: String) =
        io.carreader.core.brand.ScaledDataItem(key, newName, did, format, group, requiredSession, source, service)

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
) {
    val kind: CounterKind get() = if (role == CounterRole.OPERATING_TIME) CounterKind.OPERATING_TIME else CounterKind.DISTANCE
}
