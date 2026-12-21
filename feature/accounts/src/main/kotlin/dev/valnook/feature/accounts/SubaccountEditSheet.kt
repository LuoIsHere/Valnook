package dev.valnook.feature.accounts

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.Currency
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Edits one subaccount of the draft. Typing goes straight into the draft, so closing the panel keeps it; the
 * toolbar's save still saves everything at once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubaccountEditSheet(row: CashAccountRowDraft, state: AccountEditUiState, editable: Boolean,
    vm: AccountEditViewModel, onDelete: (Long) -> Unit, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun close() { scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() } }
    val errors = state.fieldErrors
    val first = errors.keys.firstOrNull()
    fun error(field: String) = errors["${row.key}:$field"]?.name
    fun attention(field: String) = first == "${row.key}:$field"
    val stacked = LocalDensity.current.fontScale > 1.3f
    ValnookBottomSheet(onDismiss, sheetState = sheetState, holdsCards = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("subaccount-sheet")
            .padding(horizontal = Space.md).padding(sheetBottomPadding(Space.lg)),
            verticalArrangement = Arrangement.spacedBy(Space.md)) {
            SheetHeader(row.nameInput.ifBlank { stringResource(R.string.account_new_subaccount) }) {
                TextButton(::close, Modifier.testTag("subaccount-sheet-done")) { Text(stringResource(R.string.account_sheet_done)) }
            }
            GlassCard {
                Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val types = listOf(BalanceAccountType.SAVINGS, BalanceAccountType.CREDIT)
                    CapsuleChoiceRow(types, row.type, { vm.changeRow(row.key, type = it) },
                        Modifier.fillMaxWidth().testTag("subaccount-type"),
                        enabled = editable && row.cashAccountId == null) { type ->
                        Text(stringResource(if (type == BalanceAccountType.CREDIT) R.string.account_type_credit
                            else R.string.account_type_savings), style = MaterialTheme.typography.labelLarge)
                    }
                    FilledField(stringResource(R.string.account_balance_name), row.nameInput, { vm.changeRow(row.key, name = it) },
                        enabled = editable, error = error("name"), requestAttention = attention("name"))
                    FilledField(stringResource(R.string.account_note), row.noteInput, { vm.changeRow(row.key, note = it) },
                        enabled = editable, placeholder = stringResource(R.string.account_optional),
                        error = error("note"), requestAttention = attention("note"))
                    SideBySide(stacked, 1.3f, {
                        CurrencyChoice(row.currency.code, { vm.changeRow(row.key, currency = Currency.of(it)) },
                            editable && !row.currencyLocked, Currency.options(interfaceLanguage())) { open ->
                            FilledChoiceField(stringResource(dev.valnook.core.designsystem.R.string.currency), row.currency.code,
                                open, enabled = editable && !row.currencyLocked)
                        }
                    }, {
                        FilledField(stringResource(R.string.account_balance), row.balanceInput, { vm.changeRow(row.key, balance = it) },
                            numeric = true, signed = true, enabled = editable,
                            error = error("balance"), requestAttention = attention("balance"))
                    })
                    if (row.type == BalanceAccountType.CREDIT) {
                        LimitSourceFields(row, state, editable, vm, { error(it) }, { attention(it) })
                        SideBySide(stacked, 1.4f, {
                            FilledField(stringResource(R.string.account_statement_day), row.statementDayInput,
                                { vm.changeRow(row.key, statementDay = it) }, numeric = true, enabled = editable,
                                error = error("statement"), requestAttention = attention("statement"))
                        }, {
                            FilledDropdownField(stringResource(R.string.account_due_rule), row.dueRuleType,
                                listOf("AFTER_STATEMENT_DAYS" to stringResource(R.string.account_due_after),
                                    "FIXED_DAY_OF_MONTH" to stringResource(R.string.account_due_fixed)),
                                { vm.changeRow(row.key, dueRuleType = it) }, enabled = editable)
                        })
                        // A new statement day re-splits the card's whole history, which can surprise on its statements.
                        if (row.statementDayChanged) Text(stringResource(R.string.account_statement_day_resplit),
                            Modifier.padding(horizontal = 4.dp).testTag("account-statement-day-resplit"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilledField(if (row.dueRuleType == "FIXED_DAY_OF_MONTH") stringResource(R.string.account_due_day)
                            else stringResource(R.string.account_due_days_after), row.dueRuleValueInput,
                            { vm.changeRow(row.key, dueRuleValue = it) }, numeric = true, enabled = editable,
                            error = error("due"), requestAttention = attention("due"))
                        SwitchRow(stringResource(R.string.account_statement_day_included), row.statementDayIncluded,
                            { vm.changeRow(row.key, statementDayIncluded = it) }, Modifier.testTag("account-statement-day-included"),
                            summary = stringResource(R.string.account_statement_day_included_hint), enabled = editable,
                            contentPadding = PaddingValues(vertical = 4.dp))
                    }
                    val switchPadding = PaddingValues(vertical = 4.dp)
                    FormSwitchRow(stringResource(R.string.account_show_cash), row.showOnAccountsPage,
                        { vm.changeRow(row.key, showOnAccountsPage = it) }, enabled = editable, contentPadding = switchPadding)
                    if (row.type == BalanceAccountType.SAVINGS) FormSwitchRow(stringResource(R.string.account_include_available),
                        row.includeInAvailableCash, { vm.changeRow(row.key, includeInAvailableCash = it) },
                        enabled = editable, contentPadding = switchPadding)
                }
            }
            val saved = row.cashAccountId
            if (saved != null) DangerButton({ onDelete(saved) }, Modifier.fillMaxWidth().testTag("account-delete-$saved"),
                enabled = editable) { Text(stringResource(R.string.account_delete_balance_account)) }
            else SecondaryButton({ vm.removeRow(row.key); onDismiss() }, Modifier.fillMaxWidth().testTag("subaccount-cancel"),
                enabled = editable) { Text(stringResource(R.string.account_cancel_balance_account)) }
        }
    }
}

/**
 * The limit source, from any main account; sources in other currencies only once shown. A source in another currency
 * asks for the ratio, typed as this card's limit or as the ratio, and shows what the other one comes to.
 */
@Composable
private fun LimitSourceFields(row: CashAccountRowDraft, state: AccountEditUiState, editable: Boolean,
    vm: AccountEditViewModel, error: (String) -> String?, attention: (String) -> Boolean) {
    val candidates = state.creditSources.filter { it.id != row.cashAccountId }
    val sourceOptions = listOf("" to stringResource(R.string.account_independent_limit)) + candidates
        .filter { state.showOtherCurrencies || it.currency.code == row.currency.code || it.id == row.limitSourceAccountId }
        .map { it.id.toString() to if (it.currency.code == row.currency.code) it.label else "${it.label} · ${it.currency.code}" }
    val otherCurrencies = state.showOtherCurrencies || candidates.any { it.currency.code != row.currency.code }
    // Showing other currencies only filters this list, so it sits at the top of the list and leaves it open.
    FilledDropdownField(stringResource(R.string.account_limit_source), row.limitSourceAccountId?.toString().orEmpty(),
        sourceOptions, { selected -> vm.changeRow(row.key,
            limitSourceAccountId = selected.toLongOrNull(), clearLimitSource = selected.isEmpty()) },
        Modifier.testTag("account-limit-source"), enabled = editable, menuHeader = if (!otherCurrencies) null else {
            {
                ValnookMenuItem(stringResource(R.string.account_limit_other_currencies),
                    { vm.showOtherCurrencies(!state.showOtherCurrencies) }, Modifier.testTag("account-limit-other-currencies"),
                    leading = { Checkbox(state.showOtherCurrencies, onCheckedChange = null) })
            }
        })
    val source = state.creditSources.firstOrNull { it.id == row.limitSourceAccountId }
    if (row.limitSourceAccountId == null) {
        FilledField(stringResource(R.string.account_credit_limit),
            row.creditLimitInput, { vm.changeRow(row.key, creditLimit = it) }, numeric = true, enabled = editable,
            error = error("limit"), requestAttention = attention("limit"))
        TempLimitFields(row, editable, vm, error, attention)
    } else if (source != null && source.currency.code != row.currency.code) {
        CapsuleChoiceRow(listOf(RATIO_BY_LIMIT, RATIO_BY_RATIO), row.ratioMode, { vm.changeRow(row.key, ratioMode = it) },
            Modifier.fillMaxWidth().testTag("account-ratio-mode"), enabled = editable) { mode ->
            Text(stringResource(if (mode == RATIO_BY_RATIO) R.string.account_limit_ratio_by_ratio
                else R.string.account_limit_ratio_by_limit), style = MaterialTheme.typography.labelLarge)
        }
        val hint = if (row.ratioMode == RATIO_BY_RATIO) {
            FilledField(stringResource(R.string.account_limit_ratio_field, row.currency.code, source.currency.code),
                row.ratioInput, { vm.changeRow(row.key, ratio = it) }, Modifier.testTag("account-ratio-input"),
                numeric = true, enabled = editable, error = error("ratio"), requestAttention = attention("ratio"))
            derivedLimitText(source, row.currency, row.limitRatioE8)?.let {
                stringResource(R.string.account_limit_derived, it, row.currency.code)
            }
        } else {
            FilledField(stringResource(R.string.account_limit_ratio_limit_field, row.currency.code), row.ratioLimitInput,
                { vm.changeRow(row.key, ratioLimit = it) }, Modifier.testTag("account-ratio-limit"), numeric = true,
                enabled = editable, error = error("ratio"), requestAttention = attention("ratio"))
            row.limitRatioE8?.let { creditLimitRatioText(row.currency, it, source.currency) }
        }
        if (hint != null) Text(hint, Modifier.padding(horizontal = 4.dp).testTag("account-ratio-hint"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TempLimitFields(
    row: CashAccountRowDraft,
    editable: Boolean,
    vm: AccountEditViewModel,
    error: (String) -> String?,
    attention: (String) -> Boolean,
) {
    var pickingEndDate by remember { mutableStateOf(false) }
    val today = LocalDate.now(LocalLedgerZone.current)
    FilledField(
        stringResource(R.string.account_temp_limit_delta),
        row.tempLimitDeltaInput,
        { vm.changeRow(row.key, tempLimitDelta = it) },
        Modifier.testTag("account-temp-limit-delta"),
        numeric = true,
        enabled = editable,
        placeholder = stringResource(R.string.account_optional),
        error = error("tempLimit"),
        requestAttention = attention("tempLimit"),
    )
    val endLabel = row.tempLimitEndEpochDay?.let { LocalDate.ofEpochDay(it).toString() }
        ?: stringResource(R.string.account_temp_limit_pick_date)
    FilledChoiceField(
        stringResource(R.string.account_temp_limit_end_date),
        endLabel,
        { if (editable) pickingEndDate = true },
        Modifier.testTag("account-temp-limit-end-date"),
        enabled = editable,
    )
    if (error("tempLimitEnd") != null) {
        Text(
            stringResource(R.string.account_temp_limit_pick_date),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (row.tempLimitDeltaInput.isNotBlank() || row.tempLimitEndEpochDay != null) {
        TextButton(
            { vm.changeRow(row.key, clearTempLimit = true) },
            Modifier.testTag("account-temp-limit-clear"),
            enabled = editable,
        ) { Text(stringResource(R.string.account_temp_limit_clear)) }
    }
    if (pickingEndDate) {
        val initialDay = row.tempLimitEndEpochDay ?: today.toEpochDay()
        val initialMs = LocalDate.ofEpochDay(initialDay).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMs)
        DatePickerDialog(
            onDismissRequest = { pickingEndDate = false },
            confirmButton = {
                TextButton({
                    pickerState.selectedDateMillis?.let { millis ->
                        val picked = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                        vm.changeRow(row.key, tempLimitEndEpochDay = picked.toEpochDay())
                    }
                    pickingEndDate = false
                }) { Text(stringResource(R.string.account_sheet_done)) }
            },
            dismissButton = {
                TextButton({ pickingEndDate = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        ) { DatePicker(pickerState) }
    }
}

/** Two inputs on one line, or one under the other when large text would squeeze them. */
@Composable
private fun SideBySide(stacked: Boolean, secondWeight: Float, first: @Composable () -> Unit, second: @Composable () -> Unit) {
    if (stacked) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { first(); second() }
    else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { first() }
        Box(Modifier.weight(secondWeight)) { second() }
    }
}
