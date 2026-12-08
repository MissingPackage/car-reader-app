package io.carreader.brands.mercedes

import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.mileage.CounterRole
import io.carreader.core.vin.Vin
import io.carreader.core.vin.WmiTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MercedesBrandModuleTest {
    private val module = MercedesBrandModule()

    private fun car(vin: String, extended: Boolean = false, can: Boolean = true): VehicleContext {
        val v = Vin(vin)
        return VehicleContext(v, WmiTable.resolve(v), canBus = can, extendedCan = extended)
    }

    @Test
    fun claimsMercedesButNotSmart() {
        for (vin in listOf("WDD2050041R123456", "WDC2539091F123456", "W1K2061411R123456", "W1N2539461V123456", "WDF44770313123456")) {
            assertTrue(module.supports(car(vin)), vin)
        }
        assertFalse(module.supports(car("WME4533421Y123456")))
        assertFalse(module.supports(car("WF0NXXGCHNKA12345")))
    }

    @Test
    fun unitsComeFromTheTablesAndTheClusterRepliesOn481() {
        val units = module.ecus(car("WDD2050041R123456"))
        assertEquals(listOf("7E0", "7E1", "7E2", "7E5", "60A"), units.map { it.code })
        assertEquals(0x481, MercedesBrandModule.INSTRUMENT_CLUSTER.address.responseId)
        // Every probed unit has at least one bundled measurement row.
        val headers = module.catalog.allSignals().map { it.header }.toSet()
        assertTrue(units.all { it.address.requestId in headers }, headers.toString())
        assertTrue(module.ecus(car("WDD2050041R123456", extended = true)).isEmpty())
        assertEquals(listOf(MercedesBrandModule.NO_CAN_NOTE), module.scanNotes(car("WDB2030071A123456", can = false), emptyList()))
        assertEquals(listOf(MercedesBrandModule.EXTENDED_CAN_NOTE), module.scanNotes(car("W1K2061411R123456", extended = true), emptyList()))
    }

    @Test
    fun renaultBuiltVansAreNotAskedOnMercedesAddresses() {
        // Citan W415 (WDF415...) and Citan / T-Class W420 (W1V420...): Renault Kangoo underneath.
        for (vin in listOf("WDF4156031U123456", "W1V4206631U320913")) {
            val van = car(vin)
            assertTrue(module.supports(van), vin)
            val units = module.ecus(van)
            assertEquals(listOf("7E0", "7E1", "7E2", "7E5"), units.map { it.code }, vin)
            assertTrue(units.all { module.dataItems(it, van).isEmpty() }, vin)
            assertTrue(module.dataItems(MercedesBrandModule.INSTRUMENT_CLUSTER, van).isEmpty(), vin)
            assertTrue(module.counterCatalog.sources(van).isEmpty(), vin)
            assertEquals(listOf(MercedesBrandModule.RENAULT_BASED_COUNTER_NOTE), module.counterCatalog.notes(van))
            assertEquals(listOf(MercedesBrandModule.RENAULT_BASED_NOTE), module.scanNotes(van, emptyList()))
        }
        // The Vito (447) shares the WMI and is a Mercedes-Benz underneath.
        assertEquals(5, module.ecus(car("WDF44770313123456")).size)
        assertFalse(MercedesBrandModule.renaultBased(null))
    }

    @Test
    fun unverifiedRowsAreNotBundled() {
        // 7E0 DID 016B (engine odometer copy) is flagged "dbg" in every OBDb Mercedes set.
        assertTrue(module.catalog.allSignals().none { it.header == 0x7E0 && it.did == 0x016B })
    }

    @Test
    fun mileageHasOnlyTheClusterTotal() {
        val sources = module.counterCatalog.sources(car("WDD2050041R123456"))
        assertEquals(listOf("mercedes.60A.0001"), sources.map { it.id })
        assertEquals(CounterRole.DASHBOARD, sources.single().role)
        assertEquals(listOf(MercedesBrandModule.COUNTER_NOTE), module.counterCatalog.notes(car("WDD2050041R123456")))
    }

    @Test
    fun gatewayRefusalIsExplained() {
        val reports = listOf(
            EcuReport(MercedesBrandModule.ENGINE, present = true),
            EcuReport(MercedesBrandModule.INSTRUMENT_CLUSTER, present = true, accessDenied = true),
        )
        assertEquals(listOf(MercedesBrandModule.GATEWAY_DENIED_NOTE), module.scanNotes(car("WDD2050041R123456"), reports))
    }
}
