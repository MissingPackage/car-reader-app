package io.carreader.core.history

import io.carreader.core.mileage.MileageTolerance

/** What a dated mileage on the timeline comes from. */
sealed interface TimelineEvent {
    /** A snapshot record of fault [code] in [module]. */
    data class Fault(val module: String, val code: String, val record: Int) : TimelineEvent

    /** The last reset of [service], in [module]. */
    data class Service(val module: String, val service: ServiceKind) : TimelineEvent

    /** Today's dashboard mileage. */
    data object Today : TimelineEvent
}

/** A mileage the car recorded on a day. [verified]: the mileage and the date were read in a way known to be right. */
data class TimelinePoint(val date: CalendarDate, val km: Double, val event: TimelineEvent, val verified: Boolean = true)

/** A mileage recorded on a later day that is lower than one recorded on an earlier day: the odometer went back. */
data class KmDecrease(val earlier: TimelinePoint, val later: TimelinePoint) {
    val deltaKm: Double get() = later.km - earlier.km
}

/**
 * The dated mileages of the car, oldest first, and where they go back. [ignored] are points whose date cannot be
 * true (after today, or before the car could have existed): the clock of the unit that stored them was not set.
 */
data class TimelineCheck(
    val points: List<TimelinePoint>,
    val decreases: List<KmDecrease>,
    val ignored: List<TimelinePoint> = emptyList(),
) {
    companion object {
        val EMPTY = TimelineCheck(emptyList(), emptyList())
    }
}

/**
 * Puts the car's dated mileages in date order and finds where the mileage went down: control units store the
 * mileage and the date with a fault, the cluster keeps the day and distance of the last service, and an odometer
 * that was turned back leaves older records with more km than newer ones. This is how a rollback done before the
 * last records shows even when every unit now agrees with the dashboard.
 *
 * Rules: only [TimelinePoint.verified] points can be evidence; a later point is a decrease when it is below an
 * earlier one by more than the [tolerance] (units store the mileage they last received, which may lag); for each
 * later point only the earlier point with the highest mileage is named. Dates come from the car's clock: a point
 * dated after [today] (plus a day) or before [earliest] is not used.
 */
class MileageTimeline(private val tolerance: MileageTolerance = MileageTolerance()) {
    fun check(points: List<TimelinePoint>, today: CalendarDate?, earliest: CalendarDate? = null): TimelineCheck {
        val (usable, ignored) = points.partition { p ->
            (today == null || p.date <= today.plusDays(1)) && (earliest == null || p.date >= earliest)
        }
        val sorted = usable.sortedWith(compareBy<TimelinePoint> { it.date }.thenBy { it.km })
        val decreases = ArrayList<KmDecrease>()
        for ((i, later) in sorted.withIndex()) {
            if (!later.verified) continue
            val highest = sorted.subList(0, i)
                .filter { it.verified && it.date < later.date }
                .maxByOrNull { it.km } ?: continue
            if (later.km < highest.km - tolerance.at(highest.km)) decreases += KmDecrease(highest, later)
        }
        return TimelineCheck(sorted, decreases, ignored)
    }
}
