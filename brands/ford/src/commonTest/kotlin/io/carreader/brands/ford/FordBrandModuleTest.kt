package io.carreader.brands.ford

import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.mileage.CounterRole
import io.carreader.core.vin.Vin
import io.carreader.core.vin.WmiTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FordBrandModuleTest {
    private val module = FordBrandModule()

    private fun car(vin: String, extended: Boolean = false, can: Boolean = true): VehicleContext {
        val v = Vin(vin)
        return VehicleContext(v, WmiTable.resolve(v), canBus = can, extendedCan = extended)
    }

    @Test
    fun claimsFordOnly() {
        for (vin in listOf("WF0NXXGCHNKA12345", "NM0GE9E20N1234567", "SFAHXXBBNHRK12345", "1FTFW1E50MFA12345", "3FMTK3SU5MMA12345", "MNBUMFF50NW123456")) {
            assertTrue(module.supports(car(vin)), vin)
        }
        assertFalse(module.supports(car("VNKKD3D320A123456")))
    }

    @Test
    fun unitsAndNotes() {
        val units = module.ecus(car("WF0NXXGCHNKA12345"))
        assertEquals(listOf("7E0", "7E1", "720", "726"), units.take(4).map { it.code })
        assertTrue(units.all { !it.address.extendedId && it.address.responseId == it.address.requestId + 8 })
        assertTrue(units.none { it.address.requestId == 0x7DF })
        assertEquals(listOf(FordBrandModule.NO_CAN_NOTE), module.scanNotes(car("1FAFP34P0YW123456", can = false), emptyList()))
        assertTrue(module.ecus(car("WF0NXXGCHNKA12345", extended = true)).isEmpty())
    }

    @Test
    fun mileageCountersHaveTheDashboardFirst() {
        val sources = module.counterCatalog.sources(car("WF0NXXGCHNKA12345"))
        assertEquals("ford.720.404C", sources.first().id)
        assertEquals(CounterRole.DASHBOARD, sources.first().role)
        val ids = sources.map { it.id }
        assertTrue(ids.containsAll(listOf("ford.726.DD01", "ford.7E0.DD01", "ford.7E1.DD01", "ford.760.DD01")), ids.toString())
        // 720 DD01 is a trip distance in OBDb, never a total.
        assertTrue("ford.720.DD01" !in ids)
        assertTrue(sources.all { it.label.isNotBlank() && "OBDb" in it.provenance })
    }

    @Test
    fun gatewayRefusalOutsideThePowertrainIsExplained() {
        val vehicle = car("WF0NXXGCHNKA12345")
        val reports = listOf(
            EcuReport(FordBrandModule.POWERTRAIN, present = true),
            EcuReport(FordBrandModule.BODY_CONTROL, present = true, accessDenied = true),
        )
        assertEquals(listOf(FordBrandModule.GATEWAY_DENIED_NOTE), module.scanNotes(vehicle, reports))
    }
}
