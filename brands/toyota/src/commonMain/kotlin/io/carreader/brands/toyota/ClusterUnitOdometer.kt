package io.carreader.brands.toyota

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.DataServices
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.SignalFormat
import io.carreader.core.brand.obdb.ObdbSignal
import io.carreader.core.mileage.CounterKind
import io.carreader.core.mileage.CounterOrigin
import io.carreader.core.mileage.CounterRole
import io.carreader.core.mileage.CounterSource
import io.carreader.core.obd2.LiveValue
import io.carreader.core.obd2.ValueState
import io.carreader.core.text.CoreMessages

/**
 * Toyota DID 0103 on the 2019+ units: byte 0 is the instrument cluster's unit (1 = kilometres, 2 = miles) and the
 * next 24 bits are the odometer in that unit. OBDb lists them as two rows ("Odometer unit", "Odometer, in the
 * cluster's unit"); this item reads both from one answer and reports the value with its real unit, so the mileage
 * check converts miles. Any other unit code is reported without a unit and the check shows it as unknown.
 */
class ClusterUnitOdometer(
    override val key: String,
    override val name: String,
    private val unitFormat: SignalFormat,
    private val valueFormat: SignalFormat,
    override val fit: DataFit = DataFit.MATCHED,
) : DataItem {
    override val did: Int = DID
    override val service: Int = DataServices.READ_DATA_BY_IDENTIFIER
    override val unit: String = "km"

    override fun decode(data: ByteArray): LiveValue {
        val unitCode = unitFormat.extractRaw(data)
        val value = valueFormat.scale(valueFormat.extractRaw(data))
        val symbol = when (unitCode) {
            1L -> "km"
            2L -> "mi"
            else -> ""
        }
        val text = when {
            value == null -> CoreMessages.VALUE_NOT_AVAILABLE.text()
            symbol.isEmpty() -> CoreMessages.VALUE_UNKNOWN_UNIT_CODE.text(value.toLong(), unitCode)
            else -> "${value.toLong()} $symbol"
        }
        val state = when {
            value == null -> ValueState.NOT_AVAILABLE
            symbol.isEmpty() -> ValueState.UNKNOWN_UNIT
            else -> ValueState.OK
        }
        return LiveValue(key, name, value, symbol, text, state = state)
    }

    companion object {
        const val DID = 0x0103

        /** [CounterSource.sharedSignal] of DID 0103: the cluster's odometer as the units receive it. */
        const val SHARED_SIGNAL = "toyota.0103"

        /**
         * The counter for [ecu] when the bundled tables agree on both rows of its DID 0103 (unit byte at bits 0-7
         * with codes 1 and 2, value at bits 8-31); null when a table lacks a row or reads it another way.
         *
         * The model is not known, so the rows count as describing this car only when two tables or more have them
         * ([DataFit.COMMON]) and the source raises no model-year doubt on the pair that is read; the mileage check
         * shows any other reading without counting it. The value is the cluster's total as the unit receives it
         * (the answer carries the cluster's display unit), so every unit's reading is one [SHARED_SIGNAL].
         */
        fun source(ecu: EcuDescriptor, signals: List<ObdbSignal>, modelYear: Int?): CounterSource? {
            val rows = signals.filter {
                it.header == ecu.address.requestId && it.service == DataServices.READ_DATA_BY_IDENTIFIER &&
                    it.did == DID && it.appliesTo(modelYear)
            }
            val unitRows = rows.filter { it.format.bitOffset == 0 && it.format.bitLength == 8 && it.format.enumMap != null }
            val valueRows = rows.filter { it.format.bitOffset == 8 && it.format.bitLength == 24 && it.format.enumMap == null }
            if (unitRows.isEmpty() || valueRows.isEmpty() || unitRows.size + valueRows.size != rows.size) return null
            val unitFormat = unitRows.first().format
            val valueFormat = valueRows.first().format
            if (unitRows.any { it.format.enumMap != unitFormat.enumMap }) return null
            if (valueRows.any { it.format.copy(max = null, nullMax = null) != valueFormat.copy(max = null, nullMax = null) }) return null
            val labels = unitFormat.enumMap.orEmpty().mapValues { it.value.lowercase() }
            if (labels[1L] != "kilometers" || labels[2L] != "miles") return null
            val tables = valueRows.map { it.source }.distinct().size
            val agreement = if (tables >= 2) DataFit.COMMON else DataFit.SINGLE_MODEL
            // A pair of rows verified for the year in any table settles the doubt, as for the other counters.
            fun doubt(rows: List<ObdbSignal>) =
                rows.map { it.yearDoubt(modelYear) }.let { doubts -> if (doubts.any { it == null }) null else doubts.first() }
            val fit = if (agreement.verified) doubt(valueRows) ?: doubt(unitRows) ?: agreement else agreement
            val item = ClusterUnitOdometer("toyota.${ecu.code}.0103", "Odometer, ${ecu.name}", unitFormat, valueFormat, fit)
            return CounterSource(
                id = "toyota.${ecu.code}.0103",
                kind = CounterKind.DISTANCE,
                role = CounterRole.TOTAL,
                label = "Odometer, in the cluster's unit",
                origin = CounterOrigin.BrandData(ecu, item),
                provenance = "${(unitRows + valueRows).map { it.source }.distinct().joinToString(", ")}, ${ecu.code}/0103",
                ceiling = 16_777_215.0,
                sharedSignal = SHARED_SIGNAL,
            )
        }
    }
}
