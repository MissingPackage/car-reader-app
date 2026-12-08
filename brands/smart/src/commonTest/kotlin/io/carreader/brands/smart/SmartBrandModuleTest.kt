package io.carreader.brands.smart

import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.vin.Vin
import io.carreader.core.vin.WmiTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmartBrandModuleTest {
    private val module = SmartBrandModule()

    private fun car(vin: String?, extended: Boolean = false, can: Boolean = true): VehicleContext {
        val v = vin?.let(::Vin)
        return VehicleContext(v, v?.let(WmiTable::resolve), canBus = can, extendedCan = extended)
    }

    @Test
    fun claimsSmartOnly() {
        assertTrue(module.supports(car("WME4533421Y123456")))
        assertTrue(module.supports(car("WME4513311K123456")))
        assertFalse(module.supports(car("WDD2050041R123456")))
    }

    @Test
    fun platformFromTheModelCode() {
        assertEquals(SmartPlatform.GEN_453, SmartBrandModule.platformOf(car("WME4533421Y123456")))
        assertEquals(SmartPlatform.GEN_451, SmartBrandModule.platformOf(car("WME4513311K123456")))
        assertEquals(listOf("7E0", "743", "745", "7E4", "79B", "792"), module.ecus(car("WME4533421Y123456")).map { it.code })
        assertEquals(listOf("7E0", "7E1", "7E5", "7E7", "61A"), module.ecus(car("WME4513311K123456")).map { it.code })
        assertEquals(0x7BB, module.ecus(car("WME4533421Y123456")).first { it.code == "79B" }.address.responseId)
    }

    @Test
    fun nothingIsProbedWhenTheModelIsUnknown() {
        // fortwo 450 (model code "01M" style VIN) and a missing VIN: the architectures use different ids.
        val old = car("WME01MC011J123456")
        assertTrue(module.ecus(old).isEmpty())
        assertEquals(listOf(SmartBrandModule.UNKNOWN_MODEL_NOTE), module.scanNotes(old, emptyList()))
        assertTrue(module.ecus(car(null)).isEmpty())
        assertEquals(listOf(SmartBrandModule.NO_CAN_NOTE), module.scanNotes(car("WME4533421Y123456", can = false), emptyList()))
        assertEquals(listOf(SmartBrandModule.EXTENDED_CAN_NOTE), module.scanNotes(car("WME4533421Y123456", extended = true), emptyList()))
    }

    @Test
    fun noLiveDataAndNoCounters() {
        val vehicle = car("WME4533421Y123456")
        for (ecu in module.ecus(vehicle)) assertTrue(module.catalog.dataItems(ecu, vehicle).isEmpty(), ecu.code)
        assertTrue(module.counterCatalog.sources(vehicle).isEmpty())
        assertEquals(listOf(SmartBrandModule.COUNTER_NOTE), module.counterCatalog.notes(vehicle))
        val reports = listOf(EcuReport(module.ecus(vehicle).first(), present = true))
        assertEquals(listOf(SmartBrandModule.NO_LIVE_DATA_NOTE), module.scanNotes(vehicle, reports))
    }
}
