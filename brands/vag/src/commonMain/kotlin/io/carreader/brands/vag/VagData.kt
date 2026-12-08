package io.carreader.brands.vag

import io.carreader.brands.vag.data.ObdbAudiQ5
import io.carreader.brands.vag.data.ObdbVolkswagenPassat
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbTable

/** The models the bundled OBDb signal sets were written for. */
enum class VagModel(internal val tables: List<ObdbTable>?) {
    PASSAT(listOf(ObdbVolkswagenPassat)),
    Q5(listOf(ObdbAudiQ5)),

    /** No VIN, or another model of the group (Golf, Tiguan, A4...): no table of its own. */
    UNKNOWN(null),
}

/** Which bundled table fits a car: VAG VINs carry the model code in positions 7-8 (European layout). */
object VagData {
    internal val tables: List<ObdbTable> = listOf(ObdbVolkswagenPassat, ObdbAudiQ5)

    private val passatCodes = setOf("3C", "3G", "A3", "3H")
    private val q5Codes = setOf("8R", "FY")

    fun modelOf(vehicle: VehicleContext): VagModel {
        val code = vehicle.vin?.value?.substring(6, 8) ?: return VagModel.UNKNOWN
        return when (code) {
            in passatCodes -> VagModel.PASSAT
            in q5Codes -> VagModel.Q5
            else -> VagModel.UNKNOWN
        }
    }
}
