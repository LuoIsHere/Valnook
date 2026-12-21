package dev.valnook.feature.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.reminder.ReminderSettings
import dev.valnook.domain.reminder.ReminderSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ReminderSettingsUiState(
    val settings: ReminderSettings,
    val demoMode: Boolean,
    val notificationPermissionGranted: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val permissionDeniedNotice: Boolean = false,
) {
    val showRevokedBanner: Boolean get() = !demoMode && settings.enabled && !notificationPermissionGranted
    val showBatteryHint: Boolean get() = !demoMode && settings.enabled && !ignoringBatteryOptimizations
    val categoriesEnabled: Boolean get() = !demoMode && settings.enabled
}

class ReminderSettingsViewModel(
    private val store: ReminderSettingsStore,
    private val demoMode: Boolean,
    initialPermissionGranted: Boolean,
    initialIgnoringBattery: Boolean,
    private val onScheduleChanged: () -> Unit = {},
) : ViewModel() {
    private val permissionGranted = MutableStateFlow(initialPermissionGranted)
    private val ignoringBattery = MutableStateFlow(initialIgnoringBattery)
    private val deniedNotice = MutableStateFlow(false)

    val state: StateFlow<ReminderSettingsUiState> = combine(
        store.settings,
        permissionGranted,
        ignoringBattery,
        deniedNotice,
    ) { settings, granted, ignoring, denied ->
        ReminderSettingsUiState(
            settings = settings,
            demoMode = demoMode,
            notificationPermissionGranted = granted,
            ignoringBatteryOptimizations = ignoring,
            permissionDeniedNotice = denied,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        ReminderSettingsUiState(
            settings = store.current(),
            demoMode = demoMode,
            notificationPermissionGranted = initialPermissionGranted,
            ignoringBatteryOptimizations = initialIgnoringBattery,
        ),
    )

    fun refreshSystemState(permissionGranted: Boolean, ignoringBattery: Boolean) {
        this.permissionGranted.value = permissionGranted
        this.ignoringBattery.value = ignoringBattery
        if (permissionGranted) deniedNotice.value = false
    }

    fun setMasterEnabled(enabled: Boolean) {
        if (demoMode) return
        if (enabled && !permissionGranted.value) {
            deniedNotice.value = true
            return
        }
        deniedNotice.value = false
        update { it.copy(enabled = enabled) }
    }

    fun onPermissionResult(granted: Boolean) {
        permissionGranted.value = granted
        if (granted) {
            deniedNotice.value = false
            update { it.copy(enabled = true) }
        } else {
            deniedNotice.value = true
            update { it.copy(enabled = false) }
        }
    }

    fun setHideDetails(hide: Boolean) = update { it.copy(hideDetails = hide) }

    fun setTimeMinutes(minutes: Int) = update { it.copy(timeMinutes = minutes.coerceIn(0, 23 * 60 + 59)) }

    fun setCreditDueEnabled(enabled: Boolean) = update { it.copy(creditDueEnabled = enabled) }

    fun toggleCreditDueOffset(offset: Int) = update { it.copy(creditDueOffsets = toggleOffset(it.creditDueOffsets, offset)) }

    fun setCreditDueSkipPaidOff(skip: Boolean) = update { it.copy(creditDueSkipPaidOff = skip) }

    fun setCreditStatementEnabled(enabled: Boolean) = update { it.copy(creditStatementEnabled = enabled) }

    fun setCreditTempLimitEnabled(enabled: Boolean) = update { it.copy(creditTempLimitEnabled = enabled) }

    fun toggleCreditTempLimitOffset(offset: Int) =
        update { it.copy(creditTempLimitOffsets = toggleOffset(it.creditTempLimitOffsets, offset)) }

    fun setRecurringEnabled(enabled: Boolean) = update { it.copy(recurringEnabled = enabled) }

    fun toggleRecurringOffset(offset: Int) = update { it.copy(recurringOffsets = toggleOffset(it.recurringOffsets, offset)) }

    fun setDepositEnabled(enabled: Boolean) = update { it.copy(depositEnabled = enabled) }

    fun toggleDepositOffset(offset: Int) = update { it.copy(depositOffsets = toggleOffset(it.depositOffsets, offset)) }

    private fun toggleOffset(current: Set<Int>, offset: Int): Set<Int> =
        if (offset in current && current.size > 1) current - offset else current + offset

    private fun update(transform: (dev.valnook.domain.reminder.ReminderSettings) -> dev.valnook.domain.reminder.ReminderSettings) {
        if (demoMode) return
        viewModelScope.launch {
            store.update(transform)
            onScheduleChanged()
        }
    }
}
