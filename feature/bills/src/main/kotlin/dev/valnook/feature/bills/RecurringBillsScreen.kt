package dev.valnook.feature.bills

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.money.DecimalRules
import java.math.RoundingMode

@Composable
fun RecurringBillsScreen(
    vm: RecurringBillsViewModel,
    onOpen: (Long) -> Unit,
    onNew: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    if (!state.loaded) {
        PageLoading()
        return
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().testTag("recurring-list"),
            contentPadding = pageContentPadding(),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            state.monthly?.let { monthly ->
                item(key = "summary") {
                    MonthlySummaryCard(monthly)
                }
            }
            if (state.active.isEmpty() && state.paused.isEmpty() && state.ended.isEmpty()) {
                item(key = "empty") {
                    EmptyState(stringResource(R.string.recurring_empty))
                }
            } else {
                if (state.active.isNotEmpty()) {
                    item(key = "group-active") {
                        RecurringGroupCard(
                            title = stringResource(R.string.recurring_group_active),
                            items = state.active,
                            state = state,
                            locale = locale,
                            onOpen = onOpen,
                        )
                    }
                }
                if (state.paused.isNotEmpty()) {
                    item(key = "group-paused") {
                        RecurringGroupCard(
                            title = stringResource(R.string.recurring_group_paused),
                            items = state.paused,
                            state = state,
                            locale = locale,
                            onOpen = onOpen,
                        )
                    }
                }
                if (state.ended.isNotEmpty()) {
                    item(key = "group-ended") {
                        RecurringGroupCard(
                            title = stringResource(R.string.recurring_group_ended),
                            items = state.ended,
                            state = state,
                            locale = locale,
                            onOpen = onOpen,
                        )
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = onNew,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = LocalPageBottomSpace.current + 16.dp)
                .testTag("recurring-add"),
        ) {
            FaIcon(FaIcons.plus, stringResource(R.string.recurring_new), Modifier.size(18.dp))
        }
    }
}

@Composable
private fun MonthlySummaryCard(monthly: RecurringMonthlyTotals) {
    val base = monthly.base
    val fmt: (java.math.BigDecimal) -> String = { value ->
        if (base == null) "—" else {
            val scaled = value.setScale(base.fraction_digits, RoundingMode.HALF_UP)
                .movePointRight(base.fraction_digits).longValueExact()
            "${DecimalRules.format_display(scaled, base.fraction_digits)} ${base.code}"
        }
    }
    GlassCard(Modifier.fillMaxWidth().testTag("recurring-summary")) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            Text(stringResource(R.string.recurring_per_month), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.recurring_per_month_summary, fmt(monthly.expense), fmt(monthly.income)),
                style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
            )
            Text(
                stringResource(R.string.recurring_per_month_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (monthly.partial) {
                Text(
                    stringResource(R.string.bills_totals_partial),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RecurringGroupCard(
    title: String,
    items: List<RecurringBill>,
    state: RecurringBillsState,
    locale: java.util.Locale,
    onOpen: (Long) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        GlassCard {
            items.forEachIndexed { index, item ->
                RecurringRow(item, state, locale, onClick = { onOpen(item.id) }, showDivider = index < items.lastIndex)
            }
        }
    }
}

@Composable
private fun RecurringRow(
    item: RecurringBill,
    state: RecurringBillsState,
    locale: java.util.Locale,
    onClick: () -> Unit,
    showDivider: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val cat = (item.subCategoryId ?: item.categoryId)?.let(state.categories::get)
    val account = item.cashAccountId?.let(state.accounts::get)
    val reason = recurringReasonText(item, state.categories, account?.currency?.code, state.todayEpochDay)
    val amountText = "${DecimalRules.format_display(item.amountMinor, item.currency.fraction_digits)} ${item.currency.code}"
    val accountText = when {
        item.type == BillType.TRANSFER -> stringResource(R.string.bill_transfer)
        account != null -> account.label()
        else -> stringResource(R.string.bill_no_account)
    }
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).testTag("recurring-row-${item.id}")) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            if (item.type == BillType.TRANSFER) CategoryIcon("repeat", "grey", size = 36.dp)
            else CategoryIcon(cat?.iconKey ?: "circle-question", cat?.colorKey ?: "grey", size = 36.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                Text(
                    "${repeatRuleText(item.rule, locale)} · $accountText",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(amountText, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
                val right = when {
                    reason.isNotEmpty() -> reason
                    item.state == RecurringState.ACTIVE && item.nextDueEpochDay != null ->
                        stringResource(R.string.recurring_next_date, formatRecurringDate(item.nextDueEpochDay!!, locale))
                    else -> ""
                }
                if (right.isNotEmpty()) {
                    Text(
                        right,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (
                            (item.state == RecurringState.PAUSED && item.pauseReason != null &&
                                item.pauseReason != RecurringPauseReason.USER) ||
                            item.waitingCount(state.todayEpochDay) > 0
                        ) {
                            colors.error
                        } else {
                            colors.onSurfaceVariant
                        },
                    )
                }
            }
        }
        if (showDivider) FormDivider()
    }
}
