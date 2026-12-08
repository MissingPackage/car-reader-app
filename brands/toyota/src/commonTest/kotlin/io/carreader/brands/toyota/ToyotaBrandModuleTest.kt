package io.carreader.brands.toyota

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.DataServices
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.link.CanExtendedAddress
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterReader
import io.carreader.core.mileage.CounterRole
import io.carreader.core.vin.Vin
import io.carreader.core.vin.WmiTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToyotaBrandModuleTest {
    private val module = ToyotaBrandModule()

    private fun car(vin: String, extended: Boolean = false, can: Boolean = true, year: Int? = null): VehicleContext {
        val v = Vin(vin)
        return VehicleContext(v, WmiTable.resolve(v), modelYear = year, canBus = can, extendedCan = extended)
    }

    @Test
    fun claimsToyotaAndLexusOnly() {
        for (vin in listOf("VNKKD3D320A123456", "SB1Z93BE10E123456", "JTDKB20U200123456", "JTHBA30G100123456", "NMTKZ3BE10R123456", "4T1B11HK5KU123456")) {
            assertTrue(module.supports(car(vin)), vin)
        }
        assertFalse(module.supports(car("WF0NXXGCHNKA12345")))
        assertFalse(module.supports(car("ZLA31200005238120")))
        assertEquals("toyota", BrandRegistry(listOf(module)).forVehicle(car("VNKKD3D320A123456"))?.id)
    }

    @Test
    fun probesElevenBitUnitsOnly() {
        val units = module.ecus(car("VNKKD3D320A123456"))
        assertEquals("7E0", units.first().code)
        assertTrue(units.all { !it.address.extendedId && it.address.responseId == it.address.requestId + 8 })
        // Behind the body gateway only the tire pressure monitor is probed, with extended address 2A both ways.
        assertEquals(listOf(ToyotaBrandModule.TIRE_PRESSURE), units.filter { it.address.requestId == 0x750 })
        assertEquals(CanExtendedAddress(0x2A, 0x2A), ToyotaBrandModule.TIRE_PRESSURE.address.extendedAddress)
        val pressures = module.dataItems(ToyotaBrandModule.TIRE_PRESSURE, car("VNKKD3D320A123456"))
        assertTrue(pressures.any { it.key == "YARIS_TP_FL" && it.service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER }, "items: ${pressures.map { it.key }}")
        // Rows of 750/2A never leak into a normally addressed unit with the same id.
        assertTrue(module.catalog.dataItems(EcuDescriptor("750", "Body", EcuAddress(0x750, 0x758)), car("VNKKD3D320A123456")).isEmpty())
        assertTrue(module.ecus(car("VNKKD3D320A123456", extended = true)).isEmpty())
        assertEquals(listOf(ToyotaBrandModule.EXTENDED_CAN_NOTE), module.scanNotes(car("VNKKD3D320A123456", extended = true), emptyList()))
        assertEquals(listOf(ToyotaBrandModule.NO_CAN_NOTE), module.scanNotes(car("VNKKD3D320A123456", can = false), emptyList()))
    }

    @Test
    fun engineMeasurementsIncludeLocalIdentifiers() {
        val vehicle = car("VNKKD3D320A123456")
        val items = module.dataItems(ToyotaBrandModule.ENGINE, vehicle)
        val local = items.filter { it.service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER }
        assertTrue(local.size > 50, "local identifier items: ${local.size}")
        assertTrue(local.all { it.did in 0..0xFF })
        assertTrue(items.any { it.did == 0x28 && it.service == DataServices.READ_DATA_BY_LOCAL_IDENTIFIER && it.unit == "km" })
        // A 0x21 identifier and a 0x22 DID with the same number never merge into one row.
        val keys = items.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(module.dataItems(ToyotaBrandModule.ABS, vehicle).any { it.name.contains("wheel speed") })
    }

    @Test
    fun counterCatalogOffersEngineCopyClusterUnitOdometersAndHours() {
        val sources = module.counterCatalog.sources(car("SB1Z93BE10E123456"))
        val ids = sources.map { it.id }
        assertTrue("toyota.7E0.28" in ids, ids.toString())
        assertTrue(ids.containsAll(listOf("toyota.700.0103", "toyota.701.0103", "toyota.747.0103", "toyota.7D2.0103")), ids.toString())
        assertTrue(sources.none { it.role == CounterRole.DASHBOARD })
        assertEquals("toyota.700.15E8", sources.first { it.role == CounterRole.OPERATING_TIME }.id)
        assertTrue(ToyotaBrandModule.CLUSTER_NOTE in module.counterCatalog.notes(car("SB1Z93BE10E123456")))
    }

    @Test
    fun clusterUnitOdometerConvertsMiles() {
        val source = module.counterCatalog.sources(car("SB1Z93BE10E123456")).first { it.id == "toyota.700.0103" }
        val item = (source.origin as io.carreader.core.mileage.CounterOrigin.BrandData).item
        val miles = item.decode(byteArrayOf(0x02, 0x00, 0x75, 0x30)) // 30 000 mi
        assertEquals(30_000.0, miles.value)
        assertEquals("mi", miles.unit)
        val reading = CounterReader.normalize(source, "700", miles)
        assertEquals(48_280.32, assertNotNull(reading.value), 0.01)
        val km = item.decode(byteArrayOf(0x01, 0x00, 0x75, 0x30))
        assertEquals("km", km.unit)
        val unknown = item.decode(byteArrayOf(0x07, 0x00, 0x75, 0x30))
        assertNull(CounterReader.normalize(source, "700", unknown).value)
    }

    @Test
    fun accessDeniedOutsideTheEngineIsExplained() {
        val vehicle = car("VNKKD3D320A123456")
        val reports = listOf(
            EcuReport(ToyotaBrandModule.ENGINE, present = true),
            EcuReport(ToyotaBrandModule.ABS, present = true, accessDenied = true),
        )
        assertEquals(listOf(ToyotaBrandModule.GATEWAY_DENIED_NOTE), module.scanNotes(vehicle, reports))
        assertTrue(module.scanNotes(vehicle, listOf(EcuReport(ToyotaBrandModule.ABS, present = true))).isEmpty())
    }
}
