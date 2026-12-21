package io.carreader.brands.vag

import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.DataFit
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.history.CalendarDate
import io.carreader.core.history.CrashZone
import io.carreader.core.history.HistoryStatus
import io.carreader.core.history.ServiceKind
import io.carreader.core.history.TimelineEvent
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.MileageAnalyzer
import io.carreader.core.mileage.MileageFinding
import io.carreader.core.mileage.MileageVerdict
import io.carreader.core.session.DefaultVehicleSession
import io.carreader.sim.HistoryScenarios
import io.carreader.sim.Scenarios
import io.carreader.sim.SimScenario
import io.carreader.sim.SimTransport
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Vehicle history through the whole stack: session → gate → ELM driver → simulated adapter and a VW group car. */
class HistoryEndToEndTest {
    private val today = CalendarDate(2026, 12, 21)
    private val now = today.epochDay * 86_400_000L + 10 * 3_600_000L

    private fun session(scenario: SimScenario, clock: Long = now) = DefaultVehicleSession(
        transport = SimTransport(scenario),
        brands = BrandRegistry(listOf(VagBrandModule())),
        policy = ClearOnlyPolicy { false },
        confirmation = { _, _ -> false },
        audit = {},
        traffic = RingTrafficLog(clock = { clock }),
        clock = { clock },
    )

    @Test
    fun rollbackShowsInTheStoredRecords() = runTest {
        val s = session(HistoryScenarios.rolledBackQ5(today))
        s.connect()
        s.identify()
        val reports = s.scanEcus().toList()
        val readings = s.readCounters().toList()
        val before = MileageAnalyzer().analyze(readings)
        // Every unit copies the turned-back cluster: the running totals alone find nothing to accuse.
        assertTrue(before.verdict != MileageVerdict.SUSPICIOUS, "before: ${before.verdict} ${before.findings}")
        val currentKm = assertNotNull(assertNotNull(before.reference).value)

        val history = s.readHistory(reports, currentKm)

        // Engine P0401: two stored records, mileage and date found by measurement (D001, D002).
        val engine = history.faults.first { it.dtc.code == "P0401" }
        assertEquals(HistoryScenarios.MILEAGE_DID, engine.mileageDid)
        assertEquals(HistoryScenarios.DATE_DID, engine.dateDid)
        assertEquals(listOf(1, 2), engine.occurrences.map { it.record })
        assertEquals(listOf(151_230.0, 152_980.0), engine.occurrences.map { it.km })
        assertEquals(listOf(CalendarDate(2023, 3, 14), CalendarDate(2023, 9, 2)), engine.occurrences.map { it.date })
        assertTrue(engine.extendedData!!.contentEquals(byteArrayOf(0x01, 0x07, 0x02, 0x28)), "extended data kept as sent")
        // Brakes: no snapshot list (0x19 0x03 refused), but every length was measured, so the answer splits whole.
        val brakes = history.faults.first { it.dtc.code == "C0035" }
        assertEquals(155_410.0, brakes.occurrences.single().km)
        assertNull(brakes.problem)

        // Fault mileages join the mileage check as event stamps: two units above the dashboard.
        assertEquals(4, history.stamps.size)
        assertTrue(history.stamps.all { it.source.fit == DataFit.MEASURED })
        val after = MileageAnalyzer().analyze(readings + history.stamps)
        assertEquals(MileageVerdict.SUSPICIOUS, after.verdict, "after: ${after.findings}")
        assertTrue(after.findings.count { it is MileageFinding.StampAboveDashboard } == 3)

        // The timeline: the airbag fault of June 2024 holds less than the brake fault of January 2024.
        val decrease = history.timeline.decreases.single()
        assertEquals(TimelineEvent.Fault("03 Brakes (ABS/ESC)", "C0035", 1), decrease.earlier.event)
        assertEquals(TimelineEvent.Fault("15 Airbag", "B1001", 1), decrease.later.event)
        assertEquals(93_050.0 - 155_410.0, decrease.deltaKm)

        // Airbag crash counters: one on the driver side; no rollover counter on this unit.
        assertEquals(1, history.totalCrashes)
        assertEquals(1, history.crashes.first { it.source.zone == CrashZone.DRIVER_SIDE }.count)
        assertEquals(HistoryStatus.NOT_SUPPORTED, history.crashes.first { it.source.zone == CrashZone.ROLLOVER }.status)

        // Service resets: 8 300 km and 140 days ago; the rows are the Octavia's, so they are shown, not evidence.
        val oil = history.services.first { it.service == ServiceKind.OIL_CHANGE }
        assertEquals(8_300.0, oil.kmSince)
        assertEquals(140, oil.daysSince)
        assertEquals(today.plusDays(-140), oil.dateOfReset)
        assertEquals(currentKm - 8_300.0, oil.kmAtReset!!, 1e-6)
        assertTrue(!oil.verified)
        assertEquals(8_300.0, history.services.first { it.service == ServiceKind.INSPECTION }.kmSince)
        assertTrue(history.timeline.points.any { it.event is TimelineEvent.Service && !it.verified })
    }

    @Test
    fun withoutCurrentMileageNothingIsTakenForMileage() = runTest {
        val s = session(HistoryScenarios.rolledBackQ5(today))
        s.connect()
        s.identify()
        val reports = s.scanEcus().toList()
        val history = s.readHistory(reports, currentKm = null)
        assertTrue(history.faults.isNotEmpty())
        assertTrue(history.faults.all { it.mileageDid == null }, "no mileage identified without a reference")
        assertTrue(history.stamps.isEmpty())
        // Dates are still found: the phone's clock is the reference for them.
        assertTrue(history.faults.all { it.dateDid == HistoryScenarios.DATE_DID })
    }

    @Test
    fun aClockBeforeTheBuildYearIdentifiesNoDate() = runTest {
        val s = session(HistoryScenarios.rolledBackQ5(today), clock = CalendarDate(2001, 1, 1).epochDay * 86_400_000L)
        s.connect()
        s.identify()
        val reports = s.scanEcus().toList()
        val history = s.readHistory(reports, HistoryScenarios.DASHBOARD_KM.toDouble())
        assertNull(history.today)
        assertTrue(history.faults.all { it.dateDid == null })
        assertTrue(history.timeline.points.isEmpty())
    }

    @Test
    fun aCarWithoutStoredRecordsSaysSo() = runTest {
        val s = session(Scenarios.audiQ5())
        s.connect()
        s.identify()
        val reports = s.scanEcus().toList()
        val history = s.readHistory(reports, 54_210.0)
        assertTrue(history.faults.isNotEmpty())
        assertTrue(history.faults.all { it.occurrences.isEmpty() && it.problem != null }, "${history.faults.map { it.problem }}")
        assertTrue(history.timeline.decreases.isEmpty())
    }
}
