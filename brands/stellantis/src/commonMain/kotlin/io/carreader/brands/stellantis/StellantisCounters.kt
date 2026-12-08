package io.carreader.brands.stellantis

import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.obdb.ObdbCounterEntry
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.mileage.CounterRole
import io.carreader.core.mileage.CounterSource

/**
 * Mileage counters of Stellantis cars, all from the bundled OBDb tables (CC BY-SA 4.0, see ATTRIBUTION.md).
 * An entry names a unit and a DID; it is offered only when the car's platform probes that unit and every
 * bundled table that has the row decodes it the same way (a DID read with two layouts is too doubtful to
 * compare). DID, scaling and name come from the OBDb row unchanged.
 *
 * Deliberately left out:
 * - The instrument cluster: no source names its address on either platform, so there is no dashboard value;
 *   the check compares the module totals with each other (and with OBD-II PID A6 where the car has it).
 * - FCA cars: OBDb's Fiat odometer rows are still "dbg"; the North American Jeep engine odometer (7E0/043B,
 *   8.192-mile steps) comes from Jeep tables only and the same WMIs also cover Ram, Dodge and Chrysler
 *   models no source covers, so it is not offered.
 *
 * OBDb marks the PSA rows as verified for some model years only ("dbgfilter"); where the year is not known or
 * not among them the values are shown without counting towards a verdict, and [UNVERIFIED_NOTE] says so. With no
 * dashboard source the worst verdict is DIFFERENCES ([io.carreader.core.mileage.VerdictLimit.NO_DASHBOARD]).
 * - Mileage-since-service, distance-to-oil-change and particulate-filter distances: not lifetime totals.
 */
class StellantisCounters(private val module: StellantisBrandModule) : CounterCatalog {

    /**
     * PSA: the engine and the electric units of the e-208 return a total under the same identifier D49C, the
     * gearbox under its own D802 (OBDb Peugeot 208/308/3008). No source says whether D49C is a count each unit
     * keeps or the total it receives over the network; one identifier on four units reads like the second, so its
     * readings are one [NETWORK_ODOMETER] witness together, not four.
     */
    internal val entries: List<ObdbCounterEntry> = listOf(
        ObdbCounterEntry(CounterRole.TOTAL, PsaPlatform.ENGINE, 0xD49C, sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, PsaPlatform.GEARBOX, 0xD802),
        ObdbCounterEntry(CounterRole.TOTAL, PsaPlatform.TRACTION_BATTERY, 0xD49C, sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, PsaPlatform.ELECTRIC_POWERTRAIN, 0xD49C, sharedSignal = NETWORK_ODOMETER),
        ObdbCounterEntry(CounterRole.TOTAL, PsaPlatform.ELECTRIC_MOTOR, 0xD49C, sharedSignal = NETWORK_ODOMETER),
    )

    override fun notes(vehicle: VehicleContext): List<String> {
        val platforms = module.platformsFor(vehicle)
        // No platform chosen (the ids were held back, or the VIN is missing): no unit was asked for a total.
        if (platforms.isEmpty()) return listOf(NO_UNITS_NOTE)
        val fca = platforms.any { it.id == StellantisPlatformId.FCA }
        return listOf(CLUSTER_NOTE, if (fca) FCA_NOTE else UNVERIFIED_NOTE)
    }

    override fun sources(vehicle: VehicleContext): List<CounterSource> {
        val probed = module.ecuCatalog(vehicle).map { it.address.requestId }.toSet()
        return PsaPlatform.catalog.counterSources("stellantis", entries, probed, vehicle)
    }

    companion object {
        /** [CounterSource.sharedSignal] of DID D49C. */
        const val NETWORK_ODOMETER = "psa.D49C"

        const val NO_UNITS_NOTE = "No control unit of this car was asked for its mileage (the control modules screen says why), so only the OBD-II odometer can be read, where the car has it."

        const val CLUSTER_NOTE = "The instrument cluster's mileage is not read: no public source gives its address on Stellantis cars, so module totals are compared with each other."
        const val FCA_NOTE = "On FCA-platform cars no public mileage identifier is verified for the engine or other units yet, so only the OBD-II odometer can be read."
        const val UNVERIFIED_NOTE = "The module totals come from community data verified for some model years only: a difference between them is a reason to look closer, not a proof."
    }
}
