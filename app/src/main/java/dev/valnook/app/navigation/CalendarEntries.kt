package dev.valnook.app.navigation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.valnook.app.di.AppGraph
import dev.valnook.app.reminder.DeviceReminderPreferences
import dev.valnook.feature.calendar.CalendarScreen
import dev.valnook.feature.calendar.CalendarToolbarState
import dev.valnook.feature.calendar.CalendarViewModel
import dev.valnook.feature.calendar.ReminderSettingsScreen
import dev.valnook.feature.calendar.ReminderSettingsViewModel
import java.time.LocalDate

@Composable
internal fun CalendarRoute(
    graph: AppGraph,
    initialEpochDay: Long?,
    onToolbarChange: (CalendarToolbarState?) -> Unit,
    open: (androidx.navigation3.runtime.NavKey) -> Unit,
) {
    val calendar = graph.calendar ?: return
    val vm: CalendarViewModel = viewModel(
        key = "calendar-${initialEpochDay ?: "today"}",
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                CalendarViewModel(
                    repository = calendar,
                    todayProvider = { LocalDate.now(graph.clock).toEpochDay() },
                    initialEpochDay = initialEpochDay,
                ) as T
        },
    )
    CalendarScreen(
        vm = vm,
        onToolbarChange = onToolbarChange,
        onOpenInstrument = { open(InstrumentKey(it)) },
        onOpenCash = { accountId, cashId -> open(CashKey(accountId, cashId)) },
        onOpenRecurring = { open(RecurringBillDetailKey(it)) },
        onOpenBill = { open(BillDetailKey(it)) },
        onOpenDeposit = { accountId, depositId -> open(DepositDetailKey(accountId, depositId)) },
        onOpenBillsDay = { open(BillsDayKey(LocalDate.ofEpochDay(it).toString())) },
    )
}

@Composable
internal fun ReminderSettingsRoute(
    demoMode: Boolean,
    onScheduleChanged: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { DeviceReminderPreferences.of(context) }
    val checkPermission = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val checkBattery = {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val vm: ReminderSettingsViewModel = viewModel(
        key = "reminder-settings-$demoMode",
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ReminderSettingsViewModel(
                    store = prefs,
                    demoMode = demoMode,
                    initialPermissionGranted = checkPermission(),
                    initialIgnoringBattery = checkBattery(),
                    onScheduleChanged = onScheduleChanged,
                ) as T
        },
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshSystemState(checkPermission(), checkBattery())
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.onPermissionResult(granted)
    }
    ReminderSettingsScreen(
        vm = vm,
        onRequestPermission = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
        onOpenNotificationSettings = {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        },
        onOpenAppSettings = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", context.packageName, null)),
            )
        },
    )
}
