package io.carreader.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.carreader.app.R
import io.carreader.app.ui.CoreText
import io.carreader.app.ui.Loadable
import io.carreader.app.ui.MainViewModel
import io.carreader.app.ui.Screen
import io.carreader.app.ui.UiState
import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingDiff
import io.carreader.core.coding.CodingSetting
import io.carreader.core.coding.CodingSnapshot
import io.carreader.core.coding.SettingStatus
import io.carreader.core.util.CivilDate
import io.carreader.core.util.toHex

/**
 * The long coding of one control unit: what it is, its coding, the brand's named settings for its family, a byte and
 * bit editor, the changes prepared, and the codings saved before earlier writes. Nothing reaches the car until
 * "Write coding", which goes through the guard (checks, confirmation, backup first).
 */
@Composable
fun CodingScreen(code: String, state: UiState, vm: MainViewModel) {
    val report = state.scan.reports.firstOrNull { it.ecu.code == code }
    val coding = state.coding?.takeIf { it.code == code }
    ScreenScaffold(
        title = stringResource(R.string.coding_title, report?.let { CoreText.ecuTitle(it.ecu) } ?: code),
        onBack = { vm.back() },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.connectionLost) item { ConnectionLostBanner(state, vm) }
            when (val snap = coding?.snapshot ?: Loadable.Loading) {
                Loadable.Idle, Loadable.Loading -> item { Loading(stringResource(R.string.coding_reading)) }
                is Loadable.Failed -> item { ErrorText(CoreText.message(snap.message), onRetry = vm::refreshCoding) }
                is Loadable.Ready -> {
                    val snapshot = snap.value
                    val planned = coding?.planned ?: snapshot.coding
                    val writing = coding?.writing == true
                    val editable = snapshot.refusal == null && !writing
                    item { IdentitySection(snapshot) }
                    snapshot.refusal?.let { item { WarningBox(CoreText.message(it)) } }
                    if (snapshot.refusal == null && !state.codingEnabled) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                WarningBox(stringResource(R.string.coding_disabled_hint))
                                TextButton(onClick = { vm.navigate(Screen.Settings) }) { Text(stringResource(R.string.blocked_open_settings)) }
                            }
                        }
                    }
                    item { ProfileSection(snapshot, planned, editable, vm) }
                    item { BytesSection(snapshot.coding, planned, editable, vm) }
                    item { ChangesSection(snapshot.coding, planned, editable, writing, vm) }
                    item { BackupsSection(coding?.backups.orEmpty(), snapshot, editable, vm) }
                }
            }
        }
    }
}

@Composable
private fun IdentitySection(snapshot: CodingSnapshot) {
    Section(title = stringResource(R.string.coding_identity)) {
        InfoRow(stringResource(R.string.ecu_id_part_number), snapshot.identity.partNumber.ifEmpty { "—" })
        InfoRow(stringResource(R.string.ecu_id_software_version), snapshot.identity.softwareVersion.ifEmpty { "—" })
        InfoRow(stringResource(R.string.coding_data_set), snapshot.identity.dataSet.ifEmpty { "—" })
        InfoRow(stringResource(R.string.coding_current), snapshot.coding.toHex(" "))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileSection(snapshot: CodingSnapshot, planned: ByteArray, editable: Boolean, vm: MainViewModel) {
    val profile = snapshot.profile
    if (profile == null) {
        Section(title = stringResource(R.string.coding_settings_title)) {
            Text(stringResource(R.string.coding_no_profile), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    Section(title = stringResource(R.string.coding_profile_title, CoreText.message(profile.name))) {
        Text(stringResource(R.string.coding_profile_reference, profile.reference), style = MaterialTheme.typography.bodySmall)
        profile.settings.forEach { setting -> SettingRow(setting, planned, editable, vm) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingRow(setting: CodingSetting, planned: ByteArray, editable: Boolean, vm: MainViewModel) {
    val current = setting.current(planned)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(CoreText.message(setting.name), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.coding_setting_where, setting.byteIndex, setting.mask.toString(2).padStart(8, '0'), statusText(setting.status)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (setting.byteIndex >= planned.size) {
            Text(stringResource(R.string.coding_setting_out_of_range), style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            setting.options.forEach { option ->
                FilterChip(
                    selected = option == current,
                    onClick = { vm.setCodingSetting(setting, option) },
                    enabled = editable && setting.status.writable,
                    label = { Text(CoreText.message(option.label)) },
                )
            }
        }
        if (current == null) {
            Text(stringResource(R.string.coding_setting_unnamed, (setting.value(planned) ?: 0).toString(16).uppercase()), style = MaterialTheme.typography.bodySmall)
        }
        val note = listOfNotNull(setting.note.takeIf { it.isNotEmpty() }?.let { CoreText.message(it) }, stringResource(R.string.coding_source, setting.source))
        Text(note.joinToString(" "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun statusText(status: SettingStatus): String = stringResource(
    when (status) {
        SettingStatus.TESTED -> R.string.coding_status_tested
        SettingStatus.REPORTED -> R.string.coding_status_reported
        SettingStatus.CONFLICT -> R.string.coding_status_conflict
        SettingStatus.LOCKED -> R.string.coding_status_locked
    },
)

@Composable
private fun BytesSection(original: ByteArray, planned: ByteArray, editable: Boolean, vm: MainViewModel) {
    Section(title = stringResource(R.string.coding_bytes_title)) {
        Text(stringResource(R.string.coding_bytes_hint), style = MaterialTheme.typography.bodySmall)
        planned.forEachIndexed { index, value ->
            val before = original.getOrNull(index)
            val changed = before != value
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    "%2d %02X".format(index, value.toInt() and 0xFF),
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    fontWeight = if (changed) FontWeight.Bold else FontWeight.Normal,
                    color = if (changed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.width(60.dp),
                )
                for (bit in 7 downTo 0) {
                    val on = (value.toInt() shr bit) and 1 == 1
                    val was = before?.let { (it.toInt() shr bit) and 1 == 1 }
                    BitBox(bit, on, changedBit = was != null && was != on, enabled = editable) { vm.toggleCodingBit(index, bit) }
                }
            }
        }
    }
}

@Composable
private fun BitBox(bit: Int, on: Boolean, changedBit: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.size(26.dp).clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = if (on) colors.primary else colors.surface,
        border = BorderStroke(if (changedBit) 2.dp else 1.dp, if (changedBit) colors.error else colors.outline),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(bit.toString(), style = MaterialTheme.typography.labelSmall, color = if (on) colors.onPrimary else colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ChangesSection(original: ByteArray, planned: ByteArray, editable: Boolean, writing: Boolean, vm: MainViewModel) {
    val diff = CodingDiff.describe(original, planned)
    Section(title = stringResource(R.string.coding_changes_title)) {
        if (diff.isEmpty()) {
            Text(stringResource(R.string.coding_no_changes), style = MaterialTheme.typography.bodyMedium)
        } else {
            diff.forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) }
            InfoRow(stringResource(R.string.coding_new), planned.toHex(" "))
        }
        if (writing) Loading(stringResource(R.string.coding_writing))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::resetCodingPlan, enabled = diff.isNotEmpty() && !writing, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.coding_undo))
            }
            IconButton(onClick = vm::refreshCoding, enabled = !writing) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.action_refresh))
            }
        }
        BigButton(stringResource(R.string.coding_write), icon = Icons.Filled.Edit, danger = true, enabled = editable && diff.isNotEmpty(), onClick = vm::writeCoding)
    }
}

@Composable
private fun BackupsSection(backups: List<CodingBackup>, snapshot: CodingSnapshot, editable: Boolean, vm: MainViewModel) {
    Section(title = stringResource(R.string.coding_backups_title)) {
        if (backups.isEmpty()) {
            Text(stringResource(R.string.coding_backups_none), style = MaterialTheme.typography.bodyMedium)
            return@Section
        }
        Text(stringResource(R.string.coding_backups_hint), style = MaterialTheme.typography.bodySmall)
        backups.forEachIndexed { i, backup ->
            val label = CivilDate.fromEpochMs(backup.timestampMs).toString() + if (i == 0) " " + stringResource(R.string.coding_backup_first) else ""
            InfoRow(label, backup.coding.toHex(" "))
            val usable = backup.fits(snapshot.identity) && !backup.coding.contentEquals(snapshot.coding)
            OutlinedButton(onClick = { vm.restoreCoding(backup) }, enabled = editable && usable) {
                Icon(Icons.Filled.Restore, contentDescription = null)
                Text("  " + stringResource(if (backup.coding.contentEquals(snapshot.coding)) R.string.coding_backup_current else R.string.coding_restore))
            }
        }
    }
}
