package dev.valnook.app.navigation

import androidx.compose.ui.res.stringResource
import dev.valnook.feature.cash.CashCycleTotals
import dev.valnook.feature.cash.CashDayGroup
import dev.valnook.feature.cash.CashLedgerViewSwitch
import dev.valnook.feature.cash.CashMonthEmpty
import dev.valnook.feature.cash.CashWalletSummary
import dev.valnook.feature.cash.R as CashR
import dev.valnook.feature.cash.cashCycleLabel
import dev.valnook.feature.wallet.WalletCashSlots

/** Wallet detail reuses the cash ledger UI through app wiring, keeping feature modules independent. */
internal val walletCashSlots = WalletCashSlots(
    balanceSummary = { account, parentName, trend, onEdit, modifier, allAccounts, accountLabels ->
        CashWalletSummary(account, parentName, trend, onEdit, allAccounts, accountLabels, modifier)
    },
    dayGroup = { date, entries, onOpen -> CashDayGroup(date, entries, onOpen) },
    emptyMonth = { modifier -> CashMonthEmpty(modifier) },
    ledgerViewSwitch = { byCycle, onChange -> CashLedgerViewSwitch(byCycle, onChange) },
    cycleLabel = { cycle, current, today -> cashCycleLabel(cycle, current, today) },
    cycleTotals = { totals, account, modifier -> CashCycleTotals(totals, account, modifier) },
    emptyCycle = { modifier -> CashMonthEmpty(modifier, stringResource(CashR.string.cash_cycle_empty)) }
)
