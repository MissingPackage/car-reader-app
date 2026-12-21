package io.carreader.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.carreader.app.R
import io.carreader.app.ui.CoreText
import io.carreader.app.ui.MileageState
import io.carreader.app.ui.theme.LocalStatusColors
import io.carreader.core.history.CalendarDate
import io.carreader.core.history.CrashZone
import io.carreader.core.history.FaultHistory
import io.carreader.core.history.HistoryStatus
import io.carreader.core.history.KmDecrease
import io.carreader.core.history.ServiceKind
import io.carreader.core.history.ServiceReset
import io.carreader.core.history.TimelineEvent
import io.carreader.core.history.TimelinePoint
import io.carreader.core.history.VehicleHistory
import io.carreader.core.util.toHex
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.abs

/**
 * Vehicle history, under the mileage check: what control units stored with each fault (mileage, date), the airbag
 * crash counters, the last service resets, and the dated mileages in order. Read on request, after the check.
 */
@Composable
fun HistorySection(m: MileageState, enabled: Boolean, onRead: () -> Unit) {
    val h = m.history
    Section(title = stringResource(R.string.history_title)) {
        Text(stringResource(R.string.history_intro), style = MaterialTheme.typography.bodyMedium)
        when {
            h.running -> Loading(stringResource(R.string.history_reading))
            m.check == null -> Text(stringResource(R.string.history_needs_check), style = MaterialTheme.typography.bodySmall)
            else -> Button(onClick = onRead, enabled = enabled) {
                Text(stringResource(if (h.history == null) R.string.history_action else R.string.history_action_again))
            }
        }
        h.error?.let { ErrorText(stringResource(R.string.history_failed, CoreText.message(it)), onRetry = onRead.takeIf { enabled }) }
    }
    val history = h.history ?: return
    TimelineSection(history)
    FaultsSection(history)
    CrashSection(history)
    ServiceSection(history)
    if (history.notes.isNotEmpty()) {
        Section(title = stringResource(R.string.history_notes_title)) {
            history.notes.forEach { Text("• " + CoreText.message(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun TimelineSection(history: VehicleHistory) {
    val status = LocalStatusColors.current
    val timeline = history.timeline
    Section(title = stringResource(R.string.history_timeline_title)) {
        if (timeline.points.isEmpty()) {
            Text(stringResource(R.string.history_timeline_empty), style = MaterialTheme.typography.bodyMedium)
        } else if (timeline.decreases.isEmpty()) {
            Text(
                pluralStringResource(R.plurals.history_timeline_ok, timeline.points.size, timeline.points.size),
                style = MaterialTheme.typography.bodyMedium, color = status.ok,
            )
        }
        timeline.decreases.forEach { DecreaseRow(it) }
        timeline.points.forEach { PointRow(it, bad = timeline.decreases.any { d -> d.later === it || d.earlier === it }) }
        if (timeline.ignored.isNotEmpty()) {
            Text(
                pluralStringResource(R.plurals.history_timeline_ignored, timeline.ignored.size, timeline.ignored.size),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DecreaseRow(d: KmDecrease) {
    val bad = LocalStatusColors.current.bad
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(stringResource(R.string.history_decrease_title), style = MaterialTheme.typography.titleSmall, color = bad, fontWeight = FontWeight.SemiBold)
        Text(
            stringResource(
                R.string.history_decrease_body,
                date(d.later.date), eventText(d.later.event), km(d.later.km), km(abs(d.deltaKm)),
                km(d.earlier.km), date(d.earlier.date), eventText(d.earlier.event),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun PointRow(p: TimelinePoint, bad: Boolean) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            date(p.date) + " · " + km(p.km),
            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
            color = if (bad) LocalStatusColors.current.bad else Color.Unspecified,
        )
        Text(eventText(p.event), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!p.verified) Text(stringResource(R.string.history_point_unverified), style = MaterialTheme.typography.bodySmall, color = LocalStatusColors.current.warn)
    }
}

@Composable
private fun FaultsSection(history: VehicleHistory) {
    Section(title = stringResource(R.string.history_faults_title)) {
        if (history.faults.isEmpty()) {
            Text(stringResource(R.string.history_no_faults), style = MaterialTheme.typography.bodyMedium)
            return@Section
        }
        history.faults.forEach { FaultRow(it) }
    }
}

@Composable
private fun FaultRow(f: FaultHistory) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(f.dtc.code, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        Text(CoreText.counterModule(f.module), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        f.occurrences.forEach { o ->
            if (o.km != null || o.date != null) {
                Text(
                    stringResource(
                        R.string.history_occurrence, o.record,
                        o.km?.let(::km) ?: stringResource(R.string.history_km_unknown),
                        o.date?.let { date(it) } ?: stringResource(R.string.history_date_unknown),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text(
                    stringResource(R.string.history_occurrence_raw, o.record, o.fields.joinToString(" ")),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        f.extendedData?.let { Text(stringResource(R.string.history_extended, it.toHex()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        f.problem?.let { Text(CoreText.message(it), style = MaterialTheme.typography.bodySmall, color = LocalStatusColors.current.warn) }
        f.unparsed?.let { Text(stringResource(R.string.history_unparsed, it.toHex()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun CrashSection(history: VehicleHistory) {
    if (history.crashes.isEmpty()) return
    val status = LocalStatusColors.current
    Section(title = stringResource(R.string.history_crash_title)) {
        val total = history.totalCrashes
        when {
            history.crashes.all { it.status == HistoryStatus.UNIT_ABSENT } ->
                Text(stringResource(R.string.history_crash_unit_absent), style = MaterialTheme.typography.bodyMedium)
            total == null -> Text(stringResource(R.string.history_crash_unavailable), style = MaterialTheme.typography.bodyMedium)
            total == 0 -> Text(stringResource(R.string.history_crash_none), style = MaterialTheme.typography.bodyMedium, color = status.ok)
            else -> Text(
                pluralStringResource(R.plurals.history_crash_some, total, total),
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = status.bad,
            )
        }
        if (total != null) {
            history.crashes.forEach { c ->
                Text(
                    stringResource(R.string.history_crash_zone, zoneText(c.source.zone), c.count?.toString() ?: stringResource(R.string.history_value_unavailable)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            history.crashes.firstOrNull { !it.fit.verified }?.let { c ->
                CoreText.fitRes(c.fit)?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = status.warn) }
            }
            Text(stringResource(R.string.history_crash_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ServiceSection(history: VehicleHistory) {
    if (history.services.isEmpty()) return
    Section(title = stringResource(R.string.history_service_title)) {
        history.services.forEach { ServiceRow(it) }
    }
}

@Composable
private fun ServiceRow(s: ServiceReset) {
    val status = LocalStatusColors.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(serviceText(s.service), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        when (s.status) {
            HistoryStatus.OK -> {
                Text(
                    stringResource(
                        R.string.history_service_since,
                        s.kmSince?.let(::km) ?: stringResource(R.string.history_value_unavailable),
                        s.daysSince?.toString() ?: stringResource(R.string.history_value_unavailable),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (s.kmAtReset != null || s.dateOfReset != null) {
                    Text(
                        stringResource(
                            R.string.history_service_at,
                            s.kmAtReset?.let(::km) ?: stringResource(R.string.history_km_unknown),
                            s.dateOfReset?.let { date(it) } ?: stringResource(R.string.history_date_unknown),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (!s.verified) Text(stringResource(R.string.history_point_unverified), style = MaterialTheme.typography.bodySmall, color = status.warn)
            }
            HistoryStatus.IMPLAUSIBLE -> Text(stringResource(R.string.history_service_implausible), style = MaterialTheme.typography.bodyMedium, color = status.warn)
            HistoryStatus.UNIT_ABSENT, HistoryStatus.NOT_SUPPORTED ->
                Text(stringResource(R.string.history_service_unavailable), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun eventText(e: TimelineEvent): String = when (e) {
    is TimelineEvent.Fault -> stringResource(R.string.history_event_fault, CoreText.counterModule(e.module), e.code, e.record)
    is TimelineEvent.Service -> stringResource(R.string.history_event_service, CoreText.counterModule(e.module), serviceText(e.service))
    TimelineEvent.Today -> stringResource(R.string.history_event_today)
}

@Composable
private fun serviceText(kind: ServiceKind): String = stringResource(
    when (kind) {
        ServiceKind.OIL_CHANGE -> R.string.history_service_oil
        ServiceKind.INSPECTION -> R.string.history_service_inspection
    },
)

@Composable
private fun zoneText(zone: CrashZone): String = stringResource(
    when (zone) {
        CrashZone.FRONT -> R.string.history_zone_front
        CrashZone.DRIVER_SIDE -> R.string.history_zone_driver
        CrashZone.PASSENGER_SIDE -> R.string.history_zone_passenger
        CrashZone.REAR -> R.string.history_zone_rear
        CrashZone.ROLLOVER -> R.string.history_zone_rollover
    },
)

/** The date in the phone's language and its usual medium form ("21 dic 2026", "Dec 21, 2026"). */
private fun date(d: CalendarDate): String =
    LocalDate.of(d.year, d.month, d.day).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault()))

private fun km(value: Double): String = String.format(Locale.getDefault(), "%,.0f km", value)
