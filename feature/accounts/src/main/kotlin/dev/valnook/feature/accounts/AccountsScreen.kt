package dev.valnook.feature.accounts

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditBillingFocus
import dev.valnook.domain.calculation.CreditLimitCalculator
import java.time.LocalDate

@Composable private fun totalText(total: ConvertedTotal): String = total.currency?.let {
    DecimalRules.format_display(total.amount, it.fraction_digits) + " " + it.code
} ?: stringResource(R.string.accounts_set_base_currency)

@Composable private fun missingText(total: ConvertedTotal): String {
    // Currencies without any rate are named together in one reason.
    val rates = total.missing.filter { it.kind == MissingKind.EXCHANGE_RATE }.mapNotNull { it.currencyCode }.distinct().sorted()
    val rateText = if (rates.isEmpty()) null else stringResource(R.string.accounts_missing_rate, rates.joinToString(", "))
    return (total.missing.mapNotNull {
        when (it.kind) {
            MissingKind.BASE_CURRENCY -> stringResource(R.string.accounts_missing_base)
            MissingKind.EXCHANGE_RATE -> null
            MissingKind.CURRENT_COST -> stringResource(R.string.accounts_missing_current_cost)
            MissingKind.HISTORICAL_COST -> stringResource(R.string.accounts_missing_historical_cost)
            MissingKind.INVALID_HISTORY -> stringResource(R.string.accounts_invalid_history)
        }
    } + listOfNotNull(rateText)).distinct().joinToString(" · ")
}

@Composable fun AccountsScreen(vm: AccountsViewModel, onOpen: (Long) -> Unit,
    onOpenCash: (Long, Long) -> Unit = { _, _ -> }, onOpenDeposits: (Long) -> Unit = {},
    onOpenInvestments: (Long) -> Unit = {}, header: @Composable () -> Unit = {}) {
    val state by vm.state.collectAsStateWithLifecycle()
    when (val current = state) {
        AccountsState.Loading -> PageLoading()
        AccountsState.Failed -> PageFailure(stringResource(R.string.accounts_load_failed), vm::reload)
        is AccountsState.Ready -> AccountsContent(current.overview, onOpen, current.snapshot,
            onOpenCash, onOpenDeposits, onOpenInvestments, header, vm::toggleGroup)
    }
}
@Composable fun AccountsContent(overview: AssetOverview, onOpen: (Long) -> Unit,
    snapshot: AssetSnapshot? = null, onOpenCash: (Long, Long) -> Unit = { _, _ -> },
    onOpenDeposits: (Long) -> Unit = {}, onOpenInvestments: (Long) -> Unit = {}, header: @Composable () -> Unit = {},
    onToggleGroup: (AccountGroup) -> Unit = {}) {
    var expandedId by rememberSaveable { mutableStateOf<Long?>(null) }
    LazyColumn(Modifier.fillMaxSize().testTag("accounts-list"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(0.dp)) {
        item("month-trend") { header() }
        if (overview.accounts.isEmpty()) item { EmptyState(stringResource(R.string.accounts_empty)) }
        val groups = snapshot?.groups.orEmpty()
        // Rows of a collapsed group stay in the list so folding can animate like an account's own expansion.
        val accountItems: LazyListScope.(List<AccountAssets>, Boolean) -> Unit = { rows, visible ->
            items(rows, key = { it.account.id }) { row ->
                AnimatedVisibility(visible, enter = expandVertically(tween(140)) + fadeIn(tween(90)),
                    exit = shrinkVertically(tween(120)) + fadeOut(tween(80))) {
                    AccountOverviewItem(row, snapshot, expandedId == row.account.id,
                        { expandedId = if (expandedId == row.account.id) null else row.account.id },
                        onOpen, onOpenCash, onOpenDeposits, onOpenInvestments)
                }
            }
        }
        // With only the default group the page stays a flat list; empty groups are left out.
        if (!hasCustomGroups(groups)) accountItems(overview.accounts, true)
        else sectionsOf(groups, overview.accounts) { it.account.groupId }.filter { it.items.isNotEmpty() }.forEach { section ->
            item(key = "group-${section.group.id}") {
                AccountGroupHeader(section.group, AssetValuation.sum(section.items.map { it.total }, overview.total.currency)) {
                    onToggleGroup(section.group)
                }
            }
            accountItems(section.items, !section.group.collapsed)
        }
    }
}

@Composable private fun AccountGroupHeader(group: AccountGroup, total: ConvertedTotal, onToggle: () -> Unit) {
    val expansion = stringResource(if (group.collapsed) dev.valnook.core.designsystem.R.string.state_collapsed
        else dev.valnook.core.designsystem.R.string.state_expanded)
    Row(Modifier.fillMaxWidth().padding(top = Space.md).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .testTag("accounts-group-${group.id}").clickable(role = Role.Button, onClick = onToggle)
        .semantics { stateDescription = expansion },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        Text(accountGroupName(group), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(totalText(total), Modifier.testTag("accounts-group-total-${group.id}"),
            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"), color = amountColor(total))
        ExpansionChevron(!group.collapsed)
    }
}

@Composable private fun AccountOverviewItem(row: AccountAssets, snapshot: AssetSnapshot?, isExpanded: Boolean,
    onToggleExpanded: () -> Unit, onOpen: (Long) -> Unit, onOpenCash: (Long, Long) -> Unit,
    onOpenDeposits: (Long) -> Unit, onOpenInvestments: (Long) -> Unit) {
    val cashRows = snapshot?.cash?.filter { it.account_id == row.account.id }.orEmpty()
    val depositCount = snapshot?.deposits?.count { it.account_id == row.account.id && !it.closed } ?: 0
    val investmentCount = snapshot?.positions?.count { it.account_id == row.account.id && it.holding_quantity_e8 > 0 } ?: 0
    Column(Modifier.fillMaxWidth().padding(vertical = Space.sm), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.fillMaxWidth().testTag("account-header-${row.account.id}").padding(vertical = 4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val name: @Composable () -> Unit = {
                    val expansion = stringResource(if (isExpanded) dev.valnook.core.designsystem.R.string.state_expanded
                        else dev.valnook.core.designsystem.R.string.state_collapsed)
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                        .testTag("account-toggle-${row.account.id}")
                        .clickable(role = Role.Button, onClick = onToggleExpanded)
                        .semantics { stateDescription = expansion },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AccountAvatar(row.account.icon.symbol, row.account.icon.imageKey, size = 32.dp)
                        AccountName(row.account.name, MaterialTheme.typography.titleMedium,
                            Modifier.weight(1f, fill = false))
                        ExpansionChevron(isExpanded)
                    }
                }
                val amount: @Composable () -> Unit = {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                        .testTag("account-total-${row.account.id}").clickable(role = Role.Button) { onOpen(row.account.id) },
                        contentAlignment = Alignment.CenterEnd) {
                    Text(totalText(row.total),
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings="tnum"),
                        color = amountColor(row.total), textAlign = TextAlign.End)
                    }
                }
                if (maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f) {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                        name()
                        amount()
                    }
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1.3f)) { name() }
                    Box(Modifier.weight(1f)) { amount() }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(row.account.note, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.accounts_available_cash, totalText(row.availableCash)), Modifier.weight(1.3f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!row.total.complete) HintMessage(stringResource(R.string.accounts_partial_summary, missingText(row.total)))
        AnimatedVisibility(isExpanded, enter = expandVertically(tween(140)) + fadeIn(tween(90)),
            exit = shrinkVertically(tween(120)) + fadeOut(tween(80))) {
            Column(Modifier.fillMaxWidth().padding(start = Space.sm), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                cashRows.filter { it.showOnAccountsPage }.forEach { cash ->
                    BalanceAccountNativeRow(cash, snapshot?.cash.orEmpty(), "account-cash-${cash.id}") {
                        onOpenCash(row.account.id, cash.id)
                    }
                }
                if (cashRows.isEmpty()) Text(stringResource(R.string.accounts_no_cash),
                    Modifier.padding(vertical = Space.sm), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (row.account.showDepositSummary) AccountSummaryRow(stringResource(R.string.accounts_deposit_count, depositCount), row.depositValue) {
                    onOpenDeposits(row.account.id)
                }
                if (row.account.showInvestmentSummary) AccountSummaryRow(stringResource(R.string.accounts_investment_count, investmentCount), row.investmentValue) {
                    onOpenInvestments(row.account.id)
                }
            }
        }
    }
}

/** Current asset composition; independent of the historical chart selection. */
@Composable fun AccountOverviewSummary(vm: AccountsViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    when (val current = state) {
        AccountsState.Loading -> Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        AccountsState.Failed -> TextButton(vm::reload) { Text(stringResource(R.string.accounts_load_failed)) }
        is AccountsState.Ready -> AssetSummaryCard(current.overview, current.snapshot)
    }
}

@Composable private fun AssetSummaryCard(overview: AssetOverview, snapshot: AssetSnapshot?) {
            GlassCard(Modifier.testTag("statistics-summary"), prominent = true) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.accounts_total_assets), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(totalText(overview.total), style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings="tnum"),
                    color = amountColor(overview.total))
                val metrics = buildList {
                    add(stringResource(R.string.accounts_cash) to overview.availableCash)
                    add(stringResource(R.string.accounts_investments) to overview.investmentValue)
                    add(stringResource(R.string.accounts_deposits) to overview.depositValue)
                    if (overview.creditBalance.amount.signum() != 0 ||
                        snapshot?.cash?.any { it.type == BalanceAccountType.CREDIT } == true)
                        add(stringResource(R.string.accounts_credit_balance) to overview.creditBalance)
                }
                MetricGrid(metrics.size) { index ->
                    val (label, total) = metrics[index]
                    SummaryMetric(label, totalText(total))
                }
                if (!overview.total.complete) HintMessage(stringResource(R.string.accounts_summary_incomplete, missingText(overview.total)))
            }
            }
}

@Composable private fun amountColor(total: ConvertedTotal) =
    if (total.amount.signum() < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

/** Centred in its 48dp like the deposit and investment rows below, so the list keeps one rhythm. */
@Composable private fun BalanceAccountNativeRow(account: CashAccount, allAccounts: List<CashAccount>, tag: String,
    onClick: () -> Unit) {
    val todayEpochDay = LocalDate.now(dev.valnook.designsystem.LocalLedgerZone.current).toEpochDay()
    val summary = if (account.type != BalanceAccountType.CREDIT) null else remember(account.id, account.revision, allAccounts, todayEpochDay) {
        runCatching { CreditLimitCalculator.calculate(account.id, allAccounts, todayEpochDay) }.getOrNull()
    }
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .testTag(tag).clickable(role = Role.Button, onClick = onClick).padding(vertical = Space.sm),
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(account.name.ifBlank { account.currency.code }, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (account.type == BalanceAccountType.CREDIT) stringResource(R.string.account_type_credit)
                        else stringResource(R.string.account_type_savings), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // A limit shared with other cards, in this main account or another.
                    if (summary != null && summary.sharedWithCount > 0) Text(stringResource(
                        dev.valnook.core.designsystem.R.string.credit_limit_shared_tag), Modifier.testTag("$tag-shared"),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                if (account.note.isNotBlank()) Text(account.note, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val amount = DecimalRules.format_display(account.balance_minor, account.currency.fraction_digits) + " " + account.currency.code
            Text(amount, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings="tnum"),
                color = if (account.type == BalanceAccountType.CREDIT) MaterialTheme.colorScheme.onSurface
                    else if (account.balance_minor < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            RowChevron()
        }
        if (account.type == BalanceAccountType.CREDIT) {
            val today = LocalDate.now(dev.valnook.designsystem.LocalLedgerZone.current)
            val billing = account.creditProfile?.let { profile ->
                remember(profile, today) {
                    runCatching { CreditBillingCalendar.calculate(today, profile.statementDay, profile.dueRule) }.getOrNull()
                }
            }
            if (summary != null) {
                val scale = account.currency.fraction_digits
                CreditLimitProgress(summary.usedLimitMinor.toDouble(), summary.totalLimitMinor.toDouble())
                val used = DecimalRules.format_display(summary.usedLimitMinor.longValueExact(), scale)
                val limit = DecimalRules.format_display(summary.totalLimitMinor.longValueExact(), scale)
                Text(stringResource(R.string.account_credit_usage, used, limit, account.currency.code),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                creditTempLimitText(summary, account.currency, todayEpochDay)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (summary.overLimitMinor.signum() > 0) Text(stringResource(R.string.account_credit_over_limit,
                    DecimalRules.format_display(summary.overLimitMinor.longValueExact(), scale), account.currency.code),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                creditLimitConversionNote(summary)?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (billing != null) Text(creditBillingText(billing.daysRemaining, billing.focus == CreditBillingFocus.DUE), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun AccountSummaryRow(label: String, total: ConvertedTotal, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClick = onClick).padding(vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(totalText(total), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings="tnum"),
            color = amountColor(total))
        RowChevron()
    }
}
