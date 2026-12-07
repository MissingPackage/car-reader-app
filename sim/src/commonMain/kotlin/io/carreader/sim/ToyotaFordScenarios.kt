package io.carreader.sim

import io.carreader.core.link.BusProtocol
import kotlin.math.roundToInt

/**
 * Toyota and Ford cars for the simulator. Addresses, identifiers and layouts follow the OBDb tables bundled in
 * brands/toyota and brands/ford; part numbers and serials are made up. Fresh state per call.
 */
object ToyotaFordScenarios {

    /**
     * 2018 Toyota Yaris Hybrid (XP130), CAN 11-bit 500k. The classic units answer KWP2000 0x21 local identifiers:
     * engine 7E0 (block 01 with coolant and rpm, odometer copy at 28), ABS 7B0 (wheel speeds at 03), instrument
     * cluster 7C0 (speed at 21, battery voltage at 13). The hybrid unit 7E2 answers but has no table rows here.
     */
    fun toyotaYarisHybrid(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR): SimScenario {
        val vin = "VNKKD3D320A123456"
        val vehicle = SimVehicleState(fuelLevelPercent = 55.0, ambientC = 14.0, odometerKm = 64_210)
        val signals = LiveSignals(vehicle, diesel = false)
        val wheel = { bytesOf((signals.speedKmh / 1.28).roundToInt().coerceIn(0, 255)) }
        val engine = ComposedEcu(
            "Engine", 0x7E0, 0x7E8,
            ObdEngineEcu(signals, FuelType.PETROL, vin = vin, storedDtcs = listOf("P0171"), calibrationIds = listOf("A3567000"), cvns = listOf("1F2E3D4C"), ecuName = "ECM" to "EngineControl"),
            UdsEcu(
                localIds = mapOf(
                    // Block 01 (2017-2021 layout): coolant at byte 9, rpm / 4 at bytes 10-11.
                    0x01 to { ByteArray(9) + bytesOf((signals.coolantC + 40).roundToInt().coerceIn(0, 255)) + (signals.rpm * 4).roundToInt().coerceIn(0, 0xFFFF).u16() },
                    0x28 to { vehicle.odometerKm.u24() },
                ),
                dtcs = listOf(SimUdsDtc("P0171", 0x00, 0x2F)),
            ),
        )
        val abs = ComposedEcu(
            "ABS", 0x7B0, 0x7B8,
            UdsEcu(localIds = mapOf(0x03 to { wheel() + wheel() + wheel() + wheel() })),
        )
        val cluster = ComposedEcu(
            "Instrument cluster", 0x7C0, 0x7C8,
            UdsEcu(
                localIds = mapOf(
                    0x21 to { bytesOf(signals.speedKmh.roundToInt().coerceIn(0, 255)) },
                    0x13 to { bytesOf((signals.moduleVolts * 10).roundToInt().coerceIn(0, 255)) },
                ),
                dtcs = listOf(SimUdsDtc("B1499", 0x00, 0x28)),
            ),
        )
        val hybrid = ComposedEcu("Hybrid control", 0x7E2, 0x7EA, UdsEcu(localIds = mapOf(0x61 to { ByteArray(8) })))
        return SimScenario(
            name = "Toyota Yaris Hybrid (2018)",
            description = "CAN 11-bit 500k: engine, hybrid, ABS and cluster answer KWP2000 local identifiers",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = listOf(engine, hybrid, abs, cluster),
            vehicle = vehicle, signals = signals,
        )
    }

    /**
     * 2021 Toyota Corolla Hybrid built in the UK, cluster set to miles. The 2019+ units 700 (engine), 7D2 (hybrid
     * control) and 747 (HV battery) keep the odometer in the cluster's unit at DID 0103 (unit byte 2 = miles);
     * the engine run time is DID 15E8 bytes 10-11. [odometerOffsetMiles] moves one unit's copy, for tests.
     */
    fun toyotaCorollaUk(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR, odometerOffsetMiles: Int = 0): SimScenario {
        val vin = "SB1Z93BE10E123456"
        val vehicle = SimVehicleState(fuelLevelPercent = 70.0, ambientC = 9.0, odometerKm = 48_280)
        val signals = LiveSignals(vehicle, diesel = false)
        val miles = { (vehicle.odometerKm / 1.609344).roundToInt() }
        fun odo(offset: Int = 0) = { bytesOf(0x02) + (miles() + offset).u24() }
        val ids = mapOf(0xF190 to vin.encodeToByteArray(), 0xF187 to "89661-02T10".encodeToByteArray())
        val ecus = listOf(
            ComposedEcu("Engine (OBD)", 0x7E0, 0x7E8, ObdEngineEcu(signals, FuelType.PETROL, vin = vin, storedDtcs = emptyList(), calibrationIds = listOf("F1C7E000"), cvns = listOf("0A0B0C0D"), ecuName = "ECM" to "EngineControl")),
            ComposedEcu("Engine", 0x700, 0x708, UdsEcu(dids = ids, extraDids = mapOf(0x0103 to odo(), 0x15E8 to { ByteArray(10) + 1_312.u16() }))),
            ComposedEcu("Hybrid control", 0x7D2, 0x7DA, UdsEcu(dids = ids, extraDids = mapOf(0x0103 to odo(odometerOffsetMiles)), dtcs = listOf(SimUdsDtc("P0A80", 0x00, 0x28)))),
            ComposedEcu("HV battery", 0x747, 0x74F, UdsEcu(dids = ids, extraDids = mapOf(0x0103 to odo()))),
        )
        return SimScenario(
            name = "Toyota Corolla Hybrid (2021, UK)",
            description = "CAN 11-bit 500k: 2019+ units with the odometer kept in miles",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = ecus, vehicle = vehicle, signals = signals,
        )
    }

    /**
     * 2019 Ford Focus 1.0 EcoBoost (mk4), CAN 11-bit 500k. PCM 7E0, TCM 7E1, cluster 720, BCM 726 and ABS 760
     * answer; each keeps the odometer at DID DD01 (the cluster also at 404C, 0.1 km). With [clusterRollbackKm]
     * the cluster and the BCM show less than the PCM, TCM and ABS copies (a rolled-back dashboard).
     */
    fun fordFocus(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR, clusterRollbackKm: Int = 0): SimScenario {
        val vin = "WF0NXXGCHNKA12345"
        val vehicle = SimVehicleState(fuelLevelPercent = 35.0, ambientC = 11.0, odometerKm = 97_640)
        val signals = LiveSignals(vehicle, diesel = false)
        val shown = { vehicle.odometerKm - clusterRollbackKm }
        fun ids(part: String) = mapOf(0xF188 to part.encodeToByteArray(), 0xF187 to part.encodeToByteArray(), 0xF190 to vin.encodeToByteArray())
        val ecus = listOf(
            ComposedEcu(
                "PCM", 0x7E0, 0x7E8,
                ObdEngineEcu(signals, FuelType.PETROL, vin = vin, storedDtcs = listOf("P0299"), calibrationIds = listOf("KX6A-14C204-ACC"), cvns = listOf("2B3C4D5E"), ecuName = "ECM" to "EngineControl"),
                UdsEcu(
                    dids = ids("KX6A-12A650-ACC"),
                    extraDids = mapOf(0xDD01 to { vehicle.odometerKm.u24() }, 0xF4A6 to { (vehicle.odometerKm * 10).u32() }),
                    dtcs = listOf(SimUdsDtc("P0299", 0x00, 0x2F)),
                ),
            ),
            ComposedEcu("TCM", 0x7E1, 0x7E9, UdsEcu(dids = ids("JX6P-14C337-AB"), extraDids = mapOf(0xDD01 to { vehicle.odometerKm.u24() }))),
            ComposedEcu("IPC", 0x720, 0x728, UdsEcu(dids = ids("JX7T-10849-AFL"), extraDids = mapOf(0x404C to { (shown() * 10).u24() }))),
            ComposedEcu("BCM", 0x726, 0x72E, UdsEcu(dids = ids("JX6T-14B321-AE"), extraDids = mapOf(0xDD01 to { shown().u24() }), dtcs = listOf(SimUdsDtc("B1352", 0x00, 0x28)))),
            ComposedEcu("ABS", 0x760, 0x768, UdsEcu(dids = ids("JX61-2C405-AB"), extraDids = mapOf(0xDD01 to { vehicle.odometerKm.u24() }))),
        )
        return SimScenario(
            name = if (clusterRollbackKm > 0) "Ford Focus (2019), rolled-back odometer" else "Ford Focus 1.0 EcoBoost (2019)",
            description = "CAN 11-bit 500k: PCM, TCM, cluster, BCM and ABS answer, each with its odometer copy",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = ecus, vehicle = vehicle, signals = signals,
        )
    }

    /** 2012 Ford Fiesta: the cluster and body units sit on MS-CAN, so only PCM and TCM answer on the OBD bus. */
    fun fordFiestaMsCan(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR): SimScenario {
        val vin = "WF0DXXGAKDCA12345"
        val vehicle = SimVehicleState(fuelLevelPercent = 20.0, ambientC = 7.0, odometerKm = 143_900)
        val signals = LiveSignals(vehicle, diesel = false)
        val ecus = listOf(
            ComposedEcu(
                "PCM", 0x7E0, 0x7E8,
                ObdEngineEcu(signals, FuelType.PETROL, vin = vin, storedDtcs = emptyList(), calibrationIds = listOf("CV21-14C204-AA"), cvns = listOf("11223344"), ecuName = "ECM" to "EngineControl"),
                UdsEcu(extraDids = mapOf(0xDD01 to { vehicle.odometerKm.u24() })),
            ),
            ComposedEcu("TCM", 0x7E1, 0x7E9, UdsEcu()),
        )
        return SimScenario(
            name = "Ford Fiesta (2012), body units on MS-CAN",
            description = "CAN 11-bit 500k: only PCM and TCM answer; cluster and BCM are on the slower bus",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = ecus, vehicle = vehicle, signals = signals,
        )
    }

    private fun Int.u24(): ByteArray = bytesOf((this shr 16) and 0xFF, (this shr 8) and 0xFF, this and 0xFF)
    private fun Int.u32(): ByteArray = bytesOf((this ushr 24) and 0xFF, (this shr 16) and 0xFF, (this shr 8) and 0xFF, this and 0xFF)
}
