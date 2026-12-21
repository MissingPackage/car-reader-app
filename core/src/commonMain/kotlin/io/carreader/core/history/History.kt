package io.carreader.core.history

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.VehicleContext
import io.carreader.core.mileage.CounterReading
import io.carreader.core.obd2.Dtc

/** The impact directions an airbag unit counts crashes for. */
enum class CrashZone { FRONT, DRIVER_SIDE, PASSENGER_SIDE, REAR, ROLLOVER }

/** The service intervals a cluster keeps a counter for. */
enum class ServiceKind { OIL_CHANGE, INSPECTION }

/**
 * A value a brand can read about the car's past, outside the fault memory. Catalogs list only identifiers they can
 * source; [item] says how well its row is known to fit the car ([DataItem.fit]).
 */
sealed interface HistorySource {
    val ecu: EcuDescriptor
    val item: DataItem

    /** How many crashes in [zone] the airbag unit has counted. */
    data class CrashCount(val zone: CrashZone, override val ecu: EcuDescriptor, override val item: DataItem) : HistorySource

    /** Distance driven since [service] was last reset, in km. */
    data class ServiceDistance(val service: ServiceKind, override val ecu: EcuDescriptor, override val item: DataItem) : HistorySource

    /** Days since [service] was last reset. */
    data class ServiceDays(val service: ServiceKind, override val ecu: EcuDescriptor, override val item: DataItem) : HistorySource
}

/**
 * Port: what a brand knows about reading the car's history. A brand adapter lists only identifiers it can source;
 * the rest is named in [notes], never guessed. The fault snapshots need nothing from the brand: their mileage and
 * date are found by measurement ([FieldIdentifier]).
 */
interface HistoryCatalog {
    fun sources(vehicle: VehicleContext): List<HistorySource>

    /** What this brand cannot read about the car's history (English). */
    fun notes(vehicle: VehicleContext): List<String> = emptyList()
}

/** Why a history value has no number. */
enum class HistoryStatus {
    OK,

    /** The unit did not answer: not fitted, or not reachable. */
    UNIT_ABSENT,

    /** The unit answered but does not know the identifier, or refused it. */
    NOT_SUPPORTED,

    /** The value does not fit what else the car says (a distance since the service above the whole mileage). */
    IMPLAUSIBLE,
}

/** The count of one airbag crash counter. */
data class CrashCountReading(val source: HistorySource.CrashCount, val count: Int?, val status: HistoryStatus) {
    val fit: DataFit get() = source.item.fit
}

/**
 * The last reset of one service interval: the distance and the days since, and from them the mileage
 * ([kmAtReset] = dashboard - distance since) and the day ([dateOfReset] = today - days since) of the reset.
 * [verified] is false when a row behind it is not known to fit the car: such a reset is shown, not used as evidence.
 */
data class ServiceReset(
    val service: ServiceKind,
    val kmSince: Double?,
    val daysSince: Int?,
    val kmAtReset: Double?,
    val dateOfReset: CalendarDate?,
    val status: HistoryStatus,
    val verified: Boolean,
    val module: String,
)

/** One stored occurrence of a fault: a snapshot record, with the mileage and date found in it. */
data class FaultOccurrence(
    val record: Int,
    val km: Double?,
    val date: CalendarDate?,
    val fields: List<SnapshotField>,
    val complete: Boolean = true,
)

/**
 * The stored history of one fault code of one unit. [occurrences] are the unit's snapshot records, in record-number
 * order; most units keep the first and the latest occurrence. [extendedData] is the unit's extended data (fault
 * counters and the like) as it sent it: its layout is the maker's and is not interpreted. [mileageDid] and
 * [dateDid] name the identifiers that were found to hold the mileage and the date.
 */
data class FaultHistory(
    val ecu: EcuDescriptor,
    val dtc: Dtc,
    val dtcNumber: Int,
    val occurrences: List<FaultOccurrence>,
    val extendedData: ByteArray? = null,
    val mileageDid: Int? = null,
    val dateDid: Int? = null,
    /** Why the snapshots could not be read, or could be read only in part. */
    val problem: String? = null,
    /** Bytes of the snapshot answer that could not be split (the length of an identifier is unknown). */
    val unparsed: ByteArray? = null,
) {
    val module: String get() = "${ecu.code} ${ecu.name}"

    /** The occurrences with a mileage, lowest first. */
    val byMileage: List<FaultOccurrence> get() = occurrences.filter { it.km != null }.sortedBy { it.km }
}

/**
 * Everything read about the car's past: the stored history of each fault, the airbag crash counters, the service
 * resets, and what they say together about the mileage.
 */
data class VehicleHistory(
    val faults: List<FaultHistory>,
    val crashes: List<CrashCountReading>,
    val services: List<ServiceReset>,
    /** Fault mileages as event stamps, to be compared with the dashboard by the mileage check. */
    val stamps: List<CounterReading>,
    val timeline: TimelineCheck,
    /** Today, by the phone's clock; null when the clock was not plausible. */
    val today: CalendarDate?,
    val notes: List<String> = emptyList(),
) {
    /** Crashes counted by the airbag unit, all zones; null when no counter gave a number. */
    val totalCrashes: Int? get() = crashes.mapNotNull { it.count }.takeIf { it.isNotEmpty() }?.sum()

    companion object {
        val EMPTY = VehicleHistory(emptyList(), emptyList(), emptyList(), emptyList(), TimelineCheck.EMPTY, null)
    }
}
