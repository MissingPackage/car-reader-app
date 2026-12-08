package io.carreader.core.brand

import io.carreader.core.obd2.LiveValue
import io.carreader.core.obd2.ValueState
import io.carreader.core.text.CoreMessages
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * How to turn the data bytes of a 0x22 response (after the DID echo) into a number. Field names follow the
 * OBDb signal-set format (`fmt`): bit offset `bix`, bit length `len`, `sign`, `blsb`, `mul`, `div`, `add`,
 * `min`, `max`, `nullmin`, `nullmax`, `unit` and the optional enumeration `map`.
 *
 * Bits are counted MSB first from the first data byte. With [littleEndian] (`blsb`) the bytes that hold
 * the value are reversed before extraction, as the OBDb reference decoder does.
 */
data class SignalFormat(
    val bitOffset: Int = 0,
    val bitLength: Int,
    val signed: Boolean = false,
    val littleEndian: Boolean = false,
    val mul: Double = 1.0,
    val div: Double = 1.0,
    val add: Double = 0.0,
    val min: Double? = null,
    val max: Double? = null,
    val nullMin: Double? = null,
    val nullMax: Double? = null,
    /** OBDb unit name ("celsius", "kilometersPerHour", "offon", ...). */
    val unit: String = "scalar",
    /** Raw value → label, for enumerations (gear, status). */
    val enumMap: Map<Long, String>? = null,
) {
    init {
        require(bitLength in 1..64) { "Bit length out of range: $bitLength" }
        require(bitOffset >= 0) { "Negative bit offset" }
    }

    /** Raw integer before scaling; throws [IllegalArgumentException] when [data] is too short. */
    fun extractRaw(data: ByteArray): Long {
        val end = bitOffset + bitLength
        require(end <= data.size * 8) { "Not enough data: need $end bits, have ${data.size * 8}" }
        val bytes = if (littleEndian && bitLength > 8) {
            val copy = data.copyOf()
            val start = bitOffset / 8
            // The field may start in the middle of a byte: count every byte it touches.
            val count = (bitOffset % 8 + bitLength + 7) / 8
            val stop = minOf(start + count, copy.size)
            copy.copyOfRange(start, stop).reversedArray().copyInto(copy, start)
            copy
        } else data
        var raw = 0L
        for (bit in bitOffset until end) {
            val set = (bytes[bit / 8].toInt() shr (7 - bit % 8)) and 1
            raw = (raw shl 1) or set.toLong()
        }
        if (signed && bitLength < 64 && (raw shr (bitLength - 1)) and 1L == 1L) raw -= 1L shl bitLength
        return raw
    }

    /**
     * Scaled value; null when it falls on a null bound. The value is never clamped: a number moved to [min] or
     * [max] looks plausible and is wrong (a negative torque shown as 0, 230,000 km shown as 200,000). What lies
     * outside the table's range is reported as it is and flagged by [outOfRange].
     */
    fun scale(raw: Long): Double? {
        val value = raw * mul / div + add
        if (nullMin != null && value <= nullMin + EPSILON) return null
        if (nullMax != null && value >= nullMax - EPSILON) return null
        return value
    }

    /**
     * Whether [value] lies outside the range the table gives. A missing [min] is no limit (OBDb leaves it out on
     * many signed and offset values), and a [max] that is not above [min] is taken as not given.
     */
    fun outOfRange(value: Double): Boolean {
        val hi = max?.takeIf { min == null || it > min }
        return (min != null && value < min - EPSILON) || (hi != null && value > hi + abs(hi) * 1e-12 + EPSILON)
    }

    /**
     * The scaled value of an unsigned field with every bit set: by convention "no value" (0xFF, 0xFFFF...), and
     * the highest number the field can hold. Null for signed fields and fields shorter than a byte, where all
     * ones is an ordinary value.
     */
    val allOnesValue: Double?
        get() = if (signed || bitLength < 8 || bitLength > 62) null else ((1L shl bitLength) - 1) * mul / div + add

    /** Decimal places that show one step of resolution (mul/div), at most 3. */
    val decimals: Int
        get() {
            val step = abs(mul / div)
            if (step >= 1.0 || step == 0.0) return 0
            return ceil(-log10(step) - 1e-9).toInt().coerceIn(0, 3)
        }

    private companion object {
        const val EPSILON = 2.220446049250313E-16
    }
}

/**
 * A brand measurement decoded by a [SignalFormat]. Any brand table (OBDb-derived or hand written) can
 * produce these; [requiredSession] is the UDS session the ECU must be in (0x03 for many VAG values).
 */
class ScaledDataItem(
    override val key: String,
    override val name: String,
    override val did: Int,
    val format: SignalFormat,
    /** Grouping for the UI ("Engine", "Transmission", ...). */
    val group: String? = null,
    val requiredSession: Int? = null,
    /** Free-text provenance ("OBDb Volkswagen-Passat"), shown in details. */
    val source: String? = null,
    /** Read service: UDS 0x22 (2-byte [did]) or KWP2000 0x21 (1-byte local identifier). */
    override val service: Int = DataServices.READ_DATA_BY_IDENTIFIER,
    override val fit: DataFit = DataFit.MATCHED,
    override val origin: String? = null,
) : DataItem {
    init {
        require(service == DataServices.READ_DATA_BY_IDENTIFIER || service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER) {
            "Unsupported read service 0x${service.toString(16)}"
        }
        if (service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER) require(did in 0..0xFF) { "Local identifiers are one byte: $did" }
    }

    private val display: DisplayUnit = SignalUnits.display(format.unit)

    /** The symbol the value is shown with: metric (°F, psi, miles and gallons are converted), empty when none. */
    override val unit: String = display.symbol

    /**
     * For counters: the displayed value of the field with every bit set, which is "no value" by convention and
     * never a reading. Null when all ones is an ordinary value (signed or short fields).
     */
    val counterCeiling: Double? get() = format.allOnesValue?.let(display::convert)

    /** The table's unit is not one this app knows: the number is shown bare, with a remark, and [LiveValue.state] says so. */
    val unknownUnit: Boolean get() = !display.known

    override fun decode(data: ByteArray): LiveValue {
        val raw = format.extractRaw(data)
        format.enumMap?.let { map ->
            val label = map[raw]
            return LiveValue(key, name, raw.toDouble(), unit, label ?: CoreMessages.VALUE_UNKNOWN_CODE.text(raw), state = if (label == null) ValueState.UNKNOWN_CODE else ValueState.OK)
        }
        val scaled = format.scale(raw) ?: return LiveValue(key, name, null, unit, CoreMessages.VALUE_NOT_AVAILABLE.text(), state = ValueState.NOT_AVAILABLE)
        if (SignalUnits.isBoolean(format.unit)) {
            val set = scaled != 0.0
            return LiveValue(key, name, scaled, unit, SignalUnits.booleanText(format.unit, set), state = SignalUnits.booleanState(format.unit, set))
        }
        val value = display.convert(scaled)
        val number = formatNumber(value, display.decimals(format)) + if (unit.isEmpty()) "" else " $unit"
        return when {
            // Outside the range the table gives: shown as read, never moved to the limit.
            format.outOfRange(scaled) -> LiveValue(key, name, value, unit, CoreMessages.VALUE_OUT_OF_RANGE.text(number), state = ValueState.OUT_OF_RANGE)
            unknownUnit -> LiveValue(key, name, value, unit, CoreMessages.VALUE_UNKNOWN_UNIT.text(number), state = ValueState.UNKNOWN_UNIT)
            else -> LiveValue(key, name, value, unit, number)
        }
    }

    /** The same row under another name or with another standing; everything that decodes the value is kept. */
    fun with(name: String = this.name, fit: DataFit = this.fit, origin: String? = this.origin): ScaledDataItem =
        ScaledDataItem(key, name, did, format, group, requiredSession, source, service, fit, origin)

    override fun toString(): String = "ScaledDataItem($key, service=${service.toString(16)}, did=${did.toString(16)})"
}

/**
 * How a table unit is shown: [symbol], and the conversion to it when the table uses a non-metric unit
 * (shown = raw * [factor] + [offset]). [known] is false for a unit name this app has no symbol for.
 */
data class DisplayUnit(val symbol: String, val factor: Double = 1.0, val offset: Double = 0.0, val known: Boolean = true) {
    fun convert(value: Double): Double = if (factor == 1.0 && offset == 0.0) value else value * factor + offset

    /** Decimal places that show one step of the converted value. */
    fun decimals(format: SignalFormat): Int =
        if (factor == 1.0) format.decimals else format.copy(mul = format.mul * factor).decimals
}

/**
 * OBDb unit names → what is shown. One screen never mixes systems: Fahrenheit, psi, miles, miles per hour and
 * US gallons are converted to °C, bar, km, km/h and litres. "scalar" and the empty unit are plain numbers; "unknown"
 * and names missing here are shown without a unit and marked ([DisplayUnit.known] false) instead of guessed.
 */
object SignalUnits {
    private val symbols = mapOf(
        "ampereHours" to "Ah", "amps" to "A", "bars" to "bar", "celsius" to "°C", "centimeters" to "cm",
        "degrees" to "°", "gravity" to "g", "hours" to "h", "kilometers" to "km",
        "kilometersPerHour" to "km/h", "kilopascal" to "kPa", "kilowattHours" to "kWh", "kilowatts" to "kW",
        "liters" to "l", "litersPerHour" to "l/h", "meters" to "m", "metersPerSecond" to "m/s",
        "metersPerSecondSquared" to "m/s²", "milliamps" to "mA",
        "milliseconds" to "ms", "millimeters" to "mm", "milliohms" to "mΩ", "millivolts" to "mV",
        "minutes" to "min", "newtonMeters" to "Nm", "ohms" to "Ω", "kiloohms" to "kΩ", "percent" to "%",
        "radians" to "rad", "rpm" to "rpm", "seconds" to "s", "volts" to "V", "watts" to "W",
        "gramsPerSecond" to "g/s", "kilogramsPerHour" to "kg/h", "hertz" to "Hz",
        "milligramsPerStroke" to "mg/stroke", "gramsPerLiter" to "g/l",
    )

    /** Non-metric table units and their metric display. */
    private val converted = mapOf(
        "fahrenheit" to DisplayUnit("°C", 5.0 / 9.0, -32.0 * 5.0 / 9.0),
        "psi" to DisplayUnit("bar", 0.0689475729),
        "miles" to DisplayUnit("km", 1.609344),
        "milesPerHour" to DisplayUnit("km/h", 1.609344),
        "gallons" to DisplayUnit("l", 3.785411784),
    )

    /** Units that are plain numbers or raw codes: no symbol, and nothing unknown about them. */
    private val bare = setOf("scalar", "", "hex")
    private val booleans = setOf("offon", "onoff", "noyes", "yesno")

    fun display(unit: String): DisplayUnit = converted[unit]
        ?: symbols[unit]?.let { DisplayUnit(it) }
        ?: DisplayUnit("", known = unit in bare || unit in booleans)

    fun symbol(unit: String): String = display(unit).symbol
    fun isBoolean(unit: String): Boolean = unit in booleans
    fun booleanText(unit: String, set: Boolean): String = when (unit) {
        "noyes", "yesno" -> if (set) CoreMessages.VALUE_YES.text() else CoreMessages.VALUE_NO.text()
        else -> if (set) CoreMessages.VALUE_ON.text() else CoreMessages.VALUE_OFF.text()
    }

    fun booleanState(unit: String, set: Boolean): ValueState = when (unit) {
        "noyes", "yesno" -> if (set) ValueState.YES else ValueState.NO
        else -> if (set) ValueState.ON else ValueState.OFF
    }
}

/** Fixed-point formatting without platform String.format (common code). */
internal fun formatNumber(value: Double, decimals: Int): String {
    if (decimals <= 0) return value.roundToLong().toString()
    val factor = 10.0.pow(decimals)
    val scaled = (abs(value) * factor).roundToLong()
    val whole = scaled / factor.toLong()
    val frac = (scaled % factor.toLong()).toString().padStart(decimals, '0')
    val sign = if (value < 0 && scaled != 0L) "-" else ""
    return "$sign$whole.$frac"
}
