package io.carreader.app

import io.carreader.app.ui.CoreText
import io.carreader.app.transport.TransportMessages
import io.carreader.app.ui.TextRes
import io.carreader.brands.vag.VagBrandModule
import io.carreader.brands.vag.VagEcus
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcDescriptions
import io.carreader.core.obd2.DtcSource
import io.carreader.core.obd2.StandardPids
import io.carreader.core.text.CoreMessages
import io.carreader.core.uds.FailureTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-side localization of core text: keyed tables must cover everything the core can produce. */
class CoreTextTest {
    @Test
    fun everyStandardPidHasALocalizedName() {
        val missing = StandardPids.all.filter { CoreText.pidNameRes(it.key) == null }.map { "${it.key} ${it.name}" }
        assertEquals("PIDs without a localized name", emptyList<String>(), missing)
        assertEquals(TextRes(R.string.pid_0c), CoreText.pidNameRes("01.0C"))
        assertEquals(TextRes(R.string.pid_o2_lambda, listOf("3")), CoreText.pidNameRes("01.26"))
        assertEquals(TextRes(R.string.pid_catalyst_temp, listOf("2", "1")), CoreText.pidNameRes("01.3D"))
        assertEquals(TextRes(R.string.pid_catalyst_temp, listOf("1", "2")), CoreText.pidNameRes("01.3E"))
        // Brand (OBDb) data items and unknown PIDs keep their own name.
        assertNull(CoreText.pidNameRes("01.FF"))
        assertNull(CoreText.pidNameRes("22.F40C"))
    }

    @Test
    fun controlUnitNamesAreTranslatedByTheirMessage() {
        assertEquals(TextRes(R.string.unit_engine), CoreText.ecuNameRes("Engine"))
        assertEquals(TextRes(R.string.ecu_vag_17), CoreText.ecuNameRes(VagEcus.INSTRUMENTS.name))
        // A name no module declares is shown as it is.
        assertNull(CoreText.ecuNameRes("Powertrain"))
    }

    @Test
    fun everyFailureTypeOfTheCoreIsLocalized() {
        for (ftb in 0..0xFF) {
            val core = FailureTypes.describe(ftb)
            val app = CoreText.failureTypeRes(ftb)
            if (core == null) assertNull("0x%02X".format(ftb), app) else assertNotNull("0x%02X $core".format(ftb), app)
        }
        assertEquals(TextRes(R.string.ft_13), CoreText.failureTypeRes(0x13))
        assertEquals(TextRes(R.string.ft_subtype, listOf(TextRes(R.string.ft_cat_1), "0x10")), CoreText.failureTypeRes(0x10))
    }

    @Test
    fun remarksOnAValueAreTranslatedAndKeepTheNumber() {
        // What a decoded value says beyond its number comes from the core as a message, not as English text.
        val format = io.carreader.core.brand.SignalFormat(bitLength = 8, max = 100.0, unit = "percent")
        val item = io.carreader.core.brand.ScaledDataItem("k", "n", 0x1234, format)
        val over = item.decode(byteArrayOf(0xFF.toByte()))
        assertEquals(io.carreader.core.obd2.ValueState.OUT_OF_RANGE, over.state)
        assertEquals(TextRes(R.string.value_out_of_range, listOf("255 %")), CoreText.messageRes(over.text))
        val gear = io.carreader.core.brand.ScaledDataItem("k", "n", 0x1234, io.carreader.core.brand.SignalFormat(bitLength = 8, enumMap = mapOf(1L to "D")))
        assertEquals(TextRes(R.string.value_unknown_code, listOf("9")), CoreText.messageRes(gear.decode(byteArrayOf(9)).text))
        val odd = io.carreader.core.brand.ScaledDataItem("k", "n", 0x1234, io.carreader.core.brand.SignalFormat(bitLength = 8, unit = "furlongs"))
        assertEquals(TextRes(R.string.value_unknown_unit, listOf("7")), CoreText.messageRes(odd.decode(byteArrayOf(7)).text))
        assertEquals(TextRes(R.string.value_unknown_unit_code, listOf("120000", "3")), CoreText.messageRes(CoreMessages.VALUE_UNKNOWN_UNIT_CODE.text(120000L, 3L)))
        // A plain value is no message and is shown as it is.
        assertNull(CoreText.messageRes(item.decode(byteArrayOf(50)).text))
    }

    @Test
    fun connectionAndTransportMessagesAreMapped() {
        assertEquals(TextRes(R.string.msg_initializing), CoreText.messageRes(CoreMessages.INITIALIZING.text()))
        assertEquals(
            TextRes(R.string.msg_connection_lost, listOf(TextRes(R.string.msg_ble_disconnected))),
            CoreText.messageRes(CoreMessages.CONNECTION_LOST.text(TransportMessages.BLE_DISCONNECTED.text())),
        )
        assertEquals(
            TextRes(R.string.msg_connection_lost, listOf("something new")),
            CoreText.messageRes("Connection lost: something new"),
        )
        assertEquals("something new", CoreText.lostCause("Connection lost: something new"))
        assertEquals("not that message", CoreText.lostCause("not that message"))
        assertEquals(TextRes(R.string.msg_no_answer_rounds, listOf("5")), CoreText.messageRes(CoreMessages.NO_ANSWER_ROUNDS.text(5)))
        assertEquals(
            TextRes(R.string.msg_wifi_unreachable, listOf("192.168.0.10:35000", "connect timed out")),
            CoreText.messageRes(TransportMessages.WIFI_UNREACHABLE.text("192.168.0.10:35000", "connect timed out")),
        )
        assertEquals(
            TextRes(R.string.msg_bt_failed, listOf("OBDII", "secure SPP: read failed; insecure SPP: read failed")),
            CoreText.messageRes(TransportMessages.BT_FAILED.text("OBDII", "secure SPP: read failed; insecure SPP: read failed")),
        )
        // The status variant is not taken for the plain one, nor the other way round.
        assertEquals(TextRes(R.string.msg_ble_disconnected_status, listOf("19")), CoreText.messageRes(TransportMessages.BLE_DISCONNECTED_STATUS.text(19)))
        assertNull(CoreText.messageRes("Something the app does not know"))
    }

    @Test
    fun guardTextsAreMappedWithTheirValues() {
        assertEquals(TextRes(R.string.check_battery, listOf("12.0")), CoreText.messageRes(CoreMessages.CHECK_BATTERY.text(12.0)))
        assertEquals(TextRes(R.string.reason_moving, listOf("42")), CoreText.messageRes(CoreMessages.MOVING.text(42)))
        // A check that could not run: its name and the cause are messages of their own.
        assertEquals(
            TextRes(R.string.reason_not_verified, listOf(TextRes(R.string.check_engine_off), TextRes(R.string.msg_ble_closed))),
            CoreText.messageRes(CoreMessages.NOT_VERIFIED.text(CoreMessages.CHECK_ENGINE_OFF.text(), TransportMessages.BLE_CLOSED.text())),
        )
        assertEquals(
            TextRes(R.string.reason_evidence_unreadable, listOf(TextRes(R.string.clear_memory_unreadable, listOf(TextRes(R.string.msg_no_response, listOf("714")))))),
            CoreText.messageRes(CoreMessages.EVIDENCE_UNREADABLE.text(CoreMessages.CLEAR_MEMORY_UNREADABLE.text(CoreMessages.NO_RESPONSE.text("714")))),
        )
    }

    @Test
    fun scanErrorsAreMappedOneByOne() {
        assertEquals(listOf(TextRes(R.string.scan_error_failed)), CoreText.scanErrorRes(listOf(CoreMessages.SCAN_FAILED.text())))
        assertEquals(listOf(TextRes(R.string.note_vag_tp20)), CoreText.scanErrorRes(listOf(VagBrandModule.TP20_NOTE)))
        assertEquals(
            listOf(
                TextRes(R.string.scan_error_identification, listOf("timeout; retry")),
                TextRes(R.string.scan_error_dtcs, listOf(TextRes(R.string.msg_ble_closed))),
            ),
            CoreText.scanErrorRes(listOf(CoreMessages.IDENTIFICATION_FAILED.text("timeout; retry"), CoreMessages.DTC_READ_FAILED.text(TransportMessages.BLE_CLOSED.text()))),
        )
        assertEquals(
            listOf(TextRes(R.string.scan_error_unsupported_protocol, listOf("KWP2000"))),
            CoreText.scanErrorRes(listOf(CoreMessages.UNSUPPORTED_PROTOCOL.text("KWP2000"))),
        )
        assertEquals(
            listOf(TextRes(R.string.scan_error_dtcs, listOf(TextRes(R.string.msg_negative_response, listOf("19", "33", "securityAccessDenied"))))),
            CoreText.scanErrorRes(listOf(CoreMessages.DTC_READ_FAILED.text(CoreMessages.NEGATIVE_RESPONSE.text("19", "33", "securityAccessDenied")))),
        )
    }

    @Test
    fun dtcDescriptionDropsTheEnglishFailureTypeSuffix() {
        val ft = FailureTypes.describe(0x13)!!
        val ecu = Dtc("P0101", DtcSource.ECU, description = "Mass air flow circuit range/performance — $ft", failureType = 0x13)
        assertEquals("Mass air flow circuit range/performance", CoreText.dtcDescription(ecu))
        val onlyFt = Dtc("U1234", DtcSource.ECU, description = ft, failureType = 0x13)
        assertEquals(DtcDescriptions.describe("U1234"), CoreText.dtcDescription(onlyFt))
        val obd = Dtc("P0300", DtcSource.STORED, description = "Random/multiple cylinder misfire detected")
        assertEquals("Random/multiple cylinder misfire detected", CoreText.dtcDescription(obd))
    }
}
