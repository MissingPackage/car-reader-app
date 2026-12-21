package io.carreader.brands.vag

import io.carreader.core.coding.CodingCatalog
import io.carreader.core.coding.CodingOption
import io.carreader.core.coding.CodingProfile
import io.carreader.core.coding.CodingSetting
import io.carreader.core.coding.SettingStatus

/**
 * Named long-coding settings of VW group units, each tied to the unit family it was reported for. A profile applies
 * only to a unit whose ASAM/ODX data set (F19E) or part number (F187) says it is that family; every other unit is
 * coded with the byte and bit editor alone.
 *
 * Positions and statuses from clusterleg (features.py, BSD-2-Clause, https://github.com/xodq/clusterleg), which
 * collected them from owner guides. None of them has been tried on a car by this project: they are
 * [SettingStatus.REPORTED] (or not writable by name), and the screen says so.
 */
object VagCodingCatalog {
    private const val SRC_8V = "clusterleg, from audiworld / vwvortex A3 8V threads"
    private const val SRC_DX = "clusterleg, from dx.dragan.ba/audi-sport"

    /** Audi A3 8V virtual cockpit (first generation FPK), part 8V0920890. */
    val A3_8V_FPK = CodingProfile(
        key = "vag_a3_8v_fpk",
        name = "Audi A3 8V virtual cockpit (FPK gen 1)",
        reference = "none here; clusterleg's reference: 2017 A3 8V, cluster 8V0920890 SW 0045",
        dataSets = listOf("EV_DashBoardFPKAU37X"),
        partNumbers = listOf("8V0920890"),
        settings = listOf(
            CodingSetting.bit("vag_cluster_lap_timer", "Lap timer", 1, 3, SettingStatus.REPORTED, SRC_8V),
            CodingSetting.bit("vag_cluster_g_meter", "G-meter (acceleration display)", 10, 2, SettingStatus.REPORTED, SRC_8V,
                note = "Can show 0 on cars without the sensor data."),
            CodingSetting.bit("vag_cluster_engine_data", "Engine data (power and torque)", 15, 4, SettingStatus.REPORTED, SRC_8V,
                note = "Some owners got the G-meter here instead."),
            CodingSetting.bit("vag_cluster_oil_temp_a", "Oil temperature (variant A)", 1, 0, SettingStatus.CONFLICT, SRC_8V,
                note = "One list puts oil temperature here, another in byte 10 bit 1."),
            CodingSetting.bit("vag_cluster_oil_temp_b", "Oil temperature on all menus (variant B)", 10, 1, SettingStatus.CONFLICT, SRC_8V,
                note = "One list puts oil temperature here, another in byte 1 bit 0."),
            CodingSetting("vag_cluster_variant", "Car variant (whole byte)", 2, 0xFF, listOf(CodingOption("Stock (18)", 0x18)),
                SettingStatus.LOCKED, "clusterleg", note = "Changing it changed the range estimate on clusterleg's reference car."),
        ),
    )

    /** Other Audi first-generation virtual cockpits: TT 8S, A4 B9, A5 F5, Q5 FY, Q7 4M, Q2. */
    val AUDI_GEN1_FPK = CodingProfile(
        key = "vag_audi_gen1_fpk",
        name = "Audi virtual cockpit, first generation (TT 8S, A4 B9, A5 F5, Q5 FY, Q7 4M, Q2)",
        reference = "none",
        dataSets = listOf("EV_DashBoardFPK"),
        settings = listOf(
            CodingSetting.bit("vag_cluster_lap_timer", "Lap timer", 1, 3, SettingStatus.REPORTED, SRC_DX),
            CodingSetting.bit("vag_cluster_g_meter", "G-meter (acceleration display)", 10, 2, SettingStatus.REPORTED, SRC_DX),
            CodingSetting.bit("vag_cluster_engine_data", "Engine data (power and torque)", 15, 4, SettingStatus.REPORTED, SRC_DX),
        ),
    )

    /** Most specific first. */
    val catalog = CodingCatalog(listOf(A3_8V_FPK, AUDI_GEN1_FPK))
}
