package dev.valnook.feature.bills

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.money.DecimalRules

@Composable
fun RecurringBillDetailScreen(
    vm: RecurringBillDetailViewModel,
    onEdit: (Long) -> Unit,
    onOpenBill: (Long) -> Unit,
    onDeleted: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    LaunchedEffect(state.deleted) { if (state.deleted) onDeleted() }
    if (!state.loaded) {
        PageLoading()
        return
    }
    val item = state.item
    if (item == null) {
        if (!state.deleted) PageMessage(stringResource(R.string.recurring_unavailable))
        return
    }
    var confirmResume by remember { mutableStateOf(false) }
    var confirmSkip by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val account = item.cashAccountId?.let(state.accounts::get)
    val toAccount = item.toCashAccountId?.let(state.accounts::get)
    val cat = item.categoryId?.let(state.categories::get)
    val sub = item.subCategoryId?.let(state.categories::get)
    val reason = recurringReasonText(item, state.categories, account?.currency?.code, state.todayEpochDay)

    LazyColumn(
        Modifier.fillMaxSize().testTag("recurring-detail"),
        contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        item(key = "info") {
            DetailInfoCard(item, account?.label(), toAccount?.label(), cat?.let { categoryName(it) },
                sub?.let { categoryName(it) }, reason, locale)
        }
        item(key = "actions") {
            RecurringDetailActions(
                item = item,
                cat = cat,
                sub = sub,
                busy = state.busy,
                error = state.error,
                onEdit = { onEdit(item.id) },
                onPause = vm::pause,
                onResume = { confirmResume = true },
                onSkip = { confirmSkip = true },
                onDelete = { confirmDelete = true },
            )
        }
        item(key = "bills-header") {
            Text(
                stringResource(R.string.recurring_recorded_bills),
                Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        if (state.bills.isEmpty()) {
            item(key = "bills-empty") {
                Text(
                    stringResource(R.string.recurring_no_bills),
                    Modifier.padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            item(key = "bills-card") {
                RecordedBillsCard(state.bills, state.categories, onOpenBill)
            }
        }
    }

    RecurringDetailDialogs(
        item = item,
        todayEpochDay = state.todayEpochDay,
        locale = locale,
        confirmResume = confirmResume,
        confirmSkip = confirmSkip,
        confirmDelete = confirmDelete,
        onDismissResume = { confirmResume = false },
        onDismissSkip = { confirmSkip = false },
        onDismissDelete = { confirmDelete = false },
        onResume = vm::resume,
        onSkip = vm::skipNext,
        onDelete = vm::delete,
    )
}

@Composable
private fun RecurringDetailActions(
    item: RecurringBill,
    cat: dev.valnook.domain.model.BillCategory?,
    sub: dev.valnook.domain.model.BillCategory?,
    busy: Boolean,
    error: dev.valnook.domain.model.ErrorCode?,
    onEdit: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSkip: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        ErrorMessage(error?.name)
        val accountDeleted = item.state == RecurringState.PAUSED && item.pauseReason == RecurringPauseReason.ACCOUNT_DELETED
        val categoryDeleted = item.state == RecurringState.PAUSED && item.pauseReason == RecurringPauseReason.CATEGORY_DELETED
        if (accountDeleted) {
            PrimaryButton(stringResource(R.string.recurring_choose_account), onEdit,
                Modifier.fillMaxWidth().testTag("recurring-edit"))
        } else {
            SecondaryButton(stringResource(R.string.bill_edit), onEdit,
                Modifier.fillMaxWidth().testTag("recurring-edit"))
        }
        if (item.state == RecurringState.ACTIVE) {
            SecondaryButton(stringResource(R.string.recurring_pause), onPause,
                Modifier.fillMaxWidth().testTag("recurring-pause"), enabled = !busy)
        }
        if (item.state == RecurringState.PAUSED && !accountDeleted) {
            val resumeLabel = if (categoryDeleted) {
                val targetCat = (sub ?: cat)?.let { categoryName(it) }.orEmpty()
                stringResource(R.string.recurring_resume_with_category, targetCat)
            } else {
                stringResource(R.string.recurring_resume)
            }
            SecondaryButton(resumeLabel, onResume,
                Modifier.fillMaxWidth().testTag("recurring-resume"), enabled = !busy)
        }
        if (item.state != RecurringState.ENDED) {
            SecondaryButton(stringResource(R.string.recurring_skip_next), onSkip,
                Modifier.fillMaxWidth().testTag("recurring-skip"), enabled = !busy)
        }
        DangerButton(stringResource(R.string.bill_delete), onDelete,
            Modifier.fillMaxWidth().testTag("recurring-delete"), enabled = !busy)
    }
}

@Composable
private fun RecordedBillsCard(
    bills: List<dev.valnook.domain.model.Bill>,
    categories: Map<Long, dev.valnook.domain.model.BillCategory>,
    onOpenBill: (Long) -> Unit,
) {
    GlassCard {
        bills.forEachIndexed { index, bill ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpenBill(bill.id) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(billName(bill, categories), maxLines = 1)
                    Text(
                        LocalLedgerZone.current.let { zone ->
                            java.time.Instant.ofEpochMilli(bill.occurredAtMs).atZone(zone).toLocalDate().toString()
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "${DecimalRules.format_display(bill.paidMinor, bill.currency.fraction_digits)} ${bill.currency.code}",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
            if (index < bills.lastIndex) FormDivider()
        }
    }
}

@Composable
private fun RecurringDetailDialogs(
    item: RecurringBill,
    todayEpochDay: Long,
    locale: java.util.Locale,
    confirmResume: Boolean,
    confirmSkip: Boolean,
    confirmDelete: Boolean,
    onDismissResume: () -> Unit,
    onDismissSkip: () -> Unit,
    onDismissDelete: () -> Unit,
    onResume: () -> Unit,
    onSkip: () -> Unit,
    onDelete: () -> Unit,
) {
    if (confirmResume) {
        val next = RecurringSchedule.firstOnOrAfter(item.rule, item.nextIndex, todayEpochDay)
        val nextStr = next?.let { formatRecurringDate(it.epochDay, locale) } ?: "—"
        ValnookDialog(
            onDismissRequest = onDismissResume,
            title = { Text(stringResource(R.string.recurring_resume_title)) },
            text = { Text(stringResource(R.string.recurring_resume_message, nextStr)) },
            confirmButton = {
                TextButton({ onDismissResume(); onResume() }) { Text(stringResource(R.string.recurring_resume)) }
            },
            dismissButton = { TextButton(onDismissResume) { Text(stringResource(R.string.bill_cancel)) } },
        )
    }
    if (confirmSkip) {
        val cur = RecurringSchedule.occurrenceAt(item.rule, item.nextIndex)
        val after = RecurringSchedule.occurrenceAt(item.rule, item.nextIndex + 1)
        val curStr = cur?.let { formatRecurringDate(it.epochDay, locale) } ?: "—"
        val msg = if (after != null) {
            stringResource(R.string.recurring_skip_message, curStr, formatRecurringDate(after.epochDay, locale))
        } else {
            stringResource(R.string.recurring_skip_last_message, curStr)
        }
        ValnookDialog(
            onDismissRequest = onDismissSkip,
            title = { Text(stringResource(R.string.recurring_skip_title)) },
            text = { Text(msg) },
            confirmButton = {
                TextButton({ onDismissSkip(); onSkip() }) { Text(stringResource(R.string.recurring_skip)) }
            },
            dismissButton = { TextButton(onDismissSkip) { Text(stringResource(R.string.bill_cancel)) } },
        )
    }
    if (confirmDelete) {
        val msg = if (item.recordedCount > 0) {
            pluralStringResource(R.plurals.recurring_delete_with_bills, item.recordedCount, item.recordedCount)
        } else {
            stringResource(R.string.recurring_delete_empty)
        }
        ValnookDialog(
            onDismissRequest = onDismissDelete,
            title = { Text(stringResource(R.string.recurring_delete_title)) },
            text = { Text(msg) },
            confirmButton = {
                TextButton({ onDismissDelete(); onDelete() }) {
                    Text(stringResource(R.string.bill_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onDismissDelete) { Text(stringResource(R.string.bill_cancel)) } },
        )
    }
}

@Composable
private fun DetailInfoCard(
    item: RecurringBill,
    accountLabel: String?,
    toAccountLabel: String?,
    catLabel: String?,
    subLabel: String?,
    reason: String,
    locale: java.util.Locale,
) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(item.name, style = MaterialTheme.typography.titleLarge)
            Text(
                "${DecimalRules.format_display(item.amountMinor, item.currency.fraction_digits)} ${item.currency.code}",
                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
            )
            if (reason.isNotEmpty()) {
                Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            DetailRow(stringResource(R.string.recurring_section_repeat)) { Text(repeatRuleText(item.rule, locale)) }
            DetailRow(stringResource(R.string.recurring_ends)) { Text(repeatEndText(item.rule, locale)) }
            DetailRow(stringResource(R.string.recurring_time)) { Text(formatRecurringTime(item.rule.timeMinutes)) }
            if (item.nextDueEpochDay != null && item.state == RecurringState.ACTIVE) {
                DetailRow(stringResource(R.string.recurring_coming_up)) {
                    Text(formatRecurringDate(item.nextDueEpochDay!!, locale))
                }
            }
            DetailRow(
                pluralStringResource(
                    R.plurals.recurring_recorded_count,
                    item.recordedCount,
                    item.recordedCount,
                ),
            ) {
                Text(
                    if (item.rule.endCount != null) {
                        stringResource(R.string.recurring_progress, item.nextIndex.coerceAtMost(item.rule.endCount!!), item.rule.endCount!!)
                    } else "${item.recordedCount}",
                )
            }
            val accText = when {
                item.type == BillType.TRANSFER -> listOfNotNull(accountLabel, toAccountLabel).joinToString(" → ")
                accountLabel != null -> accountLabel
                else -> stringResource(R.string.bill_no_account)
            }
            DetailRow(stringResource(R.string.bill_account)) { Text(accText) }
            if (catLabel != null) {
                val full = if (subLabel != null) "$catLabel · $subLabel" else catLabel
                DetailRow(stringResource(R.string.bill_category)) { Text(full) }
            }
            if (item.note.isNotBlank()) {
                DetailRow(stringResource(R.string.bill_note)) { Text(item.note) }
            }
        }
    }
}
