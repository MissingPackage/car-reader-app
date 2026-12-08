package io.carreader.core.mileage

import io.carreader.core.brand.DataFit
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.ScaledDataItem
import io.carreader.core.brand.SignalFormat
import io.carreader.core.link.EcuAddress
import io.carreader.core.obd2.LiveValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MileageAnalyzerTest {
    private class Item(override val unit: String, override val fit: DataFit = DataFit.MATCHED) : DataItem {
        override val key = "k"
        override val name = "n"
        override val did = 0x1234
        override fun decode(data: ByteArray): LiveValue = error("unused")
    }

    private val units = mutableMapOf<String, EcuDescriptor>()

    /** Each id is its own control unit unless [unit] names a shared one. */
    private fun ecuFor(id: String) = units.getOrPut(id) {
        EcuDescriptor(id, id, EcuAddress(0x700 + units.size, 0x760 + units.size))
    }

    private fun source(
        role: CounterRole, id: String = role.name, unit: String = "km", ceiling: Double? = null, ecuId: String = id, shared: String? = null,
        fit: DataFit = DataFit.MATCHED,
    ) = CounterSource(
        id = id,
        kind = if (role == CounterRole.OPERATING_TIME) CounterKind.OPERATING_TIME else CounterKind.DISTANCE,
        role = role,
        label = id,
        origin = CounterOrigin.BrandData(ecuFor(ecuId), Item(unit, fit)),
        provenance = "test",
        ceiling = ceiling,
        sharedSignal = shared,
    )

    private fun ok(role: CounterRole, value: Double, id: String = role.name, ecuId: String = id, shared: String? = null, fit: DataFit = DataFit.MATCHED) =
        CounterReading(source(role, id, ecuId = ecuId, shared = shared, fit = fit), "m", value, ReadingStatus.OK)
    private fun missing(role: CounterRole, status: ReadingStatus) = CounterReading(source(role), "m", null, status)

    private val analyzer = MileageAnalyzer()

    @Test
    fun agreeingValuesAreConsistent() {
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 87_412.0),
                ok(CounterRole.TOTAL, 87_409.0, "engine"),
                ok(CounterRole.TOTAL, 87_412.1, "gearbox"),
                ok(CounterRole.EVENT_STAMP, 61_240.0),
                ok(CounterRole.OPERATING_TIME, 2_050.0),
            ),
        )
        assertEquals(MileageVerdict.CONSISTENT, check.verdict)
        assertEquals(87_412.0, check.dashboardKm)
        assertTrue(check.findings.isEmpty())
        assertEquals(874.12, check.toleranceKm, 1e-9)
        val avg = assertNotNull(check.averageSpeed)
        assertEquals(87_412.0 / 2_050.0, avg.kmh, 1e-9)
        assertTrue(!avg.unusuallyLow)
    }

    @Test
    fun twoUnitsAboveDashboardAreSuspicious() {
        val check = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 87_410.0, "gearbox")),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, check.verdict)
        val f = check.findings.first() as MileageFinding.TotalAboveDashboard
        assertEquals(60_000.0, f.deltaKm, 1e-9)
    }

    @Test
    fun oneUnitAboveDashboardIsOnlyADifference() {
        // A used replacement gearbox keeps its donor car's mileage: one witness is not enough.
        val check = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0)))
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertTrue(check.findings.single().suspicious)
        // Two counters of the same unit are still one witness.
        val sameUnit = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "odo", "engine"), ok(CounterRole.EVENT_STAMP, 61_000.0, "chain", "engine")),
        )
        assertEquals(MileageVerdict.DIFFERENCES, sameUnit.verdict)
    }

    @Test
    fun stampAboveDashboardIsSuspiciousEvenWhenTotalsAgree() {
        // A tamper that rewrote every running total but forgot an event stamp.
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 27_410.0),
                ok(CounterRole.EVENT_STAMP, 85_512.0, "tpms"), ok(CounterRole.EVENT_STAMP, 61_240.0, "chain"),
            ),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, check.verdict)
        assertTrue(check.findings.all { it is MileageFinding.StampAboveDashboard })
    }

    @Test
    fun moduleBelowDashboardIsReportedButNotSuspicious() {
        val check = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 150_000.0), ok(CounterRole.TOTAL, 40_000.0)))
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertTrue(check.findings.single() is MileageFinding.TotalBelowDashboard)
    }

    @Test
    fun smallDifferencesStayWithinTolerance() {
        // 100 km minimum below 10 000 km; 1 % above.
        val low = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 5_000.0), ok(CounterRole.TOTAL, 5_099.0, "a"), ok(CounterRole.TOTAL, 5_000.0, "b")))
        assertEquals(MileageVerdict.CONSISTENT, low.verdict)
        val lowOver = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 5_000.0), ok(CounterRole.TOTAL, 5_101.0, "a"), ok(CounterRole.TOTAL, 5_000.0, "b")))
        assertEquals(MileageVerdict.DIFFERENCES, lowOver.verdict)
        val high = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 200_000.0), ok(CounterRole.TOTAL, 201_999.0, "a"), ok(CounterRole.TOTAL, 200_000.0, "b")))
        assertEquals(MileageVerdict.CONSISTENT, high.verdict)
    }

    @Test
    fun noDifferenceNeedsTwoOtherUnitsWithTheirOwnValue() {
        // One other unit agreeing is not enough to say "no differences found".
        val one = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 90_000.0), ok(CounterRole.TOTAL, 90_000.0, "engine")))
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, one.verdict)
        assertEquals(1, one.independentUnits)
        // Three values from the same unit are still one unit.
        val sameUnit = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 90_000.0),
                ok(CounterRole.TOTAL, 90_000.0, "pcm.a", ecuId = "pcm"),
                ok(CounterRole.TOTAL, 90_001.0, "pcm.b", ecuId = "pcm"),
                ok(CounterRole.EVENT_STAMP, 70_000.0, "pcm.c", ecuId = "pcm"),
            ),
        )
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, sameUnit.verdict)
        assertEquals(1, sameUnit.independentUnits)
        // A second value of the reference's own unit does not count either.
        val cluster = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 90_000.0, "cluster.a", ecuId = "cluster"),
                ok(CounterRole.DASHBOARD, 90_000.0, "cluster.b", ecuId = "cluster"),
                ok(CounterRole.TOTAL, 90_000.0, "engine"),
            ),
        )
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, cluster.verdict)
        assertEquals(1, cluster.independentUnits)
        // A past event recorded below today's mileage says nothing about today's mileage: it is not a second unit.
        val stamp = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 90_000.0), ok(CounterRole.TOTAL, 90_000.0, "engine"), ok(CounterRole.EVENT_STAMP, 60_000.0, "brakes")),
        )
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, stamp.verdict)
        assertEquals(1, stamp.independentUnits)
        val two = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 90_000.0), ok(CounterRole.TOTAL, 90_000.0, "engine"), ok(CounterRole.TOTAL, 90_010.0, "gearbox")),
        )
        assertEquals(MileageVerdict.CONSISTENT, two.verdict)
        assertEquals(2, two.independentUnits)
        assertEquals("DASHBOARD", two.reference?.source?.id)
        assertTrue(two.limits.isEmpty())
    }

    @Test
    fun valuesReadThroughUnverifiedRowsCountOnlyWhenTheCarBearsThemOut() {
        val doubt = DataFit.YEAR_UNKNOWN
        // Two units above the dashboard, both read with rows nobody verified for this car, agreeing only with each
        // other: the same wrong unit (miles read as km) gives exactly this picture. A difference, not an accusation.
        val above = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.0),
                ok(CounterRole.TOTAL, 87_412.0, "engine", fit = doubt), ok(CounterRole.TOTAL, 87_410.0, "gearbox", fit = doubt),
            ),
        )
        assertEquals(MileageVerdict.DIFFERENCES, above.verdict)
        assertEquals(2, above.findings.size, "the rows are still marked")
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), above.limits)
        // The gearbox row is unverified, but it gives the value the verified engine row gives: the car bears it out.
        val borneOut = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 87_410.0, "gearbox", fit = doubt)),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, borneOut.verdict)
        assertTrue(borneOut.limits.isEmpty())
        // An unverified value that stands alone is one more reason to look, not a second witness.
        val alone = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 140_000.0, "gearbox", fit = doubt)),
        )
        assertEquals(MileageVerdict.DIFFERENCES, alone.verdict)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), alone.limits)
        // Agreement with a verified dashboard bears unverified rows out too.
        val agree = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 90_000.0), ok(CounterRole.TOTAL, 90_000.0, "engine", fit = doubt), ok(CounterRole.TOTAL, 90_010.0, "gearbox", fit = doubt)),
        )
        assertEquals(MileageVerdict.CONSISTENT, agree.verdict)
        assertEquals(2, agree.independentUnits)
        // Nothing verified anywhere: the values agree, but with rows nobody checked for this car there is no anchor.
        val noAnchor = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 90_000.0, fit = doubt),
                ok(CounterRole.TOTAL, 90_000.0, "engine", fit = doubt), ok(CounterRole.TOTAL, 90_010.0, "gearbox", fit = doubt),
            ),
        )
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, noAnchor.verdict)
        assertEquals(0, noAnchor.independentUnits)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), noAnchor.limits)
        // A dashboard value read through an unverified row that nothing bears out is no reference for a verdict.
        val dashboard = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 27_412.0, fit = doubt), ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 87_410.0, "gearbox")),
        )
        assertEquals(MileageVerdict.DIFFERENCES, dashboard.verdict)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), dashboard.limits)
        // The same dashboard row next to a verified second cluster value that agrees with it is borne out.
        val clusterTwice = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.4, "cluster.hr", ecuId = "cluster", fit = doubt), ok(CounterRole.DASHBOARD, 27_412.0, "cluster.b", ecuId = "cluster"),
                ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 87_410.0, "gearbox"),
            ),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, clusterTwice.verdict)
        // Verified rows only: nothing was held back.
        assertTrue(analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "engine"))).limits.isEmpty())
    }

    @Test
    fun aNetworkValueNextToAUnitsOwnCountIsOneWitnessTogether() {
        // No dashboard. The engine keeps its own count; four units return the cluster's total as they receive it.
        val copies = listOf("e", "t", "b", "h").map { ok(CounterRole.TOTAL, 120_000.0, "$it.0103", ecuId = it, shared = "cluster") }
        val own = ok(CounterRole.TOTAL, 120_050.0, "engine.own", ecuId = "engine")
        val check = analyzer.analyze(copies + own)
        assertEquals(own, check.reference)
        assertTrue(check.copies.isEmpty(), "they repeat the cluster, not the engine's own count")
        assertEquals(1, check.independentUnits, "four readings of one network value are one witness")
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
        // With a second unit that counts for itself there are two.
        val two = analyzer.analyze(copies + own + ok(CounterRole.TOTAL, 120_020.0, "hybrid.own", ecuId = "hybrid"))
        assertEquals(2, two.independentUnits)
        assertEquals(MileageVerdict.CONSISTENT, two.verdict)
    }

    @Test
    fun aUnitReadOnItsBrandIdsAndAsObdResponderIsOneWitness() {
        // PSA: the engine answers its own total on 688 and the OBD-II odometer on 7E8. One unit, read twice.
        val engine = EcuDescriptor("6A8", "Engine", EcuAddress(0x6A8, 0x688), obdResponseId = 0x7E8)
        val own = CounterSource("engine.total", CounterKind.DISTANCE, CounterRole.TOTAL, "Engine total", CounterOrigin.BrandData(engine, Item("km")), "test")
        val readings = listOf(
            CounterReading(own, "Engine", 90_000.0, ReadingStatus.OK),
            CounterReading(StandardCounters.odometer, "OBD-II (7E8)", 90_000.0, ReadingStatus.OK),
            ok(CounterRole.TOTAL, 90_000.0, "gearbox"),
        )
        val check = analyzer.analyze(readings)
        assertEquals(analyzer.unitKey(readings[0]), analyzer.unitKey(readings[1]))
        assertEquals(1, check.independentUnits, "engine and its OBD-II answer are one unit; only the gearbox is another")
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
    }

    @Test
    fun copiesOfOneNetworkValueAreOneWitness() {
        // Five units return the same network odometer: after a rollback they all follow the cluster.
        val copies = listOf("pcm", "tcm", "abs", "pscm", "radar").map { ok(CounterRole.TOTAL, 110_000.0, "$it.DD01", ecuId = it, shared = "net") }
        val onlyCopies = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 110_000.0, "cluster")) + copies)
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, onlyCopies.verdict, "five copies are not five confirmations")
        assertEquals(0, onlyCopies.independentUnits)
        assertEquals(5, onlyCopies.copies.size)
        // The same without a dashboard: the copies agree with each other, which proves nothing.
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, analyzer.analyze(copies).verdict)

        // A unit that keeps its own count above the dashboard is a difference; the copies do not outvote it.
        val own = ok(CounterRole.TOTAL, 150_000.0, "pcm.F4A6", ecuId = "pcm")
        val rolledBack = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 110_000.0, "cluster")) + copies + own)
        assertEquals(MileageVerdict.DIFFERENCES, rolledBack.verdict)
        assertTrue(rolledBack.findings.single() is MileageFinding.TotalAboveDashboard)

        // Two units return the network value above the dashboard, and the same one: it is still one value (the
        // unit that sends it on the network, a replaced cluster next to it), so one source and a difference.
        val stale = copies.take(3) + listOf(
            ok(CounterRole.TOTAL, 150_000.0, "abs.DD01", ecuId = "abs2", shared = "net"),
            ok(CounterRole.TOTAL, 150_020.0, "pscm.DD01", ecuId = "pscm2", shared = "net"),
        )
        val check = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 110_000.0, "cluster")) + stale)
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertEquals(1, check.suspiciousUnits)
        assertEquals(3, check.copies.size)
        // With a unit that counts for itself above the dashboard as well, there are two sources.
        val withOwn = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 110_000.0, "cluster")) + stale + ok(CounterRole.TOTAL, 150_010.0, "gearbox.own", ecuId = "gearbox"))
        assertEquals(MileageVerdict.SUSPICIOUS, withOwn.verdict)
        assertEquals(2, withOwn.suspiciousUnits)
        // "Copies" that differ from each other are stored values after all: one source per value.
        val apart = copies.take(3) + listOf(
            ok(CounterRole.TOTAL, 150_000.0, "abs.DD01", ecuId = "abs2", shared = "net"),
            ok(CounterRole.TOTAL, 190_000.0, "pscm.DD01", ecuId = "pscm2", shared = "net"),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 110_000.0, "cluster")) + apart).verdict)
    }

    @Test
    fun aUnitsOwnCountAndItsCopyOfANetworkValueAreOneSource() {
        // No dashboard. The gearbox is the reference; the engine returns the network value and, as OBD-II
        // responder 7E8, its odometer PID. Nothing says the first is not the second: one unit, one witness.
        val engine = EcuDescriptor("6A8", "Engine", EcuAddress(0x6A8, 0x688), obdResponseId = 0x7E8)
        val network = CounterSource("engine.D49C", CounterKind.DISTANCE, CounterRole.TOTAL, "Total", CounterOrigin.BrandData(engine, Item("km")), "test", sharedSignal = "net")
        val readings = listOf(
            CounterReading(network, "Engine", 120_000.0, ReadingStatus.OK),
            CounterReading(StandardCounters.odometer, "OBD-II (7E8)", 120_000.4, ReadingStatus.OK),
            ok(CounterRole.TOTAL, 120_001.0, "gearbox"),
        )
        val check = analyzer.analyze(readings)
        assertEquals("gearbox", check.reference?.source?.id)
        assertEquals(1, check.independentUnits)
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
        // The same whichever value happens to be the highest.
        val other = analyzer.analyze(readings.dropLast(1) + ok(CounterRole.TOTAL, 119_999.0, "gearbox2"))
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, other.verdict)
    }

    private fun scaled(role: CounterRole, id: String, did: Int, format: SignalFormat, value: Double, ecuId: String = id, fit: DataFit = DataFit.YEAR_UNVERIFIED) = CounterReading(
        CounterSource(id, CounterKind.DISTANCE, role, id, CounterOrigin.BrandData(ecuFor(ecuId), ScaledDataItem(id, id, did, format, fit = fit)), "test"),
        "m", value, ReadingStatus.OK,
    )

    @Test
    fun twoUnverifiedRowsOfDifferentShapeBearEachOtherOut() {
        // A cluster whose two totals are both unverified for the model year: 24 bits of km and 32 bits of metres.
        // Two wrong decodings of different shapes do not meet, so the pair is a dashboard value to rely on.
        val km24 = SignalFormat(bitLength = 24, unit = "kilometers")
        val m32 = SignalFormat(bitLength = 32, div = 1000.0, unit = "kilometers")
        val cluster = listOf(
            scaled(CounterRole.DASHBOARD, "cluster.hr", 0x22B8, m32, 27_412.38, ecuId = "cluster"),
            scaled(CounterRole.DASHBOARD, "cluster.odo", 0x2203, km24, 27_412.0, ecuId = "cluster"),
        )
        val rolledBack = analyzer.analyze(cluster + ok(CounterRole.TOTAL, 87_409.0, "engine") + ok(CounterRole.TOTAL, 87_412.0, "gearbox"))
        assertEquals(MileageVerdict.SUSPICIOUS, rolledBack.verdict)
        assertTrue(rolledBack.unconfirmed.isEmpty() && rolledBack.limits.isEmpty())
        // One such row alone is not a dashboard value to accuse with.
        val single = analyzer.analyze(cluster.take(1) + ok(CounterRole.TOTAL, 87_409.0, "engine") + ok(CounterRole.TOTAL, 87_412.0, "gearbox"))
        assertEquals(MileageVerdict.DIFFERENCES, single.verdict)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), single.limits)
        // Same shape, or the same identifier on two units: agreement between them proves nothing.
        val sameShape = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.0),
                scaled(CounterRole.TOTAL, "engine.a", 0x295A, km24, 87_409.0), scaled(CounterRole.TOTAL, "gearbox.a", 0x3841, km24, 87_412.0),
            ),
        )
        assertEquals(MileageVerdict.DIFFERENCES, sameShape.verdict)
        assertEquals(2, sameShape.unconfirmed.size)
        val sameId = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.0),
                scaled(CounterRole.TOTAL, "pcm.DD01", 0xDD01, km24, 87_409.0), scaled(CounterRole.TOTAL, "tcm.DD01", 0xDD01, m32, 87_412.0),
            ),
        )
        assertEquals(MileageVerdict.DIFFERENCES, sameId.verdict)
    }

    @Test
    fun theReferenceIsAConfirmedValueWhereThereIsOne() {
        val doubt = DataFit.SINGLE_MODEL
        // No dashboard: a mis-decoded total far above three good ones is not the measure of them.
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.TOTAL, 90_000.0, "a"), ok(CounterRole.TOTAL, 90_010.0, "b"), ok(CounterRole.TOTAL, 89_990.0, "c"),
                ok(CounterRole.TOTAL, 300_000.0, "odd", fit = doubt),
            ),
        )
        assertEquals("b", check.reference?.source?.id)
        val finding = check.findings.single() as MileageFinding.TotalsDisagree
        assertEquals("odd", finding.reading.source.id)
        assertTrue(finding.deltaKm > 0)
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), check.limits, "the only difference is on a value that is not counted")
        // With a dashboard: the cluster's verified value is the reference, not an unverified one listed first.
        val cluster = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 12_345.0, "cluster.hr", ecuId = "cluster", fit = doubt), ok(CounterRole.DASHBOARD, 90_000.0, "cluster.b", ecuId = "cluster"),
                ok(CounterRole.TOTAL, 90_000.0, "engine"), ok(CounterRole.TOTAL, 90_010.0, "gearbox"),
            ),
        )
        assertEquals("cluster.b", cluster.reference?.source?.id)
        assertEquals(90_000.0, cluster.dashboardKm)
        assertTrue(cluster.findings.single() is MileageFinding.DashboardsDisagree)
        assertEquals(setOf(VerdictLimit.UNVERIFIED_ROWS), cluster.limits)
    }

    @Test
    fun aValueIsNotConfirmedByTheReferenceItAccuses() {
        // 1 % of 200 000 km is 2000 km: both rows are findings, and neither is "equal" to the dashboard.
        val doubt = DataFit.YEAR_UNKNOWN
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 200_000.0),
                ok(CounterRole.TOTAL, 202_010.0, "engine", fit = doubt), ok(CounterRole.TOTAL, 202_015.0, "gearbox", fit = doubt),
            ),
        )
        assertEquals(2, check.findings.size)
        assertEquals(2, check.unconfirmed.size)
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
    }

    @Test
    fun aVerdictThatStandsOnConfirmedValuesCarriesNoRemark() {
        val doubt = DataFit.YEAR_UNVERIFIED
        // Two verified units above the dashboard; an unverified stamp above it as well changes nothing.
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.TOTAL, 87_412.0, "engine"), ok(CounterRole.TOTAL, 87_410.0, "gearbox"),
                ok(CounterRole.EVENT_STAMP, 61_000.0, "chain", fit = doubt),
            ),
        )
        assertEquals(MileageVerdict.SUSPICIOUS, check.verdict)
        assertEquals(1, check.unconfirmed.size)
        assertTrue(check.limits.isEmpty())
        // One verified unit below the dashboard and an unverified value above it: the difference stands on a
        // confirmed value, and counting the other would not change the verdict.
        val mixed = analyzer.analyze(
            listOf(ok(CounterRole.DASHBOARD, 90_000.0), ok(CounterRole.TOTAL, 40_000.0, "engine"), ok(CounterRole.TOTAL, 140_000.0, "gearbox", fit = doubt)),
        )
        assertEquals(MileageVerdict.DIFFERENCES, mixed.verdict)
        assertTrue(mixed.limits.isEmpty())
    }

    @Test
    fun aVerifiedEventStampDoesNotBearARowOut() {
        val doubt = DataFit.YEAR_UNKNOWN
        val check = analyzer.analyze(
            listOf(
                ok(CounterRole.DASHBOARD, 90_000.0, fit = doubt), ok(CounterRole.EVENT_STAMP, 89_950.0, "tpms"),
                ok(CounterRole.TOTAL, 90_000.0, "engine", fit = doubt), ok(CounterRole.TOTAL, 90_010.0, "gearbox", fit = doubt),
            ),
        )
        assertEquals(3, check.unconfirmed.size)
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
    }

    @Test
    fun theAverageSpeedWarningNeedsNumbersToRelyOn() {
        val low = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.OPERATING_TIME, 2_310.0)))
        assertTrue(assertNotNull(low.averageSpeed).reliable)
        val doubtfulHours = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.OPERATING_TIME, 2_310.0, fit = DataFit.YEAR_UNVERIFIED)))
        assertTrue(!assertNotNull(doubtfulHours.averageSpeed).reliable)
        val doubtfulDistance = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0, fit = DataFit.YEAR_UNVERIFIED), ok(CounterRole.OPERATING_TIME, 2_310.0)))
        assertTrue(!assertNotNull(doubtfulDistance.averageSpeed).reliable)
    }

    @Test
    fun theOdometerPidWithEveryBitSetIsNotAReading() {
        // Through the decoder, not a hand-made value: A6 FF FF FF FF.
        val value = io.carreader.core.obd2.StandardPids.odometer.decode(byteArrayOf(-1, -1, -1, -1))
        assertEquals(ReadingStatus.OUT_OF_RANGE, CounterReader.normalize(StandardCounters.odometer, "m", value).status)
        val runTime = io.carreader.core.obd2.StandardPids.engineRunTimeTotal
        val bytes = ByteArray(13).also { for (i in 1..4) it[i] = -1 }
        assertEquals(ReadingStatus.OUT_OF_RANGE, CounterReader.normalize(StandardCounters.engineRunTime, "m", runTime.decode(bytes)).status)
    }

    @Test
    fun unitsAreToldApartByBusAndExtendedAddress() {
        fun reading(id: String, address: EcuAddress) = CounterReading(
            CounterSource(id, CounterKind.DISTANCE, CounterRole.TOTAL, id, CounterOrigin.BrandData(EcuDescriptor(id, id, address), Item("km")), "t"),
            "m", 1.0, ReadingStatus.OK,
        )
        val keys = listOf(
            reading("a", EcuAddress(0x750, 0x758)),
            reading("b", EcuAddress(0x750, 0x758, extendedAddress = io.carreader.core.link.CanExtendedAddress(0x2A, 0x2A))),
            reading("c", EcuAddress(0x750, 0x758, extendedAddress = io.carreader.core.link.CanExtendedAddress(0x40, 0x40))),
            reading("d", EcuAddress(0x750, 0x758, bus = io.carreader.core.link.CanBus.SECOND_CAN)),
        ).map(analyzer::unitKey)
        assertEquals(4, keys.toSet().size, "keys: $keys")
        assertEquals(analyzer.unitKey(reading("e", EcuAddress(0x7E0, 0x7E8))), analyzer.unitKey(CounterReading(StandardCounters.odometer, "OBD-II (7E8)", 1.0, ReadingStatus.OK)))
    }

    @Test
    fun withoutDashboardTotalsAreComparedWithEachOther() {
        val check = analyzer.analyze(
            listOf(
                missing(CounterRole.DASHBOARD, ReadingStatus.MODULE_ABSENT),
                ok(CounterRole.TOTAL, 87_412.0, "a"),
                ok(CounterRole.TOTAL, 40_000.0, "b"),
                ok(CounterRole.EVENT_STAMP, 95_000.0, "s1"),
                ok(CounterRole.EVENT_STAMP, 96_000.0, "s2"),
            ),
        )
        assertNull(check.dashboardKm)
        assertEquals(87_412.0, check.referenceKm)
        // Two stamps above every total are marked, but "higher than the dashboard" cannot be said of a dashboard
        // that was not read: the verdict stops at a difference and says why.
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
        assertEquals(setOf(VerdictLimit.NO_DASHBOARD), check.limits)
        assertTrue(check.findings.any { it is MileageFinding.TotalsDisagree })
        assertEquals(2, check.findings.count { it is MileageFinding.StampAboveTotals })
    }

    @Test
    fun theStandardCountersRejectAFieldWithEveryBitSet() {
        fun value(v: Double, unit: String) = LiveValue("k", "n", v, unit, "")
        val odometer = StandardCounters.odometer
        assertEquals(ReadingStatus.OUT_OF_RANGE, CounterReader.normalize(odometer, "m", value(429_496_729.5, "km")).status)
        assertEquals(250_000.0, CounterReader.normalize(odometer, "m", value(250_000.0, "km")).value)
        val runTime = StandardCounters.engineRunTime
        assertEquals(ReadingStatus.OUT_OF_RANGE, CounterReader.normalize(runTime, "m", value(4_294_967_295.0, "s")).status)
        assertEquals(2.0, CounterReader.normalize(runTime, "m", value(7_200.0, "s")).value!!, 1e-9)
    }

    @Test
    fun oneValueIsNotEnough() {
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 1_000.0))).verdict)
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, analyzer.analyze(emptyList()).verdict)
        assertEquals(
            MileageVerdict.NOT_ENOUGH_DATA,
            analyzer.analyze(listOf(ok(CounterRole.OPERATING_TIME, 10.0), missing(CounterRole.TOTAL, ReadingStatus.NOT_SUPPORTED))).verdict,
        )
    }

    @Test
    fun clusterCountersThatDisagreeAreReported() {
        val check = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 50_000.0, "hr"), ok(CounterRole.DASHBOARD, 20_000.0, "dash")))
        assertTrue(check.findings.single() is MileageFinding.DashboardsDisagree)
        assertEquals(MileageVerdict.DIFFERENCES, check.verdict)
    }

    @Test
    fun lowAverageSpeedIsFlagged() {
        val check = analyzer.analyze(listOf(ok(CounterRole.DASHBOARD, 27_412.0), ok(CounterRole.OPERATING_TIME, 2_310.0)))
        assertTrue(assertNotNull(check.averageSpeed).unusuallyLow)
    }

    @Test
    fun normalizeConvertsUnitsAndRejectsNonReadings() {
        fun value(v: Double?, unit: String) = LiveValue("k", "n", v, unit, "")
        val km = source(CounterRole.TOTAL, unit = "km", ceiling = 16_777_215.0)
        assertEquals(87_412.0, CounterReader.normalize(km, "m", value(87_412.0, "km")).value)
        assertEquals(ReadingStatus.OUT_OF_RANGE, CounterReader.normalize(km, "m", value(16_777_215.0, "km")).status)
        assertEquals(ReadingStatus.NOT_RECORDED, CounterReader.normalize(km, "m", value(0.0, "km")).status)
        assertEquals(ReadingStatus.NOT_RECORDED, CounterReader.normalize(km, "m", value(null, "km")).status)
        assertEquals(ReadingStatus.UNKNOWN_UNIT, CounterReader.normalize(km, "m", value(12.0, "%")).status)
        assertEquals(1.5, CounterReader.normalize(km, "m", value(1_500.0, "m")).value!!, 1e-9)
        val hours = source(CounterRole.OPERATING_TIME)
        assertEquals(2.0, CounterReader.normalize(hours, "m", value(7_200.0, "s")).value!!, 1e-9)
        assertEquals(ReadingStatus.UNKNOWN_UNIT, CounterReader.normalize(hours, "m", value(7_200.0, "km")).status)
    }

    @Test
    fun readingsKeepValueAndStatusConsistent() {
        assertFailsWith<IllegalArgumentException> { CounterReading(source(CounterRole.TOTAL), "m", null, ReadingStatus.OK) }
        assertFailsWith<IllegalArgumentException> { CounterReading(source(CounterRole.TOTAL), "m", 1.0, ReadingStatus.NOT_RECORDED) }
        assertFailsWith<IllegalArgumentException> {
            CounterSource("x", CounterKind.DISTANCE, CounterRole.OPERATING_TIME, "x", CounterOrigin.BrandData(ecuFor("x"), Item("km")), "t")
        }
    }
}
