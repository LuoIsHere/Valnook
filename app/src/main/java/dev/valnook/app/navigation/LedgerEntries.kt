package dev.valnook.app.navigation

import androidx.lifecycle.createSavedStateHandle
import androidx.navigation3.runtime.*
import dev.valnook.app.di.AppGraph
import dev.valnook.domain.model.CashSource
import dev.valnook.feature.cash.*
import dev.valnook.feature.deposits.*
import dev.valnook.feature.investments.TradeFormMode

internal fun EntryProviderScope<NavKey>.ledgerEntries(graph: AppGraph, open: (NavKey) -> Unit,
    back: () -> Unit, accountName: (Long) -> String, onBalanceToolbar:(CashBalanceToolbarState?)->Unit,
    onTitleReserve: (NavKey, Int) -> Unit, onDepositToolbar: (DepositToolbarState?) -> Unit) {
    entry<CashKey> { route ->
        val vm = pageViewModel { CashViewModel(route.accountId, graph.cash, graph.cashPages,
            createSavedStateHandle(), graph.overview, graph.clock, graph.ledgerZone, graph.recurring) }
        CashDetail(vm, route.cashAccountId,
            { open(CashBalanceEditKey(route.accountId, route.cashAccountId)) },
            { open(CashEntryKey(route.accountId, route.cashAccountId, it)) }, { onTitleReserve(route, it) },
            onOpenRecurring = { open(RecurringBillDetailKey(it)) })
    }
    entry<CashBalanceEditKey> { route ->
        val billNote = androidx.compose.ui.res.stringResource(dev.valnook.feature.cash.R.string.cash_balance_bill_note)
        val vm = pageViewModel { CashBalanceEditViewModel(route.accountId, route.cashAccountId,
            graph.cash, graph.commands, createSavedStateHandle(), graph.bills, graph.clock, billNote) }
        CashBalanceEditScreen(vm, back, onBalanceToolbar)
    }
    entry<CashEntryKey> { route ->
        val vm = pageViewModel { CashEntryViewModel(route.cashAccountId, route.entryId, graph.cash, graph.commands) }
        CashEntryDetailScreen(vm, accountName(route.accountId), back, { entry ->
            if (entry.editable) open(CashEntryEditKey(route.accountId, route.cashAccountId, entry.id))
            else entry.source_id?.let { sourceId ->
                when (entry.source) {
                    CashSource.TRADE -> open(TradeFormKey(route.accountId, TradeFormMode.EDIT, tradeId = sourceId))
                    CashSource.TERM_OPEN, CashSource.TERM_CLOSE -> open(DepositFormKey(route.accountId, DepositFormMode.EDIT, sourceId))
                    CashSource.DIVIDEND -> open(TradeDetailKey(route.accountId, sourceId, dividend = true))
                    CashSource.CASH_SET, CashSource.TRADE_REMOVED, CashSource.DIVIDEND_REMOVED, CashSource.BILL_REMOVED -> Unit
                    CashSource.BILL, CashSource.BILL_TRANSFER_IN -> open(BillDetailKey(sourceId))
                }
            }
        })
    }
    entry<CashEntryEditKey> { route ->
        val vm = pageViewModel { CashEntryEditViewModel(route.cashAccountId, route.entryId, graph.cash, graph.commands, graph.clock, createSavedStateHandle()) }
        CashEntryEditScreen(vm, back)
    }
    entry<SettledDepositsKey> { route ->
        val vm = pageViewModel { DepositsViewModel(route.accountId, true, graph.depositPages, graph.clock, createSavedStateHandle(),
            graph.ledgerZone) }
        DepositsScreen(vm, {}, { open(DepositDetailKey(route.accountId, it)) }, closed = true)
    }
    entry<DepositDetailKey> { route ->
        val vm = pageViewModel { DepositDetailViewModel(route.account_id, route.deposit_id, graph.deposits, graph.clock,
            graph.commands) }
        DepositDetailScreen(vm, accountName(route.account_id),
            { open(DepositFormKey(route.account_id, DepositFormMode.EDIT, it.id)) },
            { open(DepositFormKey(route.account_id, DepositFormMode.CLOSE, it.id)) }, back)
    }
    entry<DepositFormKey> { route ->
        val vm = pageViewModel { DepositFormViewModel(route.accountId, route.mode, route.id, graph.deposits,
            graph.cash, graph.commands, graph.clock, createSavedStateHandle()) }
        DepositForm(vm, back, onDepositToolbar)
    }
}
