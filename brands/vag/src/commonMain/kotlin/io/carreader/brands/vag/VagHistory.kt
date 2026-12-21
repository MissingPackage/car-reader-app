package io.carreader.brands.vag

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.ScaledDataItem
import io.carreader.core.brand.SignalFormat
import io.carreader.core.brand.VehicleContext
import io.carreader.core.history.CrashZone
import io.carreader.core.history.HistoryCatalog
import io.carreader.core.history.HistorySource
import io.carreader.core.history.ServiceKind

/**
 * What VW group units tell about a car's past besides the fault memory, from rows of the OBDb signal sets
 * (CC BY-SA 4.0, see ATTRIBUTION.md) that the bundled model tables do not carry:
 *
 * - Airbag unit (15, 0x715): one crash counter per direction, DIDs 2353-2357, one byte each. Ten group tables
 *   (Cupra Born and Formentor, Seat Arona, Ateca, Ibiza and Leon, Skoda Octavia, VW Jetta, Tiguan and e-Golf) have
 *   these rows with the same layout and none decodes them otherwise, so they are [DataFit.COMMON]; the rollover
 *   counter (2357) is in four of them. OBDb marks the rows unverified for some model years of some models: the
 *   counts are shown as what the airbag unit reports, and they are not mileage evidence.
 * - Instrument cluster (17, 0x714): distance and days since the last oil change (2243, 2244) and inspection
 *   (22A6, 22A7) service, from the Skoda Octavia table only, where OBDb has verified them for model year 2015.
 *   On any other car they are [DataFit.SINGLE_MODEL] and shown with that caveat, never used as evidence.
 *
 * Deliberately left out: how many times a service was reset (no public identifier keeps a count; the cluster keeps
 * only the last reset), the airbag unit's event data recorder (ISO 14229-1 0xFA10-0xFA12 name the EDR identifiers,
 * but the record layout is the maker's) and whether an airbag deployed (a crash counted is not a deployment).
 */
object VagHistory : HistoryCatalog {
    /** The OBDb tables the crash rows were taken from, at the commits in ATTRIBUTION.md. */
    const val CRASH_SOURCE = "OBDb Cupra-Born, Cupra-Formentor, Seat-Arona, Seat-Ateca, Seat-Ibiza, Seat-Leon, " +
        "Skoda-Octavia, Volkswagen-Jetta, Volkswagen-Tiguan, Volkswagen-e-Golf"
    const val SERVICE_SOURCE = "OBDb Skoda-Octavia"
    private const val OCTAVIA = "Skoda Octavia"

    /** Octavia model codes in VIN positions 7-8: 5E (third generation), NX (fourth). */
    private val octaviaCodes = setOf("5E", "NX")

    /** The model year OBDb verified the Octavia service rows for (dbgfilter: up to 2014 and from 2016 unverified). */
    private const val SERVICE_VERIFIED_YEAR = 2015

    private fun crash(zone: CrashZone, did: Int, key: String, name: String) = HistorySource.CrashCount(
        zone,
        VagEcus.AIRBAG,
        ScaledDataItem(
            "vag.history.$key", name, did, SignalFormat(bitLength = 8, unit = "scalar"),
            group = "Airbag", source = CRASH_SOURCE, fit = DataFit.COMMON,
        ),
    )

    internal val crashes: List<HistorySource.CrashCount> = listOf(
        crash(CrashZone.FRONT, 0x2353, "CRASH_FRONT", "Crashes, front"),
        crash(CrashZone.DRIVER_SIDE, 0x2354, "CRASH_DRIVER", "Crashes, driver side"),
        crash(CrashZone.PASSENGER_SIDE, 0x2355, "CRASH_PASSENGER", "Crashes, passenger side"),
        crash(CrashZone.REAR, 0x2356, "CRASH_REAR", "Crashes, rear"),
        crash(CrashZone.ROLLOVER, 0x2357, "CRASH_ROLLOVER", "Crashes, rollover"),
    )

    private fun serviceItem(key: String, name: String, did: Int, format: SignalFormat, fit: DataFit) = ScaledDataItem(
        "vag.history.$key", name, did, format, group = "Instruments", source = SERVICE_SOURCE, fit = fit, origin = OCTAVIA,
    )

    internal fun services(fit: DataFit): List<HistorySource> = listOf(
        HistorySource.ServiceDistance(
            ServiceKind.OIL_CHANGE, VagEcus.INSTRUMENTS,
            serviceItem("SRV_OIL_DIST_SINCE", "Oil change service: distance since last service", 0x2243, SignalFormat(bitLength = 24, unit = "kilometers"), fit),
        ),
        HistorySource.ServiceDays(
            ServiceKind.OIL_CHANGE, VagEcus.INSTRUMENTS,
            serviceItem("SRV_OIL_DAYS_SINCE", "Oil change service: days since last service", 0x2244, SignalFormat(bitLength = 16, unit = "scalar"), fit),
        ),
        HistorySource.ServiceDistance(
            ServiceKind.INSPECTION, VagEcus.INSTRUMENTS,
            serviceItem("SRV_INSP_DIST_SINCE", "Inspection service: distance since last service", 0x22A6, SignalFormat(bitLength = 16, mul = 100.0, unit = "kilometers"), fit),
        ),
        HistorySource.ServiceDays(
            ServiceKind.INSPECTION, VagEcus.INSTRUMENTS,
            serviceItem("SRV_INSP_DAYS_SINCE", "Inspection service: days since last service", 0x22A7, SignalFormat(bitLength = 16, unit = "scalar"), fit),
        ),
    )

    /** How well the Octavia service rows fit [vehicle]. */
    fun serviceFit(vehicle: VehicleContext): DataFit {
        val code = vehicle.vin?.value?.substring(6, 8)
        return when {
            code !in octaviaCodes -> DataFit.SINGLE_MODEL
            vehicle.modelYear == null -> DataFit.YEAR_UNKNOWN
            vehicle.modelYear == SERVICE_VERIFIED_YEAR -> DataFit.MATCHED
            else -> DataFit.YEAR_UNVERIFIED
        }
    }

    override fun sources(vehicle: VehicleContext): List<HistorySource> {
        // The electric platform has no oil service; its cluster rows are not in any table either.
        val services = if (VagData.modelOf(vehicle).platform == VagPlatform.MEB) emptyList() else services(serviceFit(vehicle))
        return crashes + services
    }

    override fun notes(vehicle: VehicleContext): List<String> = listOf(SERVICE_COUNT_NOTE, DEPLOYMENT_NOTE)

    const val SERVICE_COUNT_NOTE = "The cluster keeps only the last reset of each service: how many times it was reset is not stored where it can be read."
    const val DEPLOYMENT_NOTE = "The airbag unit counts crashes it detected; whether an airbag deployed, and the mileage and date of a crash, " +
        "show only as a fault of the airbag unit with its stored records."
}
