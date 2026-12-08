package io.carreader.core.mileage

import io.carreader.core.link.CanBus
import kotlin.math.abs
import kotlin.math.max

/** Overall result of a mileage comparison. */
enum class MileageVerdict {
    /**
     * No difference was found between the reference and at least [MileageAnalyzer.MIN_INDEPENDENT_UNITS] other
     * control units that keep their own value. This is the absence of a finding, not a proof: a tampering that
     * also rewrote those units leaves no difference to find.
     */
    CONSISTENT,

    /**
     * Values differ, but not in a way that points at the dashboard: a unit below the dashboard, or a single unit
     * above it (a used replacement unit keeps its donor car's mileage).
     */
    DIFFERENCES,

    /**
     * Two or more control units hold a higher mileage than the dashboard: a typical sign of a rolled-back
     * odometer.
     */
    SUSPICIOUS,

    /**
     * Too few independent values to say anything: no reference, or fewer than
     * [MileageAnalyzer.MIN_INDEPENDENT_UNITS] other control units with a value of their own (copies of the
     * reference do not count).
     */
    NOT_ENOUGH_DATA,
}

/** One observation about a reading, relative to the reference mileage. */
sealed interface MileageFinding {
    val reading: CounterReading

    /** Module total above the dashboard: suspicious. [deltaKm] > 0. */
    data class TotalAboveDashboard(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    /**
     * Module total below the dashboard: not a rollback sign by itself (a replaced or rarely updated unit), but
     * worth knowing. [deltaKm] < 0.
     */
    data class TotalBelowDashboard(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    /** A past event recorded at a mileage above today's dashboard: suspicious. [deltaKm] > 0. */
    data class StampAboveDashboard(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    /** Two dashboard counters of the cluster disagree with each other. */
    data class DashboardsDisagree(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    /** No dashboard value: module totals disagree with the highest total by [deltaKm] (< 0). */
    data class TotalsDisagree(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    /** No dashboard value: a past event recorded above the highest module total. */
    data class StampAboveTotals(override val reading: CounterReading, val deltaKm: Double) : MileageFinding

    val suspicious: Boolean
        get() = this is TotalAboveDashboard || this is StampAboveDashboard || this is StampAboveTotals
}

/** Distance divided by operating time; [hoursSource] says which hour counter was used. */
data class AverageSpeed(val kmh: Double, val distanceKm: Double, val hours: Double, val hoursSource: CounterReading) {
    /** Below this a car has barely moved for its hours: the odometer may have been reduced while the hours were not. */
    val unusuallyLow: Boolean get() = kmh < LOW_AVERAGE_KMH

    companion object {
        const val LOW_AVERAGE_KMH = 12.0
    }
}

data class MileageCheck(
    val readings: List<CounterReading>,
    val verdict: MileageVerdict,
    /** The dashboard mileage, null when the cluster gave none. */
    val dashboardKm: Double?,
    /** The value everything was compared with: the dashboard, else the highest module total. */
    val referenceKm: Double?,
    val toleranceKm: Double,
    val findings: List<MileageFinding>,
    val averageSpeed: AverageSpeed?,
    /** Brand notes on what cannot be read (English text from the catalog). */
    val notes: List<String> = emptyList(),
    /** The reading used as the reference (the dashboard source, else the highest module total). */
    val reference: CounterReading? = null,
    /**
     * How many other control units gave a distance value of their own that was compared with the reference: not
     * the reference's unit, and not copies of the reference ([CounterSource.sharedSignal]).
     */
    val independentUnits: Int = 0,
    /** Readings that only repeat the reference: the same network value returned by several units. */
    val copies: List<CounterReading> = emptyList(),
) {
    fun findingFor(reading: CounterReading): MileageFinding? = findings.firstOrNull { it.reading === reading }
}

/**
 * Tolerance for differences between modules. Units copy the cluster's total at different moments (power-up,
 * every few km, when a fault is stored), so small gaps are normal. The default is deliberately generous: a
 * rollback is usually tens of thousands of km, and a false alarm on a sold car is worse than a missed 1000 km.
 */
data class MileageTolerance(val minimumKm: Double = 100.0, val fraction: Double = 0.01) {
    fun at(referenceKm: Double): Double = max(minimumKm, abs(referenceKm) * fraction)
}

/**
 * Pure comparison of counter readings: no I/O, so every rule is unit-tested. The rules:
 * - dashboard present: a module total or an event stamp above it (beyond the tolerance) is a suspicious
 *   finding, a module total below it a plain one;
 * - the verdict is SUSPICIOUS only when suspicious findings come from two or more control units; one unit
 *   alone (possibly a used replacement) or plain findings give DIFFERENCES;
 * - no dashboard: totals are compared with the highest total, stamps above every total are suspicious;
 * - what counts as a witness is a control unit with a value of its own, not a reading: several values from one
 *   unit are one witness, and so are the copies of one network value returned by several units
 *   ([CounterSource.sharedSignal]) when they agree with the reference. With no finding, the verdict is CONSISTENT
 *   only when at least [MIN_INDEPENDENT_UNITS] such units were compared; otherwise NOT_ENOUGH_DATA;
 * - average speed = reference distance / the first operating-time counter that has a value.
 */
class MileageAnalyzer(private val tolerance: MileageTolerance = MileageTolerance()) {

    /**
     * The physical unit behind a reading: its CAN response id when known, so the engine's own UDS counters and its
     * OBD-II PID A6 answer ("OBD-II (7E8)") count as one unit, not two independent witnesses. A unit the brand
     * reaches on other ids than its OBD-II ones says which OBD-II id is its own ([EcuDescriptor.obdResponseId]).
     */
    fun unitKey(reading: CounterReading): String {
        reading.source.ecu?.obdResponseId?.let { return it.toString(16).uppercase() }
        val address = reading.source.ecu?.address
        val id = address?.responseId
        if (address != null && id != null) {
            // Two units can share a response id on different buses, or sit behind one id with extended addressing.
            val bus = if (address.bus == CanBus.HS_CAN) "" else "@${address.bus.name}"
            val sub = address.extendedAddress?.let { "/${it.target.toString(16).uppercase()}" } ?: ""
            return id.toString(16).uppercase() + sub + bus
        }
        return OBD_ID.find(reading.module)?.groupValues?.get(1)?.uppercase() ?: reading.module
    }

    fun analyze(readings: List<CounterReading>, notes: List<String> = emptyList()): MileageCheck {
        val ok = readings.filter { it.status == ReadingStatus.OK }
        val distances = ok.filter { it.source.kind == CounterKind.DISTANCE }
        val dashboards = distances.filter { it.source.role == CounterRole.DASHBOARD }
        val totals = distances.filter { it.source.role == CounterRole.TOTAL }
        val stamps = distances.filter { it.source.role == CounterRole.EVENT_STAMP }

        val dashboardReading = dashboards.firstOrNull()
        val dashboard = dashboardReading?.value
        val referenceReading = dashboardReading ?: totals.maxByOrNull { it.value!! }
        val reference = referenceReading?.value
        val tol = tolerance.at(reference ?: 0.0)
        val findings = ArrayList<MileageFinding>()

        if (dashboard != null) {
            for (d in dashboards.drop(1)) {
                val delta = d.value!! - dashboard
                if (abs(delta) > tol) findings += MileageFinding.DashboardsDisagree(d, delta)
            }
            for (t in totals) {
                val delta = t.value!! - dashboard
                if (delta > tol) findings += MileageFinding.TotalAboveDashboard(t, delta)
                else if (delta < -tol) findings += MileageFinding.TotalBelowDashboard(t, delta)
            }
            for (s in stamps) {
                val delta = s.value!! - dashboard
                if (delta > tol) findings += MileageFinding.StampAboveDashboard(s, delta)
            }
        } else if (reference != null) {
            for (t in totals) {
                val delta = t.value!! - reference
                if (delta < -tol) findings += MileageFinding.TotalsDisagree(t, delta)
            }
            for (s in stamps) {
                val delta = s.value!! - reference
                if (delta > tol) findings += MileageFinding.StampAboveTotals(s, delta)
            }
        }

        // A reading of a shared network value that agrees with the reference only repeats it.
        val copies = if (referenceReading == null) emptyList() else distances.filter {
            it !== referenceReading && it.source.sharedSignal != null && abs(it.value!! - reference!!) <= tol
        }
        val referenceUnit = referenceReading?.let(::unitKey)
        val independentUnits = distances
            .filter { it !== referenceReading && it !in copies }
            .map(::unitKey).filter { it != referenceUnit }.toSet()
        val suspiciousUnits = findings.filter { it.suspicious }.map { unitKey(it.reading) }.toSet()
        val verdict = when {
            suspiciousUnits.size >= 2 -> MileageVerdict.SUSPICIOUS
            findings.isNotEmpty() -> MileageVerdict.DIFFERENCES
            reference == null || independentUnits.size < MIN_INDEPENDENT_UNITS -> MileageVerdict.NOT_ENOUGH_DATA
            else -> MileageVerdict.CONSISTENT
        }

        val hours = ok.firstOrNull { it.source.kind == CounterKind.OPERATING_TIME && it.value!! > 0.0 }
        val average = if (reference != null && reference > 0.0 && hours != null) {
            AverageSpeed(reference / hours.value!!, reference, hours.value, hours)
        } else null

        return MileageCheck(
            readings, verdict, dashboard, reference, tol, findings, average, notes,
            reference = referenceReading, independentUnits = independentUnits.size, copies = copies,
        )
    }

    companion object {
        /**
         * Other control units, each with a value of its own, that must have been compared with the reference
         * before "no differences found" is said. One unit alone is too little: it may be the engine unit answering
         * twice, or a unit that takes its value from the reference.
         */
        const val MIN_INDEPENDENT_UNITS = 2

        private val OBD_ID = Regex("""\(([0-9A-Fa-f]+)\)""")
    }
}
