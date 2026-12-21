package io.carreader.brands.vag

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.mileage.CounterRole

/**
 * Mileage and operating-time counters of VW group cars, all taken from the bundled OBDb signal sets
 * (CC BY-SA 4.0, see ATTRIBUTION.md): each entry names a unit and an identifier, and the session and scaling
 * come from the table row unchanged. A counter is offered for a car only when its model table has the row; for
 * a model without a table of its own (Golf, Tiguan, A4, ID.3...), only when two tables or more have it with the
 * same layout: a model-specific identifier could decode to nonsense on another gearbox or ESC unit. Electric MEB
 * cars have no engine: their running totals are in the drive unit (17FC0076) and the battery unit (17FC007B).
 *
 * Deliberately left out:
 * - Gateway 710/2A0A "PASSAT_ODO_V2": its row has offset -40 and minimum -40 (a temperature pattern), and the
 *   Audi Q5 set uses the same DID for a battery temperature. Too doubtful to compare.
 * - PQ35-prefixed rows (the platform before MQB, e.g. the 16-bit little-endian clutch kiss-point stamps: a byte
 *   order wrong for a given gearbox turns 12 000 km into 450 600 km and would raise a false alarm) and the
 *   "Odometer with ECU installed" row (unit metres in a 24-bit field, at most 16 777 m, so not a lifetime total).
 * - Airbag, door and other units: no OBDb row stores mileage there.
 * - The mileage stamps stored with UDS fault codes (DTC snapshot / extended data): VAG's record layout is not
 *   public. The vehicle history ([io.carreader.core.history.HistoryReader]) reads them and finds the mileage field
 *   by measurement; they join the comparison from there, as event stamps.
 */
object VagCounters {
    private fun entry(role: CounterRole, ecu: EcuDescriptor, did: Int, bitOffset: Int = 0) =
        ObdbCounterEntry(role, ecu, did, bitOffset = bitOffset, idFromRow = true)

    internal val entries: List<ObdbCounterEntry> = listOf(
        // Instrument cluster: the dashboard total. High resolution first, the 03-session copy second.
        entry(CounterRole.DASHBOARD, VagEcus.INSTRUMENTS, 0x22B8), // ODO_MILEAGE_HR
        entry(CounterRole.DASHBOARD, VagEcus.INSTRUMENTS, 0x2203), // ODO_DASH (Passat)
        // Running copies in other units.
        entry(CounterRole.TOTAL, VagEcus.ENGINE, 0x295A), // ODO
        entry(CounterRole.TOTAL, VagEcus.ELECTRIC_DRIVE, 0x295A), // ENG_ODO (Enyaq, ID.4, Q4 e-tron)
        entry(CounterRole.TOTAL, VagEcus.HV_BATTERY, 0x02BD, bitOffset = 8), // BMS_ODO (ID.4; Q4 e-tron row is dbg)
        entry(CounterRole.TOTAL, VagEcus.ENGINE, 0x1160), // ODO_HD
        entry(CounterRole.TOTAL, VagEcus.TRANSMISSION, 0x3841), // ODO_V1 (Passat)
        entry(CounterRole.TOTAL, VagEcus.TRANSMISSION, 0x3887), // MQB_TCM_ODO_2 (Passat)
        // Mileage recorded at past events.
        entry(CounterRole.EVENT_STAMP, VagEcus.ENGINE, 0x5149), // CHAIN_ELONGATION
        entry(CounterRole.EVENT_STAMP, VagEcus.ENGINE, 0x516C), // CHAIN_ELONGATION_INLET
        entry(CounterRole.EVENT_STAMP, VagEcus.BRAKES, 0x180E, bitOffset = 8), // BDD_ODO (Passat)
        entry(CounterRole.EVENT_STAMP, VagEcus.BRAKES, 0x1821, bitOffset = 8), // TPMS_ODO_RDG_AT_LAST_ADAPT (Passat)
        entry(CounterRole.EVENT_STAMP, VagEcus.BRAKES, 0x1821, bitOffset = 136), // TPMS_ODO_RDG_AT_LAST_WARN (Passat)
        entry(CounterRole.EVENT_STAMP, VagEcus.BRAKES, 0x18B6, bitOffset = 8), // CNT_STEER_SUPPORT_ODO_RDG_OF_LAST_ACT (Passat)
        // Operating time: gearbox drive time, a better match for distance than engine hours (no idling).
        entry(CounterRole.OPERATING_TIME, VagEcus.TRANSMISSION, 0x0302), // DRIVE_TIME
    )

    const val SNAPSHOT_NOTE = "Mileage stamps stored with fault codes are read by the vehicle history: the VW group record " +
        "layout is not public, so their place is found by measurement on the car."
    const val UNITS_NOTE = "No public identifier is known for a mileage value in the airbag, gateway, door or comfort units."
}
