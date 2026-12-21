package io.carreader.sim

import io.carreader.core.history.CalendarDate
import io.carreader.core.link.BusProtocol

/**
 * Cars with a past to read: faults with stored records (UDS 0x19 0x04 / 0x06), airbag crash counters and service
 * resets. Used by the vehicle-history tests and the demo mode.
 *
 * The snapshot identifiers D001 (mileage, 3 bytes of km), D002 (date and time, packed BCD YY MM DD hh mm ss) and
 * D003 (one byte) are invented for the simulator: the VW group's own are not public. What the app must do with
 * them is find, by reading each identifier live, which one holds today's mileage and today's date, so the test
 * does not depend on the real numbers. The crash and service identifiers are the OBDb rows the VAG module reads.
 */
object HistoryScenarios {
    const val MILEAGE_DID = 0xD001
    const val DATE_DID = 0xD002
    const val OTHER_DID = 0xD003

    /** What the simulated cluster shows: 60 000 km less than the car has driven. */
    const val DASHBOARD_KM = 98_400

    /**
     * A 2019 Audi Q5 whose cluster was turned back in spring 2024, before the airbag fault of June 2024. Every unit
     * copies the cluster's total, so the running totals all agree with the dashboard today; only the records stored
     * with older faults keep the mileage from before: the engine (P0401, two records, 2023) and the brakes (C0035,
     * January 2024) hold more km than the dashboard shows now, and the airbag fault of June 2024 holds less than
     * the brake fault of January. The airbag unit has counted one crash on the driver side; the cluster's oil and
     * inspection service were reset 8 300 km and 140 days ago. The VIN is invented.
     */
    fun rolledBackQ5(today: CalendarDate = CalendarDate(2026, 12, 21), adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR): SimScenario {
        val vin = "WAUZZZFY9K2012345"
        val vehicle = SimVehicleState(fuelLevelPercent = 37.0, ambientC = 8.0, odometerKm = DASHBOARD_KM)
        val signals = LiveSignals(vehicle, diesel = true)
        val dash = { vehicle.odometerKm.toLong() }
        // Live values of the snapshot identifiers: the unit's copy of today's mileage and today's date.
        val snapshotLive = mapOf<Int, () -> ByteArray>(
            MILEAGE_DID to { u24(dash()) },
            DATE_DID to { bcdDate(today, 10, 30, 0) },
            OTHER_DID to { bytesOf(0x5A) },
        )
        fun snap(record: Int, km: Long, date: CalendarDate) = SimSnapshot(
            record,
            listOf(MILEAGE_DID to u24(km), DATE_DID to bcdDate(date, 8, 15, 0), OTHER_DID to bytesOf(0x40 + record)),
        )
        val p0401 = SimUdsDtc("P0401", 0x00, 0x28)
        val c0035 = SimUdsDtc("C0035", 0x29, 0x28)
        val b1001 = SimUdsDtc("B1001", 0x00, 0x28)

        val engine = ComposedEcu(
            "Engine", 0x7E0, 0x7E8,
            ObdEngineEcu(
                signals, FuelType.DIESEL, vin = vin, calibrationIds = listOf("04L906056KN 0007"), cvns = listOf("5E61B0C4"),
                ecuName = "ECM" to "EngineControl",
            ),
            UdsEcu(
                dids = Scenarios.vagIds("04L906056KN", "0007", "04L907309R", "H05", "R4 2.0l TDI", "AUZ7Z0K1234567", vin, "011A0012342F0800EF00"),
                extraDids = snapshotLive + mapOf(0x295A to { u24(dash() + 2) }), // engine copy of the total (OBDb Q5_ODO)
                dtcs = listOf(p0401),
                snapshots = mapOf(p0401.dtc3 to listOf(snap(1, 151_230, CalendarDate(2023, 3, 14)), snap(2, 152_980, CalendarDate(2023, 9, 2)))),
                extendedData = mapOf(p0401.dtc3 to bytesOf(0x01, 0x07, 0x02, 0x28)),
            ),
        )
        val brakes = ComposedEcu(
            "Brakes (ABS/ESC)", 0x713, 0x77D,
            UdsEcu(
                dids = Scenarios.vagIds("80A907379D", "0110", "80A907379D", "H04", "ESP 9.3", "00000M2E1B5678", vin, "2A3D00C1"),
                extraDids = snapshotLive,
                dtcs = listOf(c0035),
                snapshots = mapOf(c0035.dtc3 to listOf(snap(1, 155_410, CalendarDate(2024, 1, 10)))),
                // This unit does not give the list of its snapshot records (0x19 0x03).
                snapshotIdentification = false,
            ),
        )
        val airbag = ComposedEcu(
            "Airbag", 0x715, 0x77F,
            UdsEcu(
                dids = Scenarios.vagIds("80A959655B", "0450", "80A959655B", "H12", "AirbagAU10", "004F1X0Y5B5678", vin, "13004655") + mapOf(
                    0x2353 to bytesOf(0), // crashes, front
                    0x2354 to bytesOf(1), // crashes, driver side
                    0x2355 to bytesOf(0), // crashes, passenger side
                    0x2356 to bytesOf(0), // crashes, rear (no rollover counter on this unit: 2357 → 0x31)
                ),
                extraDids = snapshotLive,
                dtcs = listOf(b1001),
                snapshots = mapOf(b1001.dtc3 to listOf(snap(1, 93_050, CalendarDate(2024, 6, 1)))),
                extendedData = mapOf(b1001.dtc3 to bytesOf(0x01, 0x01, 0x02, 0x00)),
            ),
        )
        val instruments = ComposedEcu(
            "Instruments", 0x714, 0x77E,
            UdsEcu(
                dids = Scenarios.vagIds("80A920790A", "0352", "80A920790A", "H21", "KOMBI", "AUZ7Z0K5678901", vin, "1E0F0000") + mapOf(
                    0x2243 to u24(8_300), // oil change: distance since the last reset, km
                    0x2244 to u16(140), // oil change: days since the last reset
                    0x22A6 to u16(83), // inspection: distance since, raw * 100 km
                    0x22A7 to u16(140), // inspection: days since
                ),
                extraDids = mapOf(0x22B8 to { u32(dash() * 1000 + 300) }), // odometer, raw / 1000 km (OBDb Q5_ODO_MILEAGE_HR)
            ),
        )
        val gateway = ComposedEcu(
            "Gateway", 0x710, 0x77A,
            UdsEcu(dids = Scenarios.vagIds("4M0907468G", "0930", "4M0907468G", "H35", "GW MLBevo", "1704000000B567", vin, "040203000500")),
        )
        return SimScenario(
            name = "Audi Q5 FY (2019), cluster turned back",
            description = "Faults stored at more km than the dashboard shows, an airbag crash counter and service resets",
            protocol = BusProtocol.CAN_11_500,
            adapter = adapter,
            ecus = listOf(engine, gateway, brakes, airbag, instruments),
            vehicle = vehicle,
            canPadding = 0xAA,
            signals = signals,
        )
    }

    /** `YY MM DD hh mm ss` in packed BCD. */
    fun bcdDate(date: CalendarDate, hour: Int, minute: Int, second: Int): ByteArray =
        listOf(date.year % 100, date.month, date.day, hour, minute, second).map { ((it / 10) shl 4) or (it % 10) }.let { bytesOf(*it.toIntArray()) }

    private fun u16(v: Int): ByteArray = bytesOf((v shr 8) and 0xFF, v and 0xFF)
    private fun u24(v: Long): ByteArray = ByteArray(3) { ((v shr (16 - 8 * it)) and 0xFF).toByte() }
    private fun u32(v: Long): ByteArray = ByteArray(4) { ((v shr (24 - 8 * it)) and 0xFF).toByte() }
}
