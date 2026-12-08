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
     * odometer. Only said when the dashboard itself was read, and only from values whose decoding is known to be
     * right for this car ([MileageAnalyzer.confirmed]).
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

/** Why a check says less than its readings seem to show; the UI explains each next to the verdict. */
enum class VerdictLimit {
    /**
     * Two or more units disagree with the highest total, but the instrument cluster gave no value: there is
     * nothing a rollback could be measured against, so the verdict stops at [MileageVerdict.DIFFERENCES].
     */
    NO_DASHBOARD,

    /**
     * Values read through table rows that are not verified for this car, and that no verified value of the car
     * bears out, were shown but not counted; counting them would have given another verdict.
     */
    UNVERIFIED_ROWS,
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
     * How many other witnesses gave a running total of their own that was compared with the reference: not the
     * reference's unit, not copies of the reference ([CounterSource.sharedSignal]), not event stamps (a stamp
     * below today's mileage confirms nothing) and not values whose decoding is unconfirmed
     * ([MileageAnalyzer.confirmed]).
     */
    val independentUnits: Int = 0,
    /** Readings that only repeat the reference: the same network value returned by several units. */
    val copies: List<CounterReading> = emptyList(),
    /** What kept the verdict below what the readings seem to show. */
    val limits: Set<VerdictLimit> = emptySet(),
    /** Distance readings shown but not counted: their decoding is not confirmed ([MileageAnalyzer.confirmed]). */
    val unconfirmed: List<CounterReading> = emptyList(),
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
 * - no dashboard: totals are compared with the highest total and stamps above every total are marked, but the
 *   verdict stops at DIFFERENCES ([VerdictLimit.NO_DASHBOARD]): "higher than the dashboard" cannot be said of a
 *   value that was never read;
 * - what counts as a witness is a control unit with a running total of its own, not a reading: several values
 *   from one unit are one witness, and the readings of one network value returned by several units
 *   ([CounterSource.sharedSignal]) that agree with the reference are no witness when the reference is that value
 *   (or the dashboard it comes from), and one witness together otherwise. An event stamp below today's mileage is
 *   no witness either. With no finding, the verdict is CONSISTENT only when at least [MIN_INDEPENDENT_UNITS]
 *   witnesses were compared; otherwise NOT_ENOUGH_DATA;
 * - a value read through a table row that is not known to describe this car
 *   ([io.carreader.core.brand.DataFit.verified]) counts only when the car itself bears the row out: its value
 *   equals, within the tolerance, a value read through a verified row ([confirmed]). Any other is compared and
 *   shown, but neither makes a verdict SUSPICIOUS or CONSISTENT nor serves as the reference of one
 *   ([VerdictLimit.UNVERIFIED_ROWS]);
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

    /**
     * The distance readings of [readings] whose decoding is known to be right for this car: those read through a
     * verified table row or a standard PID, and those whose value equals one of them within the tolerance. A wrong
     * layout or scaling does not land on the value another, verified identifier gives, so the agreement is the
     * car's own check of the row. Two unverified rows that only agree with each other prove nothing (the same
     * wrong unit moves both the same way) and are not confirmed.
     */
    fun confirmed(readings: List<CounterReading>): Set<CounterReading> {
        val distances = readings.filter { it.status == ReadingStatus.OK && it.source.kind == CounterKind.DISTANCE }
        val verified = distances.filter { it.source.fit.verified }
        return distances.filterTo(LinkedHashSet()) { r ->
            r.source.fit.verified || verified.any { abs(it.value!! - r.value!!) <= tolerance.at(max(it.value, r.value)) }
        }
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

        // A reading of a shared network value that agrees with the reference repeats that value. It repeats the
        // reference itself when the reference is the dashboard (where the network value comes from) or another
        // reading of the same value; next to a reference of another origin the readings are one witness together.
        fun agrees(r: CounterReading) = reference != null && abs(r.value!! - reference) <= tol
        val copies = if (referenceReading == null) emptyList() else distances.filter {
            val signal = it.source.sharedSignal
            it !== referenceReading && signal != null && agrees(it) &&
                (referenceReading.source.role == CounterRole.DASHBOARD || referenceReading.source.sharedSignal == signal)
        }
        fun witnessKey(r: CounterReading): String {
            val signal = r.source.sharedSignal
            return if (signal != null && agrees(r)) "signal:$signal" else unitKey(r)
        }
        val referenceUnit = referenceReading?.let(::unitKey)
        val runningTotals = (dashboards + totals).filter { it !== referenceReading && it !in copies }

        fun judge(counts: (CounterReading) -> Boolean): Pair<MileageVerdict, Int> {
            val witnesses = runningTotals.filter(counts).filter { unitKey(it) != referenceUnit }.map(::witnessKey).toSet()
            val suspiciousUnits = findings.filter { it.suspicious && counts(it.reading) }.map { unitKey(it.reading) }.toSet()
            val referenceCounts = referenceReading != null && counts(referenceReading)
            val verdict = when {
                dashboardReading != null && referenceCounts && suspiciousUnits.size >= 2 -> MileageVerdict.SUSPICIOUS
                findings.isNotEmpty() -> MileageVerdict.DIFFERENCES
                !referenceCounts || witnesses.size < MIN_INDEPENDENT_UNITS -> MileageVerdict.NOT_ENOUGH_DATA
                else -> MileageVerdict.CONSISTENT
            }
            return verdict to witnesses.size
        }
        val confirmed = confirmed(ok)
        val (verdict, independentUnits) = judge { it in confirmed }
        val limits = buildSet {
            val units = findings.filter { it.suspicious }.map { unitKey(it.reading) }.toSet()
            if (dashboardReading == null && units.size >= 2) add(VerdictLimit.NO_DASHBOARD)
            if (judge { true }.first != verdict) add(VerdictLimit.UNVERIFIED_ROWS)
        }

        val hours = ok.firstOrNull { it.source.kind == CounterKind.OPERATING_TIME && it.value!! > 0.0 }
        val average = if (reference != null && reference > 0.0 && hours != null) {
            AverageSpeed(reference / hours.value!!, reference, hours.value, hours)
        } else null

        return MileageCheck(
            readings, verdict, dashboard, reference, tol, findings, average, notes,
            reference = referenceReading, independentUnits = independentUnits, copies = copies, limits = limits,
            unconfirmed = distances.filter { it !in confirmed },
        )
    }

    companion object {
        /**
         * Other witnesses, each with a running total of its own, that must have been compared with the reference
         * before "no differences found" is said. One unit alone is too little: it may be the engine unit answering
         * twice, or a unit that takes its value from the reference.
         */
        const val MIN_INDEPENDENT_UNITS = 2

        private val OBD_ID = Regex("""\(([0-9A-Fa-f]+)\)""")
    }
}
