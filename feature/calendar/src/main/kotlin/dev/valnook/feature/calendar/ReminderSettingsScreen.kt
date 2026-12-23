package dev.valnook.feature.calendar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.SyncTopBarScrolled
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookFilterChip
import dev.valnook.designsystem.pageContentPadding

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReminderSettingsScreen(
    vm: ReminderSettingsViewModel,
    onRequestPermission: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val s = state.settings
    var pickingTime by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    SyncTopBarScrolled(listState)

    LazyColumn(
        Modifier.fillMaxSize().testTag("reminder-settings-list"),
        state = listState,
        contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.demoMode) {
            item("demo") {
                GlassCard {
                    Text(
                        stringResource(R.string.reminders_demo_notice),
                        Modifier.padding(Space.cardInset),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (state.showRevokedBanner || state.permissionDeniedNotice) {
            item("permission") {
                PermissionNoticeCard(onOpenNotificationSettings)
            }
        }
        item("master") {
            GlassCard {
                SwitchRow(
                    stringResource(R.string.reminders_enable),
                    s.enabled,
                    { next ->
                        if (next && !state.notificationPermissionGranted) onRequestPermission()
                        else vm.setMasterEnabled(next)
                    },
                    Modifier.testTag("reminders-master-switch"),
                    enabled = !state.demoMode,
                )
            }
        }
        item("privacy") {
            PrivacyCard(
                hideDetails = s.hideDetails,
                enabled = !state.demoMode,
                onToggle = vm::setHideDetails,
            )
        }
        item("time") {
            GlassCard {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = state.categoriesEnabled) { pickingTime = true }
                        .padding(horizontal = Space.cardInset, vertical = 14.dp)
                        .testTag("reminders-time-row"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.reminders_daily_time),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (state.categoriesEnabled) 1f else 0.4f),
                    )
                    Text(
                        formatClockMinutes(s.timeMinutes),
                        style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (state.categoriesEnabled) 1f else 0.4f),
                    )
                }
            }
        }
        item("categories") {
            CategoriesCard(state, vm)
        }
        if (state.showBatteryHint) {
            item("battery") {
                BatteryHintCard(onOpenAppSettings)
            }
        }
    }

    if (pickingTime) {
        ReminderTimeDialog(
            initialMinutes = s.timeMinutes,
            onConfirm = { minutes ->
                vm.setTimeMinutes(minutes)
                pickingTime = false
            },
            onDismiss = { pickingTime = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderTimeDialog(
    initialMinutes: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val pickerState = rememberTimePickerState(
        initialHour = initialMinutes / 60,
        initialMinute = initialMinutes % 60,
        is24Hour = true,
    )
    ValnookDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton({ onConfirm(pickerState.hour * 60 + pickerState.minute) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
        text = { TimePicker(pickerState) },
    )
}

@Composable
private fun PermissionNoticeCard(onOpenSettings: () -> Unit) {
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.reminders_permission_off),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            SecondaryButton(onOpenSettings, Modifier.testTag("reminders-open-system-settings")) {
                Text(stringResource(R.string.reminders_open_system_settings))
            }
        }
    }
}

@Composable
private fun PrivacyCard(hideDetails: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            SwitchRow(
                stringResource(R.string.reminders_hide_details),
                hideDetails,
                onToggle,
                Modifier.testTag("reminders-hide-details"),
                enabled = enabled,
            )
            val preview = if (hideDetails) {
                pluralStringResource(R.plurals.reminders_preview_masked, 1, 1)
            } else {
                stringResource(R.string.reminders_preview_detailed)
            }
            Text(
                preview,
                Modifier.padding(horizontal = Space.cardInset).testTag("reminders-privacy-preview"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CategoriesCard(state: ReminderSettingsUiState, vm: ReminderSettingsViewModel) {
    val s = state.settings
    val enabled = state.categoriesEnabled
    GlassCard {
        Column(Modifier.fillMaxWidth()) {
            SwitchRow(
                stringResource(R.string.reminders_credit_due),
                s.creditDueEnabled,
                vm::setCreditDueEnabled,
                enabled = enabled,
            )
            if (s.creditDueEnabled) {
                OffsetChipsRow(listOf(3, 1, 0), s.creditDueOffsets, enabled, vm::toggleCreditDueOffset)
                SwitchRow(
                    stringResource(R.string.reminders_skip_paid_off),
                    s.creditDueSkipPaidOff,
                    vm::setCreditDueSkipPaidOff,
                    enabled = enabled,
                )
            }
            HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
            SwitchRow(
                stringResource(R.string.reminders_credit_statement),
                s.creditStatementEnabled,
                vm::setCreditStatementEnabled,
                enabled = enabled,
                summary = stringResource(R.string.reminders_credit_statement_hint),
            )
            HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
            SwitchRow(
                stringResource(R.string.reminders_credit_temp_limit),
                s.creditTempLimitEnabled,
                vm::setCreditTempLimitEnabled,
                enabled = enabled,
            )
            if (s.creditTempLimitEnabled) {
                OffsetChipsRow(listOf(1, 0), s.creditTempLimitOffsets, enabled, vm::toggleCreditTempLimitOffset)
            }
            HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
            SwitchRow(
                stringResource(R.string.reminders_recurring),
                s.recurringEnabled,
                vm::setRecurringEnabled,
                enabled = enabled,
            )
            if (s.recurringEnabled) {
                OffsetChipsRow(listOf(1, 0), s.recurringOffsets, enabled, vm::toggleRecurringOffset)
            }
            HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
            SwitchRow(
                stringResource(R.string.reminders_deposits),
                s.depositEnabled,
                vm::setDepositEnabled,
                enabled = enabled,
            )
            if (s.depositEnabled) {
                OffsetChipsRow(listOf(3, 1, 0), s.depositOffsets, enabled, vm::toggleDepositOffset)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OffsetChipsRow(
    choices: List<Int>,
    selected: Set<Int>,
    enabled: Boolean,
    onToggle: (Int) -> Unit,
) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = Space.cardInset, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        choices.forEach { offset ->
            val label = when (offset) {
                0 -> stringResource(R.string.reminders_offset_same_day)
                else -> pluralStringResource(R.plurals.reminders_offset_days_before, offset, offset)
            }
            ValnookFilterChip(
                selected = offset in selected,
                onClick = { onToggle(offset) },
                enabled = enabled,
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun BatteryHintCard(onOpenAppSettings: () -> Unit) {
    GlassCard {
        Column(
            Modifier.fillMaxWidth().padding(Space.cardInset).testTag("reminders-battery-hint"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.reminders_battery_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SecondaryButton(onOpenAppSettings) {
                Text(stringResource(R.string.reminders_app_settings))
            }
        }
    }
}

private fun formatClockMinutes(minutes: Int): String {
    val h = (minutes / 60).toString().padStart(2, '0')
    val m = (minutes % 60).toString().padStart(2, '0')
    return "$h:$m"
}
