package dev.valnook.app.navigation

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.valnook.app.di.AppGraph
import dev.valnook.feature.calendar.CalendarScreen
import dev.valnook.feature.calendar.CalendarToolbarState
import dev.valnook.feature.calendar.CalendarViewModel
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
