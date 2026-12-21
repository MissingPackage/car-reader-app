package io.carreader.core.history

import io.carreader.core.util.toHex

/** One data identifier stored in a fault's snapshot, with the bytes the unit kept for it. */
class SnapshotField(val did: Int, val data: ByteArray) {
    override fun toString(): String = "${did.toString(16).uppercase().padStart(4, '0')}=${data.toHex()}"
}

/**
 * One snapshot record of a fault (ISO 14229-1 DTCSnapshotRecord): the values the unit stored when the fault was
 * seen. [complete] is false when the record could not be split to its end (the length of a field is unknown).
 */
class SnapshotRecord(val number: Int, val fields: List<SnapshotField>, val complete: Boolean)

/**
 * What [SnapshotParser.parse] made of a 0x19 0x04 answer. [missingLength] is the data identifier whose length was
 * needed to go on: parsing stopped there and [rest] holds the bytes from that identifier on.
 */
class SnapshotParse(
    val dtc: Int,
    val status: Int,
    val records: List<SnapshotRecord>,
    val missingLength: Int?,
    val rest: ByteArray,
    /** The number of the record parsing stopped in; null when the answer was read to its end. */
    val stuckRecord: Int? = null,
)

/**
 * Splits the answer to ReadDTCInformation 0x04 (reportDTCSnapshotRecordByDTCNumber), ISO 14229-1:
 * `<DTC 3> <status> (<record number> <number of identifiers> (<DID 2> <data>)*)*`.
 *
 * The answer does not say how long each identifier's data is: only the maker's description does. The lengths
 * come from [lengths] (the brand's tables, or the length of the same identifier read live from the same unit,
 * which is the length it has in the snapshot). Where a length is not known, nothing is guessed: parsing stops and
 * [SnapshotParse.missingLength] says which identifier it needs. In [singleRecord] mode (the request named one
 * record number) the last identifier of the record takes what is left, since nothing can follow it.
 */
object SnapshotParser {
    fun parse(body: ByteArray, lengths: Map<Int, Int>, singleRecord: Boolean = false): SnapshotParse {
        require(body.size >= 4) { "Snapshot answer too short: ${body.toHex()}" }
        val dtc = (body.u8(0) shl 16) or (body.u8(1) shl 8) or body.u8(2)
        val status = body.u8(3)
        val records = ArrayList<SnapshotRecord>()
        var i = 4
        while (i + 2 <= body.size) {
            val number = body.u8(i)
            val count = body.u8(i + 1)
            val start = i
            i += 2
            val fields = ArrayList<SnapshotField>()
            var n = 0
            // A count of 0 means the unit did not state it: only a single-record answer can then be read to its end.
            while (if (count == 0) singleRecord && i + 2 <= body.size else n < count) {
                if (i + 2 > body.size) return stop(dtc, status, records, number, fields, null, body, start)
                val did = (body.u8(i) shl 8) or body.u8(i + 1)
                val last = singleRecord && (if (count == 0) false else n == count - 1)
                val length = lengths[did] ?: if (last) body.size - i - 2 else null
                if (length == null || i + 2 + length > body.size) {
                    return stop(dtc, status, records, number, fields, did.takeIf { length == null }, body, i)
                }
                fields += SnapshotField(did, body.copyOfRange(i + 2, i + 2 + length))
                i += 2 + length
                n++
            }
            records += SnapshotRecord(number, fields, complete = true)
        }
        return SnapshotParse(dtc, status, records, null, body.copyOfRange(minOf(i, body.size), body.size))
    }

    private fun stop(
        dtc: Int, status: Int, records: MutableList<SnapshotRecord>, number: Int, fields: List<SnapshotField>,
        missing: Int?, body: ByteArray, from: Int,
    ): SnapshotParse {
        if (fields.isNotEmpty()) records += SnapshotRecord(number, fields, complete = false)
        return SnapshotParse(dtc, status, records, missing, body.copyOfRange(from, body.size), stuckRecord = number)
    }

    private fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF
}

/** Where a mileage sits in a data identifier: a big-endian unsigned field of [length] bytes, times [kmPerCount]. */
data class MileageLayout(val offset: Int, val length: Int, val kmPerCount: Double) {
    fun decode(data: ByteArray): Double? {
        if (offset + length > data.size) return null
        var raw = 0L
        for (k in 0 until length) raw = (raw shl 8) or (data[offset + k].toLong() and 0xFF)
        if (raw == (1L shl (8 * length)) - 1) return null // every bit set: "no value"
        return raw * kmPerCount
    }
}

/** How a date is written in a data identifier. */
enum class DateEncoding(val length: Int) {
    /** `YY MM DD` in packed BCD, 20YY. */
    BCD_YYMMDD(3),

    /** `CC YY MM DD` in packed BCD. */
    BCD_CCYYMMDD(4),

    /** `YY MM DD` as binary numbers, 2000 + YY. */
    BINARY_YYMMDD(3),

    /** `YYYY MM DD`: a 16-bit big-endian year, then month and day as binary numbers. */
    BINARY_YYYYMMDD(4),
}

/** Where a date sits in a data identifier. */
data class DateLayout(val offset: Int, val encoding: DateEncoding) {
    fun decode(data: ByteArray): CalendarDate? {
        if (offset + encoding.length > data.size) return null
        fun b(k: Int) = data[offset + k].toInt() and 0xFF
        fun bcd(v: Int): Int? = if (v shr 4 > 9 || v and 0x0F > 9) null else (v shr 4) * 10 + (v and 0x0F)
        return when (encoding) {
            DateEncoding.BCD_YYMMDD -> {
                val y = bcd(b(0)) ?: return null
                CalendarDate.of(2000 + y, bcd(b(1)) ?: return null, bcd(b(2)) ?: return null)
            }
            DateEncoding.BCD_CCYYMMDD -> {
                val c = bcd(b(0)) ?: return null
                val y = bcd(b(1)) ?: return null
                CalendarDate.of(c * 100 + y, bcd(b(2)) ?: return null, bcd(b(3)) ?: return null)
            }
            DateEncoding.BINARY_YYMMDD -> CalendarDate.of(2000 + b(0), b(1), b(2))
            DateEncoding.BINARY_YYYYMMDD -> CalendarDate.of((b(0) shl 8) or b(1), b(2), b(3))
        }
    }
}

/**
 * Finds out, by measurement, which bytes of a data identifier hold the mileage or the date. The maker's
 * description of the snapshot identifiers is not public, so the meaning is not assumed: the same identifier is
 * read live from the same unit, and its live value is compared with what the car shows now.
 *
 * - Mileage: a window of 2 to 4 bytes that, read as an unsigned big-endian count of km (or of 0.1 km), equals the
 *   dashboard mileage read in the same session within [MATCH_KM] or [MATCH_FRACTION]. A wrong window lands on
 *   that number by chance about once in a million; the dashboard must be at least [MIN_DASHBOARD_KM], below which
 *   small numbers would meet too easily.
 * - Date: a window that, in one of the [DateEncoding]s, gives a date within [DATE_SLACK_DAYS] of today.
 *
 * When two different layouts fit (other than a longer window that only adds leading zero bytes), the identifier is
 * ambiguous and is not used.
 */
object FieldIdentifier {
    const val MATCH_KM = 20.0
    const val MATCH_FRACTION = 0.002
    const val MIN_DASHBOARD_KM = 1_000.0
    const val DATE_SLACK_DAYS = 3L

    private val scales = listOf(1.0, 0.1)

    fun mileage(live: ByteArray, dashboardKm: Double?): MileageLayout? {
        if (dashboardKm == null || dashboardKm < MIN_DASHBOARD_KM) return null
        val tolerance = maxOf(MATCH_KM, dashboardKm * MATCH_FRACTION)
        val matches = ArrayList<MileageLayout>()
        for (length in 4 downTo 2) for (offset in 0..live.size - length) for (scale in scales) {
            val layout = MileageLayout(offset, length, scale)
            val km = layout.decode(live) ?: continue
            if (kotlin.math.abs(km - dashboardKm) <= tolerance) matches += layout
        }
        return unique(matches) { a, b -> a.length > b.length && a.kmPerCount == b.kmPerCount && a.offset + a.length == b.offset + b.length }
    }

    fun date(live: ByteArray, today: CalendarDate?): DateLayout? {
        if (today == null) return null
        val matches = ArrayList<DateLayout>()
        for (encoding in DateEncoding.entries) for (offset in 0..live.size - encoding.length) {
            val layout = DateLayout(offset, encoding)
            val date = layout.decode(live) ?: continue
            if (kotlin.math.abs(date.daysUntil(today)) <= DATE_SLACK_DAYS) matches += layout
        }
        // BCD CCYYMMDD at o and BCD YYMMDD at o + 1 read the same bytes for this century.
        return unique(matches) { a, b ->
            a.encoding == DateEncoding.BCD_CCYYMMDD && b.encoding == DateEncoding.BCD_YYMMDD && b.offset == a.offset + 1
        }
    }

    /**
     * The one layout that fits, after dropping layouts that are the same field as a longer one ([sameField] of a
     * longer and a shorter layout: the longer window only adds leading bytes); null when none or several remain.
     */
    private fun <T> unique(matches: List<T>, sameField: (T, T) -> Boolean): T? {
        val kept = matches.filter { m -> matches.none { other -> other !== m && sameField(other, m) } }
        return kept.singleOrNull()
    }
}
