package io.carreader.sim

import io.carreader.core.link.BusProtocol
import kotlin.math.roundToInt

/**
 * Mercedes-Benz and smart cars for the simulator. Addresses, identifiers and layouts follow the OBDb tables bundled
 * in brands/mercedes and the unit list of brands/smart; part numbers and serials are made up. Fresh state per call.
 */
object MercedesSmartScenarios {

    /**
     * 2017 Mercedes-Benz C 220 d (W205), CAN 11-bit 500k. Engine 7E0 (fuel level DID 2030, oil temperature 2095),
     * transmission 7E1 (KWP2000 block 0x30 with the gear), ESP 7E2 (wheel speeds 2001) and the instrument cluster
     * at 60A, which answers on 481 (odometer DID 0001, 24-bit km).
     */
    fun mercedesCClass(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR): SimScenario {
        val vin = "WDD2050041R123456"
        val vehicle = SimVehicleState(fuelLevelPercent = 48.0, ambientC = 12.0, odometerKm = 112_480)
        val signals = LiveSignals(vehicle, diesel = true)
        fun ids(part: String) = mapOf(0xF187 to part.encodeToByteArray(), 0xF190 to vin.encodeToByteArray())
        val oilRaw = { (((signals.oilC * 9 / 5 + 32) + 54) * 20 / 27).roundToInt().coerceIn(0, 255) }
        val wheel = { (signals.speedKmh * 100).roundToInt().coerceIn(0, 0xFFFE).u16() }
        val ecus = listOf(
            ComposedEcu(
                "Engine", 0x7E0, 0x7E8,
                ObdEngineEcu(signals, FuelType.DIESEL, vin = vin, storedDtcs = listOf("P2459"), calibrationIds = listOf("6519003500"), cvns = listOf("5A6B7C8D"), ecuName = "ECM" to "EngineControl"),
                UdsEcu(
                    dids = ids("A6519003500"),
                    extraDids = mapOf(
                        0x2030 to { (66.0 * vehicle.fuelLevelPercent / 100 / 0.099934824).roundToInt().u16() },
                        0x2095 to { bytesOf(oilRaw()) },
                    ),
                    dtcs = listOf(SimUdsDtc("P2459", 0x00, 0x2F)),
                ),
            ),
            ComposedEcu(
                "Transmission", 0x7E1, 0x7E9,
                UdsEcu(dids = ids("A0009010400"), localIds = mapOf(0x30 to { ByteArray(10) + bytesOf(if (signals.speedKmh < 3) 0 else 3) + bytesOf(0) })),
            ),
            ComposedEcu("ESP", 0x7E2, 0x7EA, UdsEcu(dids = ids("A2059002611"), extraDids = mapOf(0x2001 to { wheel() + wheel() + wheel() + wheel() }))),
            ComposedEcu(
                "Instrument cluster", 0x60A, 0x481,
                UdsEcu(dids = ids("A2059006105"), extraDids = mapOf(0x0001 to { vehicle.odometerKm.u24() }), dtcs = listOf(SimUdsDtc("B1476", 0x00, 0x28))),
            ),
        )
        return SimScenario(
            name = "Mercedes-Benz C 220 d (2017)",
            description = "CAN 11-bit 500k: engine, transmission, ESP and the cluster (reply 481) answer",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = ecus, vehicle = vehicle, signals = signals,
        )
    }

    /**
     * 2016 smart fortwo 453 (Renault-based), CAN 11-bit 500k. Engine 7E0, instrument cluster 743 (reply 763) and
     * body control 745 (reply 765) answer identification and DTC reads; no live data is bundled for them.
     */
    fun smartFortwo453(adapter: SimAdapterProfile = SimAdapterProfile.SIMULATOR): SimScenario {
        val vin = "WME4533421Y123456"
        val vehicle = SimVehicleState(fuelLevelPercent = 30.0, ambientC = 16.0, odometerKm = 38_900)
        val signals = LiveSignals(vehicle, diesel = false)
        fun ids(part: String) = mapOf(0xF187 to part.encodeToByteArray(), 0xF190 to vin.encodeToByteArray())
        val ecus = listOf(
            ComposedEcu(
                "Engine", 0x7E0, 0x7E8,
                ObdEngineEcu(signals, FuelType.PETROL, vin = vin, storedDtcs = emptyList(), calibrationIds = listOf("237100843R"), cvns = listOf("0C1D2E3F"), ecuName = "ECM" to "EngineControl"),
                UdsEcu(dids = ids("237100843R")),
            ),
            ComposedEcu("Instrument cluster", 0x743, 0x763, UdsEcu(dids = ids("A4539004102"), dtcs = listOf(SimUdsDtc("U0140", 0x00, 0x28)))),
            ComposedEcu("Body control", 0x745, 0x765, UdsEcu(dids = ids("A4539001804"))),
        )
        return SimScenario(
            name = "smart fortwo 453 (2016)",
            description = "CAN 11-bit 500k: engine, cluster (reply 763) and body control (reply 765) answer",
            protocol = BusProtocol.CAN_11_500, adapter = adapter, ecus = ecus, vehicle = vehicle, signals = signals,
        )
    }

    private fun Int.u24(): ByteArray = bytesOf((this shr 16) and 0xFF, (this shr 8) and 0xFF, this and 0xFF)
}
