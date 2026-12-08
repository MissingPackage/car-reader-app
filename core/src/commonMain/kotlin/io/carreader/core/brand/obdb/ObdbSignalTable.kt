package io.carreader.core.brand.obdb

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.DataServices
import io.carreader.core.brand.ScaledDataItem
import io.carreader.core.brand.SignalFormat

/**
 * One OBDb signal as flattened by `tools/obdb/generate_obdb_table.py`. Format 2 has 23 columns
 * (`hdr|rax|did|din|fyFrom|fyTo|fyYears|id|path|name|bix|len|sign|blsb|mul|div|add|min|max|nullmin|nullmax|unit|map`)
 * and means Mode 0x22; format 3 adds a 24th column `svc` with the read service in hex (22, or 21 for the
 * 1-byte local identifiers Toyota still uses on CAN); format 4 adds a 25th column `eax`, the ISO 15765-2
 * extended address byte of the unit (OBDb "eax"), empty for normal addressing; format 5 adds `dyFrom|dyTo|dyYears`,
 * the model years OBDb has not verified the row for (its "dbgfilter", same shape as the year filter).
 *
 * [header] is the full CAN request id (3 hex digits for 11-bit, 8 for 29-bit, e.g. 18DA10F1) and
 * [responseId] the full response id when OBDb names it, so brands whose replies are not request + 8 work.
 */
data class ObdbSignal(
    val header: Int,
    val responseId: Int?,
    val extendedId: Boolean,
    val did: Int,
    /** Diagnostic session the ECU must be in ("din"), null for the default session. */
    val session: Int?,
    val yearFrom: Int?,
    val yearTo: Int?,
    val years: Set<Int>,
    val id: String,
    val path: String,
    val name: String,
    val format: SignalFormat,
    val source: String,
    /** Read service: [DataServices.READ_DATA_BY_IDENTIFIER] or [DataServices.READ_DATA_BY_LOCAL_IDENTIFIER]. */
    val service: Int = DataServices.READ_DATA_BY_IDENTIFIER,
    /** Extended address byte of the unit behind [header] (e.g. Toyota 750/2A), null for normal addressing. */
    val extendedAddress: Int? = null,
    /** OBDb "dbgfilter": the model years the row is not verified for, in the same shape as the year filter. */
    val unverifiedFrom: Int? = null,
    val unverifiedTo: Int? = null,
    val unverifiedYears: Set<Int> = emptySet(),
) {
    /** The row is limited to some model years. */
    val hasYearFilter: Boolean get() = yearFrom != null || yearTo != null || years.isNotEmpty()

    /** The row is not verified for some model years. */
    val hasUnverifiedYears: Boolean get() = unverifiedFrom != null || unverifiedTo != null || unverifiedYears.isNotEmpty()

    /** OBDb filter semantics: no filter = every year; otherwise from/to ranges or listed years match. */
    fun appliesTo(modelYear: Int?): Boolean {
        if (modelYear == null || !hasYearFilter) return true
        return matches(modelYear, yearFrom, yearTo, years)
    }

    /** OBDb marks the row as still unverified for [modelYear]. */
    fun unverifiedFor(modelYear: Int): Boolean = hasUnverifiedYears && matches(modelYear, unverifiedFrom, unverifiedTo, unverifiedYears)

    private fun matches(year: Int, from: Int?, to: Int?, listed: Set<Int>): Boolean {
        if (year in listed) return true
        // from <= to is an inclusive range; otherwise the bounds are alternatives (OBDb reference semantics).
        if (from != null && to != null && from <= to) return year in from..to
        if (from != null && year >= from) return true
        if (to != null && year <= to) return true
        return false
    }

    /**
     * What the model-year columns say about this row for a car of [modelYear]: null when they raise no doubt,
     * [DataFit.YEAR_UNVERIFIED] when the source has not verified the row for that year, [DataFit.YEAR_UNKNOWN] when
     * the row depends on the year and the year is not known. Rows that do not apply to a known year are filtered
     * out before ([appliesTo]).
     */
    fun yearDoubt(modelYear: Int?): DataFit? = when {
        modelYear == null -> if (hasYearFilter || hasUnverifiedYears) DataFit.YEAR_UNKNOWN else null
        unverifiedFor(modelYear) -> DataFit.YEAR_UNVERIFIED
        else -> null
    }

    /**
     * Key that treats two signals as the same measurement: same DID, bit layout, scaling, unit and enumeration.
     * Names are left out on purpose, so one value is not listed twice when two models' tables word it differently.
     */
    val layoutKey: String
        get() = with(format) { "$header:$extendedAddress:$service:$did:$bitOffset:$bitLength:$signed:$littleEndian:$mul:$div:$add:$unit:$enumMap" }

    /** "DID 1A2B", or "LID 28" for a 0x21 local identifier: how the value is addressed, for labels. */
    val identifierText: String
        get() = if (service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER) {
            "LID ${did.toString(16).uppercase().padStart(2, '0')}"
        } else {
            "DID ${did.toString(16).uppercase().padStart(4, '0')}"
        }

    /** Bits of the answer this signal reads. */
    val bits: IntRange get() = format.bitOffset until format.bitOffset + format.bitLength

    /** "up to 2019", "from 2020", "2021, 2023": the model-year filter in words, null without one. */
    val yearText: String?
        get() = when {
            years.isNotEmpty() && yearFrom == null && yearTo == null -> years.sorted().joinToString(", ")
            yearFrom != null && yearTo != null && yearFrom <= yearTo -> "$yearFrom-$yearTo"
            yearFrom != null && yearTo != null -> "up to $yearTo or from $yearFrom"
            yearFrom != null -> "from $yearFrom"
            yearTo != null -> "up to $yearTo"
            else -> null
        }

    fun toDataItem(): ScaledDataItem = ScaledDataItem(
        key = id,
        name = name,
        did = did,
        format = format,
        group = path.ifEmpty { null },
        requiredSession = session,
        source = source,
        service = service,
        origin = ObdbSignalTable.modelOf(source),
    )
}

/** A bundled OBDb table: generated text chunks plus provenance. */
interface ObdbTable {
    val source: String
    val url: String
    val chunks: Array<String>
}

object ObdbSignalTable {
    /** Columns of format 2 (Mode 0x22 only). */
    const val FIELDS = 23

    /** Columns of format 3: format 2 plus the read service. */
    const val FIELDS_WITH_SERVICE = 24

    /** Columns of format 4: format 3 plus the extended address. */
    const val FIELDS_WITH_EXTENDED_ADDRESS = 25

    /** Columns of format 5: format 4 plus the model years the row is not verified for. */
    const val FIELDS_WITH_UNVERIFIED_YEARS = 28

    private val FIELD_COUNTS = setOf(FIELDS, FIELDS_WITH_SERVICE, FIELDS_WITH_EXTENDED_ADDRESS, FIELDS_WITH_UNVERIFIED_YEARS)

    fun parse(table: ObdbTable): List<ObdbSignal> = parse(table.chunks, table.source)

    fun parse(chunks: Array<String>, source: String): List<ObdbSignal> =
        chunks.flatMap { chunk -> chunk.lineSequence().filter { it.isNotBlank() }.map { parseLine(it, source) }.toList() }

    fun parseLine(line: String, source: String): ObdbSignal {
        val f = line.split('|')
        require(f.size in FIELD_COUNTS) { "Bad OBDb row (${f.size} fields): $line" }
        fun years(i: Int): Set<Int> = f[i].takeIf { it.isNotEmpty() }?.split(',')?.map { it.toInt() }?.toSet() ?: emptySet()
        val unverified = f.size >= FIELDS_WITH_UNVERIFIED_YEARS
        fun d(i: Int): Double? = f[i].takeIf { it.isNotEmpty() }?.toDouble()
        fun n(i: Int): Int? = f[i].takeIf { it.isNotEmpty() }?.toInt()
        val map = f[22].takeIf { it.isNotEmpty() }?.split(';')?.associate {
            val eq = it.indexOf('=')
            it.substring(0, eq).toLong() to it.substring(eq + 1)
        }
        val header = f[0]
        require(header.length == 3 || header.length == 8) { "Header must be 3 or 8 hex digits: $line" }
        return ObdbSignal(
            header = header.toLong(16).toInt(),
            responseId = f[1].takeIf { it.isNotEmpty() }?.toLong(16)?.toInt(),
            extendedId = header.length == 8,
            did = f[2].toInt(16),
            session = f[3].takeIf { it.isNotEmpty() }?.toInt(16),
            yearFrom = n(4),
            yearTo = n(5),
            years = years(6),
            id = f[7],
            path = f[8],
            name = f[9],
            format = SignalFormat(
                bitOffset = n(10) ?: 0,
                bitLength = n(11)!!,
                signed = f[12] == "1",
                littleEndian = f[13] == "1",
                mul = d(14) ?: 1.0,
                div = d(15) ?: 1.0,
                add = d(16) ?: 0.0,
                min = d(17),
                max = d(18),
                nullMin = d(19),
                nullMax = d(20),
                unit = f[21].ifEmpty { "scalar" },
                enumMap = map,
            ),
            source = source,
            service = if (f.size >= FIELDS_WITH_SERVICE) f[23].toInt(16) else DataServices.READ_DATA_BY_IDENTIFIER,
            extendedAddress = if (f.size >= FIELDS_WITH_EXTENDED_ADDRESS) f[24].takeIf { it.isNotEmpty() }?.toInt(16) else null,
            unverifiedFrom = if (unverified) n(25) else null,
            unverifiedTo = if (unverified) n(26) else null,
            unverifiedYears = if (unverified) years(27) else emptySet(),
        )
    }

    /**
     * Signals for one request id (and extended address, null for normal addressing) from several model tables,
     * earlier tables first, de-duplicated by [ObdbSignal.layoutKey] and by OBDb id, each with its [DataFit].
     *
     * [modelKnown] says the tables are those of the car's own model: every row is then [DataFit.MATCHED] unless
     * its model-year columns raise a doubt. Otherwise the tables are all the brand has and the car's model is not
     * among the things the app knows, so a row counts as a value of this car only as far as the tables agree:
     * - [DataFit.COMMON]: two or more tables define the same bits the same way and none differently;
     * - [DataFit.SINGLE_MODEL]: one table only has it;
     * - [DataFit.MODEL_CONFLICT]: kept signals read overlapping bits of the same identifier with different
     *   layouts. No single answer is right for every car: each variant stays and its name gets the model of its
     *   table, plus its model years when two variants come from the same table ("Battery voltage, BCM (Fiat 500,
     *   up to 2019)").
     * A brand with a single table has nothing to compare with: its rows are [DataFit.SINGLE_MODEL].
     *
     * A known [modelYear] drops the rows that do not apply to it; rows the source has not verified for that year,
     * and year-dependent rows when the year is not known, are kept and marked ([ObdbSignal.yearDoubt]), whatever
     * the tables agree on. Two kept signals that still share a name get their identifier appended.
     */
    fun merged(
        sets: List<List<ObdbSignal>>,
        header: Int,
        modelYear: Int?,
        extendedAddress: Int? = null,
        modelKnown: Boolean = false,
    ): List<ScaledDataItem> {
        val firstByLayout = LinkedHashMap<String, ObdbSignal>()
        val tablesByLayout = HashMap<String, MutableSet<String>>()
        val ids = HashSet<String>()
        for (set in sets) for (s in set) {
            if (s.header != header || s.extendedAddress != extendedAddress || !s.appliesTo(modelYear)) continue
            tablesByLayout.getOrPut(s.layoutKey) { HashSet() } += s.source
            if (s.layoutKey !in firstByLayout && ids.add(s.id)) firstByLayout[s.layoutKey] = s
        }
        val kept = firstByLayout.values.toList()
        val byDid = kept.groupBy { it.service to it.did }
        val rivals = kept.associateWith { s ->
            byDid.getValue(s.service to s.did).filter { it !== s && it.layoutKey != s.layoutKey && it.bits.overlaps(s.bits) }
        }
        val names = kept.associateWith { s ->
            val others = rivals.getValue(s)
            if (others.isEmpty()) return@associateWith s.name
            val sameTable = others.any { it.source == s.source }
            val tag = listOfNotNull(modelOf(s.source), s.yearText.takeIf { sameTable }).joinToString(", ")
            "${s.name} ($tag)"
        }
        val counts = names.values.groupingBy { it }.eachCount()
        return kept.map { s ->
            val name = names.getValue(s)
            val unique = if ((counts[name] ?: 0) > 1) "$name (${s.identifierText})" else name
            val agreement = when {
                // Variants inside the car's own table differ by model year; the year columns speak for them.
                modelKnown -> DataFit.MATCHED
                rivals.getValue(s).isNotEmpty() -> DataFit.MODEL_CONFLICT
                tablesByLayout.getValue(s.layoutKey).size >= 2 -> DataFit.COMMON
                else -> DataFit.SINGLE_MODEL
            }
            val fit = if (agreement.verified) s.yearDoubt(modelYear) ?: agreement else agreement
            s.toDataItem().with(name = unique, fit = fit)
        }
    }

    private fun IntRange.overlaps(other: IntRange) = first <= other.last && other.first <= last

    /** "OBDb Fiat-500X" → "Fiat 500X". */
    fun modelOf(source: String): String = source.removePrefix("OBDb ").replace('-', ' ')
}
