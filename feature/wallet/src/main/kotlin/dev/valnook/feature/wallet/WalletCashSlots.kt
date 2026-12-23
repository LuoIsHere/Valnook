package dev.valnook.feature.wallet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.CashEntry
import dev.valnook.domain.model.CashTrendPoint
import dev.valnook.domain.model.CreditCycleTotals
import dev.valnook.domain.model.SavingsAccount
import dev.valnook.domain.model.StatisticsPoint
import java.time.LocalDate

/** Cash UI supplied by the app so the wallet does not depend on another feature module. */
@Immutable
class WalletCashSlots(
    val balanceSummary: @Composable (account: CashAccount, parentName: String, trend: List<CashTrendPoint>,
        onEdit: () -> Unit, modifier: Modifier, allAccounts: List<CashAccount>, accountLabels: Map<Long, String>,
        onOpenCash: () -> Unit) -> Unit,
    val parentOverview: @Composable (account: SavingsAccount, snapshot: AssetSnapshot, trendPoints: List<StatisticsPoint>,
        onOpenAccount: (Long) -> Unit, onOpenCash: (Long, Long) -> Unit, onEditBalance: (Long, Long) -> Unit,
        onOpenDeposits: (Long) -> Unit, onOpenInvestments: (Long) -> Unit, modifier: Modifier) -> Unit,
    /** One day's changes in one card, newest first. */
    val dayGroup: @Composable (date: LocalDate, entries: List<CashEntry>, showSubAccount: Boolean, onOpen: (CashEntry) -> Unit) -> Unit,
    val emptyMonth: @Composable (modifier: Modifier) -> Unit,
    /** A credit card's changes by billing cycle or by month; [byCycle] is the one shown. */
    val ledgerViewSwitch: @Composable (byCycle: Boolean, onChange: (Boolean) -> Unit) -> Unit,
    /** A billing cycle's name: its dates, marked when [current] (the cycle today is in). */
    val cycleLabel: @Composable (cycle: CreditCycle, current: Boolean, today: LocalDate) -> String,
    /** The shown cycle's spending, refunds and repayments, above its changes. */
    val cycleTotals: @Composable (totals: CreditCycleTotals, account: CashAccount, modifier: Modifier) -> Unit,
    val emptyCycle: @Composable (modifier: Modifier) -> Unit
)
