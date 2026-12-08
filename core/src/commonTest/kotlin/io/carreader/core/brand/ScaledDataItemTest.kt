package io.carreader.core.brand

import io.carreader.core.obd2.ValueState
import io.carreader.core.util.hexToBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ScaledDataItemTest {
    private fun item(fmt: SignalFormat) = ScaledDataItem("K", "Name", 0x1234, fmt)

    @Test
    fun unsignedMultiByteWithDivAndAdd() {
        // OBDb Q5_INSIDE_T: len 16, div 10, add -50, celsius
        val v = item(SignalFormat(bitLength = 16, div = 10.0, add = -50.0, min = -50.0, max = 6503.0, unit = "celsius")).decode("02 EE".hexToBytes())
        assertEquals(25.0, v.value)
        assertEquals("°C", v.unit)
        assertEquals("25.0 °C", v.text)
    }

    @Test
    fun signedValue() {
        val f = SignalFormat(bitLength = 16, signed = true, div = 10.0, min = -3276.8, max = 3276.7, unit = "newtonMeters")
        assertEquals(-12.3, item(f).decode("FF 85".hexToBytes()).value!!, 1e-9)
    }

    @Test
    fun bitOffsetAndSingleBit() {
        // bix 40 len 8 (OBDb tire pressure layout): sixth byte
        val tp = SignalFormat(bitOffset = 40, bitLength = 8, div = 40.0, max = 6.375, unit = "bars")
        assertEquals(2.5, item(tp).decode("00 00 00 00 00 64 00".hexToBytes()).value)
        // one bit at offset 3 (MSB-first)
        val flag = SignalFormat(bitOffset = 3, bitLength = 1, max = 1.0, unit = "offon")
        assertEquals("On", item(flag).decode("10".hexToBytes()).text)
        assertEquals("Off", item(flag).decode("EF".hexToBytes()).text)
    }

    @Test
    fun crossByteBitField() {
        // 12 bits starting at bit 4: 0x0ABC from "0A BC" shifted
        val f = SignalFormat(bitOffset = 4, bitLength = 12, max = 4095.0)
        assertEquals(0xABC.toDouble(), item(f).decode("FA BC".hexToBytes()).value)
    }

    @Test
    fun littleEndianBytes() {
        val f = SignalFormat(bitOffset = 8, bitLength = 16, littleEndian = true, max = 65535.0)
        assertEquals(0x1234.toDouble(), item(f).decode("FF 34 12".hexToBytes()).value)
    }

    @Test
    fun clampNullBoundsAndMap() {
        // Above the table's maximum: shown as read and flagged, never moved to the limit.
        val limited = SignalFormat(bitLength = 8, max = 100.0, unit = "percent")
        val over = item(limited).decode("FF".hexToBytes())
        assertEquals(255.0, over.value)
        assertEquals(ValueState.OUT_OF_RANGE, over.state)
        assertEquals("255 % (out of range)", over.text)
        assertEquals(ValueState.OK, item(limited).decode("64".hexToBytes()).state)
        val nul = SignalFormat(bitLength = 16, div = 16.0, add = -50.0, min = -50.0, max = 4045.0, nullMax = 4045.0)
        val v = item(nul).decode("FF FF".hexToBytes())
        assertNull(v.value)
        assertEquals("not available", v.text)
        val gear = SignalFormat(bitLength = 8, enumMap = mapOf(1L to "Reverse", 3L to "First gear"))
        assertEquals("First gear", item(gear).decode("03".hexToBytes()).text)
        assertEquals("Unknown (9)", item(gear).decode("09".hexToBytes()).text)
    }

    @Test
    fun valuesBelowZeroAreNotMovedToZeroWhenTheTableGivesNoMinimum() {
        // OBDb Ford 7E0/F462 engine torque: add -125, max 100, no min. 0x32 = 50 -> -75 Nm.
        val torque = SignalFormat(bitLength = 8, add = -125.0, max = 100.0, unit = "newtonMeters")
        val v = item(torque).decode("32".hexToBytes())
        assertEquals(-75.0, v.value)
        assertEquals("-75 Nm", v.text)
        assertEquals(ValueState.OK, v.state)
        // Signed with a maximum and no minimum: a negative correction stays negative.
        val trim = SignalFormat(bitLength = 8, signed = true, max = 100.0, unit = "percent")
        assertEquals(-3.0, item(trim).decode("FD".hexToBytes()).value)
        // With a minimum, a value below it is flagged, not replaced.
        val bounded = SignalFormat(bitLength = 8, add = -40.0, min = -30.0, max = 100.0, unit = "celsius")
        val low = item(bounded).decode("00".hexToBytes())
        assertEquals(-40.0, low.value)
        assertEquals(ValueState.OUT_OF_RANGE, low.state)
    }

    @Test
    fun nonMetricUnitsAreConvertedAndUnknownOnesAreNotGuessed() {
        val f = item(SignalFormat(bitLength = 8, unit = "fahrenheit")).decode("D4".hexToBytes()) // 212 °F
        assertEquals(100.0, f.value!!, 1e-9)
        assertEquals("100.0 °C", f.text)
        // OBDb Ford tire pressure: 16 bit, div 20, psi. 0x0280 = 640 -> 32 psi = 2.21 bar.
        val p = item(SignalFormat(bitLength = 16, div = 20.0, max = 150.0, unit = "psi")).decode("02 80".hexToBytes())
        assertEquals(2.206, p.value!!, 1e-3)
        assertEquals("bar", p.unit)
        assertEquals("2.206 bar", p.text)
        assertEquals("161 km", item(SignalFormat(bitLength = 8, unit = "miles")).decode("64".hexToBytes()).text)
        assertEquals("km/h", item(SignalFormat(bitLength = 8, unit = "milesPerHour")).unit)
        assertEquals("l", item(SignalFormat(bitLength = 8, unit = "gallons")).unit)
        // The range check uses the table's own unit: 100 mi is inside a 0-150 mi range although it shows as 161 km.
        assertEquals(ValueState.OK, item(SignalFormat(bitLength = 8, max = 150.0, unit = "miles")).decode("64".hexToBytes()).state)

        for (unit in listOf("unknown", "furlongs")) {
            val v = item(SignalFormat(bitLength = 8, unit = unit)).decode("07".hexToBytes())
            assertEquals("7 (unit not recognized)", v.text)
            assertEquals(listOf("7"), io.carreader.core.text.CoreMessages.VALUE_UNKNOWN_UNIT.parse(v.text), "a user interface gets the number back")
            assertEquals("", v.unit)
            assertEquals(ValueState.UNKNOWN_UNIT, v.state)
        }
        assertEquals(ValueState.OK, item(SignalFormat(bitLength = 8, unit = "scalar")).decode("07".hexToBytes()).state)
        assertEquals("kΩ", SignalUnits.symbol("kiloohms"))
        assertEquals("mg/stroke", SignalUnits.symbol("milligramsPerStroke"))
    }

    @Test
    fun littleEndianFieldThatStartsInsideAByte() {
        // 12 bits from bit 4, least significant byte first: both bytes the field touches are swapped.
        val f = SignalFormat(bitOffset = 4, bitLength = 12, littleEndian = true)
        // After the swap the bytes read "0A BC": bits 4..15 = 0xABC.
        assertEquals(0xABC.toDouble(), item(f).decode("BC 0A".hexToBytes()).value)
    }

    @Test
    fun counterCeilingIsTheFieldWithEveryBitSetNotTheTableMaximum() {
        // OBDb Passat 713/180E: 24 bit km with max 200000. A car with 230,000 km is read as it is.
        val stamp = item(SignalFormat(bitLength = 24, max = 200_000.0, unit = "kilometers"))
        assertEquals(16_777_215.0, stamp.counterCeiling)
        assertEquals(230_000.0, stamp.decode("03 82 70".hexToBytes()).value)
        assertEquals(1_677_721.5, item(SignalFormat(bitLength = 24, div = 10.0, unit = "kilometers")).counterCeiling)
        assertEquals(65_535 * 1.609344, item(SignalFormat(bitLength = 16, unit = "miles")).counterCeiling!!, 1e-6)
        assertNull(item(SignalFormat(bitLength = 16, signed = true, unit = "kilometers")).counterCeiling)
    }

    @Test
    fun tooShortThrows() {
        assertFailsWith<IllegalArgumentException> { item(SignalFormat(bitLength = 16, max = 1.0)).decode("01".hexToBytes()) }
    }

    @Test
    fun numberFormatting() {
        assertEquals("1234", formatNumber(1234.4, 0))
        assertEquals("-0.05", formatNumber(-0.05, 2))
        assertEquals("0.000", formatNumber(-0.0001, 3))
        assertEquals(3, SignalFormat(bitLength = 16, div = 1000.0).decimals)
        assertEquals(1, SignalFormat(bitLength = 16, mul = 0.1).decimals)
        assertEquals(0, SignalFormat(bitLength = 16, mul = 2.0).decimals)
    }
}
