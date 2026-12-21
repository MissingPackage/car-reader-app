package io.carreader.brands.vag

import io.carreader.brands.vag.data.ObdbAudiQ4Etron
import io.carreader.brands.vag.data.ObdbAudiQ5
import io.carreader.brands.vag.data.ObdbSkodaEnyaq
import io.carreader.brands.vag.data.ObdbVolkswagenId4
import io.carreader.brands.vag.data.ObdbVolkswagenPassat
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbTable

/** The group's diagnostic architectures that change which units exist. */
enum class VagPlatform {
    /** Combustion and hybrid cars (MQB, MLB-evo): units on 11-bit CAN, the Q5 plug-in hybrid battery on 29-bit. */
    COMBUSTION,

    /** Electric cars on MEB (Enyaq, ID.3, ID.4, ID.5, Q4 e-tron, Born): drive and battery units on 29-bit CAN. */
    MEB,

    /** No VIN, or a model code this module does not know: every unit is probed. */
    UNKNOWN,
}

/** The models the bundled OBDb signal sets were written for. */
enum class VagModel(internal val tables: List<ObdbTable>?, val platform: VagPlatform) {
    PASSAT(listOf(ObdbVolkswagenPassat), VagPlatform.COMBUSTION),
    Q5(listOf(ObdbAudiQ5), VagPlatform.COMBUSTION),
    ENYAQ(listOf(ObdbSkodaEnyaq), VagPlatform.MEB),
    ID4(listOf(ObdbVolkswagenId4), VagPlatform.MEB),
    Q4_ETRON(listOf(ObdbAudiQ4Etron), VagPlatform.MEB),

    /** An MEB model without a table of its own (ID.3, ID.5, Born...): the MEB tables, merged. */
    OTHER_MEB(null, VagPlatform.MEB),

    /** Another combustion model of the group (Golf, Tiguan, A4...): no table of its own. */
    OTHER(null, VagPlatform.COMBUSTION),

    /** No VIN, or a model code that cannot be placed. */
    UNKNOWN(null, VagPlatform.UNKNOWN),
}

/** Which bundled table fits a car: VAG VINs carry the model code in positions 7-8 (European layout). */
object VagData {
    internal val tables: List<ObdbTable> = listOf(ObdbVolkswagenPassat, ObdbAudiQ5, ObdbSkodaEnyaq, ObdbVolkswagenId4, ObdbAudiQ4Etron)

    // 3C: Passat B6/B7, 3G: Passat B8, A3: Passat NMS. The Arteon (3H) shares the platform but has no table of its
    // own: it is another model, which gets only the rows two tables agree on.
    private val passatCodes = setOf("3C", "3G", "A3")
    private val q5Codes = setOf("8R", "FY")

    // MEB model codes: NY Enyaq (and Enyaq Coupé), E2 ID.4, FZ Q4 e-tron; E1 ID.3, E3 ID.5, K1 Cupra Born, EB ID. Buzz.
    private const val ENYAQ = "NY"
    private const val ID4 = "E2"
    private const val Q4_ETRON = "FZ"
    private val otherMebCodes = setOf("E1", "E3", "K1", "EB")

    fun modelOf(vehicle: VehicleContext): VagModel {
        val vin = vehicle.vin?.value ?: return VagModel.UNKNOWN
        return when (val code = vin.substring(6, 8)) {
            in passatCodes -> VagModel.PASSAT
            in q5Codes -> VagModel.Q5
            ENYAQ -> VagModel.ENYAQ
            ID4 -> VagModel.ID4
            Q4_ETRON -> VagModel.Q4_ETRON
            in otherMebCodes -> VagModel.OTHER_MEB
            // Group VINs write "ZZZ" in positions 4-6 and the model code in 7-8 for Europe; letters and digits only.
            else -> if (code.all { it.isLetterOrDigit() }) VagModel.OTHER else VagModel.UNKNOWN
        }
    }

    /** The MEB tables, merged for an MEB model without a table of its own. */
    internal val mebTables: List<ObdbTable> = listOf(ObdbSkodaEnyaq, ObdbVolkswagenId4, ObdbAudiQ4Etron)
}
