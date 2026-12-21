package io.carreader.brands.vag

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.IdFormat
import io.carreader.core.brand.IdentificationDid
import io.carreader.core.brand.VehicleContext
import io.carreader.core.coding.LongCodingProtocol
import io.carreader.core.brand.obdb.ObdbBrandModule
import io.carreader.core.history.HistoryCatalog
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.brand.obdb.ObdbTable
import io.carreader.core.text.CoreMessages
import io.carreader.core.vin.Vin
import io.carreader.core.text.MessageSet

/**
 * Volkswagen group (VW, Audi, Skoda, Seat, Cupra) on UDS over 11-bit CAN: MQB and MLB-evo cars, e.g.
 * Passat B8 (2015+) and Q5 FY (2017+). Older cars (Passat B6/B7, Q5 8R) reach most modules only through
 * KWP2000 over VW TP2.0, which ELM327 adapters cannot do; [scanNotes] says so when it looks like that case.
 *
 * Measurements and counters come from the bundled OBDb tables through the shared [ObdbBrandModule]: the table of
 * the car's model when VIN positions 7-8 name a model with a table ([VagData.modelOf]), all tables merged otherwise.
 *
 * Electric cars on MEB (Enyaq, ID.4, Q4 e-tron...) keep their drive and battery units on 29-bit CAN ids
 * (17FC00xx, answering on 17FE00xx); [units] adds them where the platform may have them. After the listed units,
 * the scan searches the rest of the group's 11-bit request range ([searchCandidates]), so a unit the list lacks is
 * found by asking the car.
 *
 * The UI can force this module for any car through [io.carreader.core.brand.BrandRegistry.byId] ("vag").
 */
class VagBrandModule(genericText: GenericDtcText = GenericDtcText.Sae) : ObdbBrandModule(VagData.tables, genericText) {
    override val id: String = ID
    override val displayName: String = "Volkswagen Group (VW, Audi, Skoda, Seat, Cupra)"
    override val messages: MessageSet = VagMessages

    override fun supports(vehicle: VehicleContext): Boolean {
        vehicle.manufacturer?.let { return it.groupId == ID }
        // No manufacturer resolved: fall back to the group's own WMIs.
        val wmi = vehicle.vin?.wmi ?: return false
        return wmi in VAG_WMIS
    }

    /**
     * The listed units the car's platform can have: the 29-bit units of the electric platform are asked only on MEB
     * cars, on the Q5 (its plug-in hybrid battery) and on cars whose model is not known.
     */
    override fun units(vehicle: VehicleContext): List<EcuDescriptor> {
        val model = VagData.modelOf(vehicle)
        return when {
            model.platform != VagPlatform.COMBUSTION -> VagEcus.all
            model == VagModel.Q5 -> VagEcus.all.filter { it !in VagEcus.extended29 || it == VagEcus.HV_BATTERY }
            else -> VagEcus.all.filter { it !in VagEcus.extended29 }
        }
    }

    /** After the listed units, the rest of the group's 11-bit request range (CAN cars only). */
    override fun searchCandidates(vehicle: VehicleContext): List<EcuDescriptor> =
        if (vehicle.canBus) VagEcus.searchCandidates() else emptyList()

    override fun modelTables(vehicle: VehicleContext): List<ObdbTable>? = VagData.modelOf(vehicle).tables

    /** The group writes the model year in VIN position 10 for every market. */
    override fun vinCarriesModelYear(vin: Vin): Boolean = true

    override val identificationDids: List<IdentificationDid> = listOf(
        IdentificationDid(CoreMessages.ID_PART_NUMBER.text(), 0xF187),
        IdentificationDid(CoreMessages.ID_SOFTWARE_VERSION.text(), 0xF189),
        IdentificationDid(CoreMessages.ID_HARDWARE_NUMBER.text(), 0xF191),
        IdentificationDid(CoreMessages.ID_HARDWARE_VERSION.text(), 0xF1A3),
        IdentificationDid(CoreMessages.ID_SYSTEM_NAME.text(), 0xF197),
        IdentificationDid(CoreMessages.ID_SERIAL_NUMBER.text(), 0xF18C),
        IdentificationDid(CoreMessages.ID_VIN.text(), 0xF190),
        IdentificationDid(CoreMessages.ID_CODING.text(), 0x0600, IdFormat.HEX),
    )

    override val counterEntries: List<ObdbCounterEntry> get() = VagCounters.entries

    override val commonCountersOnly: Boolean = true

    override val longCoding: LongCodingProtocol = VagLongCoding()
    override val historyCatalog: HistoryCatalog get() = VagHistory

    override fun counterNotes(vehicle: VehicleContext): List<String> = listOf(VagCounters.SNAPSHOT_NOTE, VagCounters.UNITS_NOTE)

    override fun absentNote(ecu: EcuDescriptor): String? =
        if (ecu.address.requestId == VagEcus.GATEWAY.address.requestId) TP20_NOTE else null

    override fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        if (!vehicle.canBus) return listOf(KLINE_NOTE)
        val present = reports.filter { it.present }.map { it.ecu.address.requestId }
        if (reports.size > 1 && present.isNotEmpty() && present.all { it in VagEcus.obdRange }) return listOf(TP20_NOTE)
        return emptyList()
    }

    companion object {
        const val ID = "vag"

        const val TP20_NOTE = "Only the engine-side modules answered on UDS. This car probably reaches its other " +
            "modules through VW TP2.0 (KWP2000), used before MQB/MLB-evo (e.g. Passat B6/B7, Q5 8R). ELM327 " +
            "adapters cannot speak TP2.0, so those modules are not supported yet."

        const val KLINE_NOTE = "This car does not use CAN for diagnostics: VAG modules on K-line (KW1281/KWP2000) " +
            "are not supported yet."

        /** WMIs of the group (VW, VW commercial, Audi, Skoda, Seat/Cupra), used only when no manufacturer is known. */
        val VAG_WMIS = setOf(
            "WVW", "WV1", "WV2", "WV3", "1VW", "3VW", "9BW", "AAV", "XW8",
            "WAU", "WA1", "WUA", "TRU",
            "TMB", "VSS",
        )
    }
}
