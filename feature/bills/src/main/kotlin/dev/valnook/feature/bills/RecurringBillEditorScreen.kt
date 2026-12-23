package dev.valnook.feature.bills

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.repository.BillAccountChoice
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

@Composable
fun RecurringBillEditorScreen(
    vm: RecurringBillEditorViewModel,
    onDone: () -> Unit,
    onManageCategories: (() -> Unit)? = null,
    onManageTags: (() -> Unit)? = null,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    LaunchedEffect(state.saved) { if (state.saved) onDone() }
    if (!state.loaded) {
        PageLoading()
        return
    }
    var pickingAccount by remember { mutableStateOf<String?>(null) }
    var tagsOpen by rememberSaveable { mutableStateOf(false) }
    var dateTarget by remember { mutableStateOf<String?>(null) }
    var timeOpen by remember { mutableStateOf(false) }
    val f = state.form
    val accounts = remember(state.accounts) { state.accounts.associateBy { it.cashAccountId } }

    LazyColumn(
        Modifier.fillMaxSize().testTag("recurring-editor"),
        contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        if (state.editing) {
            item(key = "edit-notice") { HintMessage(stringResource(R.string.recurring_edit_notice)) }
        }
        item(key = "basics") {
            BasicsSection(state, accounts, locale, vm, { pickingAccount = it }, { tagsOpen = true })
        }
        if (f.type != BillType.TRANSFER) {
            item(key = "categories") {
                GlassCard {
                    Column(Modifier.padding(12.dp)) {
                        CategoryGrid(
                            categories = state.categories,
                            kind = if (f.type == BillType.INCOME) BillCategoryKind.INCOME else BillCategoryKind.EXPENSE,
                            selectedCategoryId = f.categoryId,
                            selectedSubCategoryId = f.subCategoryId,
                            onSelect = { catId, subId -> vm.updateForm { copy(categoryId = catId, subCategoryId = subId) } },
                            onManageCategories = onManageCategories,
                        )
                    }
                }
            }
        }
        item(key = "repeat") {
            RepeatSection(state, vm, locale, { dateTarget = it }, { timeOpen = true })
        }
        item(key = "save") {
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                state.errorTextRes?.let { HintMessage(stringResource(it), isError = true) }
                state.errorCode?.let { ErrorMessage(it.name) }
                PrimaryButton(
                    stringResource(if (state.editing) R.string.bill_save else R.string.bill_confirm),
                    vm::save,
                    Modifier.fillMaxWidth().testTag("recurring-save"),
                    enabled = !state.saving,
                )
            }
        }
    }

    EditorDialogs(
        state = state,
        vm = vm,
        pickingAccount = pickingAccount,
        onDismissAccount = { pickingAccount = null },
        tagsOpen = tagsOpen,
        onDismissTags = { tagsOpen = false },
        onManageTags = onManageTags,
        dateTarget = dateTarget,
        onDismissDate = { dateTarget = null },
        timeOpen = timeOpen,
        onDismissTime = { timeOpen = false },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorDialogs(
    state: RecurringEditorState,
    vm: RecurringBillEditorViewModel,
    pickingAccount: String?,
    onDismissAccount: () -> Unit,
    tagsOpen: Boolean,
    onDismissTags: () -> Unit,
    onManageTags: (() -> Unit)?,
    dateTarget: String?,
    onDismissDate: () -> Unit,
    timeOpen: Boolean,
    onDismissTime: () -> Unit,
) {
    val f = state.form
    pickingAccount?.let { target ->
        BillAccountPicker(
            accounts = state.accounts,
            selected = if (target == "to") f.toCashAccountId else f.cashAccountId,
            option = if (target == "own") PickerOption.NO_ACCOUNT else PickerOption.EXTERNAL,
            optionSelected = when (target) {
                "own" -> f.cashAccountId == null
                "from" -> f.transferKind == TransferKind.FROM_EXTERNAL
                else -> f.transferKind == TransferKind.TO_EXTERNAL
            },
            onPick = { id ->
                vm.updateForm {
                    when (target) {
                        "own" -> copy(cashAccountId = id)
                        "from" -> copy(
                            cashAccountId = id,
                            transferKind = if (id == null) TransferKind.FROM_EXTERNAL
                            else if (toCashAccountId == null) TransferKind.TO_EXTERNAL else TransferKind.INTERNAL,
                        )
                        else -> copy(
                            toCashAccountId = id,
                            transferKind = if (id == null) TransferKind.TO_EXTERNAL
                            else if (cashAccountId == null) TransferKind.FROM_EXTERNAL else TransferKind.INTERNAL,
                        )
                    }
                }
                onDismissAccount()
            },
            onFavorites = {},
            onDismiss = onDismissAccount,
        )
    }
    if (tagsOpen) {
        BillTagSheet(
            tags = state.tags,
            selectedTags = state.selectedTags,
            tagBusy = state.tagBusy,
            tagError = state.tagError,
            onToggle = vm::toggleTag,
            onCreate = vm::createTag,
            onClearError = vm::clearTagError,
            onManageTags = onManageTags,
            onDismiss = onDismissTags,
        )
    }
    dateTarget?.let { target ->
        val initialDay = if (target == "end") f.endEpochDay ?: f.anchorEpochDay else f.anchorEpochDay
        val initialMs = LocalDate.ofEpochDay(initialDay).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMs)
        DatePickerDialog(
            onDismissRequest = onDismissDate,
            confirmButton = {
                TextButton({
                    pickerState.selectedDateMillis?.let { ms ->
                        val picked = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                        vm.updateForm { if (target == "end") copy(endEpochDay = picked) else copy(anchorEpochDay = picked) }
                    }
                    onDismissDate()
                }) { Text(stringResource(R.string.bill_done)) }
            },
            dismissButton = { TextButton(onDismissDate) { Text(stringResource(R.string.bill_cancel)) } },
        ) { DatePicker(pickerState) }
    }
    if (timeOpen) {
        val timeState = rememberTimePickerState(f.timeMinutes / 60, f.timeMinutes % 60, is24Hour = true)
        ValnookDialog(
            onDismissRequest = onDismissTime,
            title = { Text(stringResource(R.string.recurring_time)) },
            text = { TimePicker(timeState) },
            confirmButton = {
                TextButton({
                    vm.updateForm { copy(timeMinutes = timeState.hour * 60 + timeState.minute) }
                    onDismissTime()
                }) { Text(stringResource(R.string.bill_done)) }
            },
            dismissButton = { TextButton(onDismissTime) { Text(stringResource(R.string.bill_cancel)) } },
        )
    }
}

@Composable
private fun BasicsSection(
    state: RecurringEditorState,
    accounts: Map<Long, BillAccountChoice>,
    locale: Locale,
    vm: RecurringBillEditorViewModel,
    onPickAccount: (String) -> Unit,
    onOpenTags: () -> Unit,
) {
    val f = state.form
    GlassCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            GlassTextField(
                f.name,
                { vm.updateForm { copy(name = it.take(60)) } },
                stringResource(R.string.recurring_field_name),
                Modifier.fillMaxWidth().testTag("recurring-name"),
            )
            CapsuleChoiceRow(
                listOf(BillType.EXPENSE, BillType.INCOME, BillType.TRANSFER),
                f.type,
                { vm.updateForm { copy(type = it) } },
            ) {
                Text(stringResource(when (it) {
                    BillType.EXPENSE -> R.string.bill_expense
                    BillType.INCOME -> R.string.bill_income
                    else -> R.string.bill_transfer
                }))
            }
            Field(
                stringResource(R.string.bill_amount),
                f.amountText,
                { vm.updateForm { copy(amountText = it) } },
                numeric = true,
            )
            CurrencyChoice(
                selected = f.currencyCode,
                on_change = { vm.updateForm { copy(currencyCode = it) } },
                options = Currency.options(if (locale.language == "zh") "zh" else "en"),
            ) { open ->
                SecondaryButton(f.currencyCode, open, Modifier.fillMaxWidth())
            }
            if (f.type == BillType.TRANSFER) {
                val fromLabel = accounts[f.cashAccountId]?.label() ?: stringResource(R.string.bill_external_account)
                val toLabel = accounts[f.toCashAccountId]?.label() ?: stringResource(R.string.bill_external_account)
                SecondaryButton("${stringResource(R.string.bill_transfer_from)}: $fromLabel",
                    { onPickAccount("from") }, Modifier.fillMaxWidth())
                SecondaryButton("${stringResource(R.string.bill_transfer_to)}: $toLabel",
                    { onPickAccount("to") }, Modifier.fillMaxWidth())
            } else {
                SecondaryButton(
                    accounts[f.cashAccountId]?.label() ?: stringResource(R.string.bill_no_account),
                    { onPickAccount("own") },
                    Modifier.fillMaxWidth(),
                )
                SwitchRow(stringResource(R.string.bill_count_in_stats), f.countInStats,
                    { vm.updateForm { copy(countInStats = it) } })
                if (f.type == BillType.EXPENSE) {
                    SwitchRow(stringResource(R.string.bill_reimbursable), f.reimbursable,
                        { vm.updateForm { copy(reimbursable = it) } })
                }
            }
            GlassTextField(f.note, { vm.updateForm { copy(note = it.take(500)) } },
                stringResource(R.string.bill_note), Modifier.fillMaxWidth())
            val tagCountSuffix = if (state.selectedTags.isEmpty()) "" else " (${state.selectedTags.size})"
            SecondaryButton(stringResource(R.string.bill_tags) + tagCountSuffix, onOpenTags, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun RepeatSection(
    state: RecurringEditorState,
    vm: RecurringBillEditorViewModel,
    locale: Locale,
    onPickDate: (String) -> Unit,
    onPickTime: () -> Unit,
) {
    val f = state.form
    val anchorDate = LocalDate.ofEpochDay(f.anchorEpochDay)
    val showMonthEnd = when (f.preset) {
        FrequencyPreset.MONTHLY, FrequencyPreset.QUARTERLY, FrequencyPreset.HALF_YEARLY, FrequencyPreset.YEARLY -> true
        FrequencyPreset.CUSTOM -> f.customUnit == RepeatUnit.MONTH || f.customUnit == RepeatUnit.YEAR
        else -> false
    }
    GlassCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(stringResource(R.string.recurring_section_repeat), style = MaterialTheme.typography.titleSmall)
            FrequencyPicker(f, vm)
            SecondaryButton(
                "${stringResource(R.string.recurring_first_date)}: ${formatRecurringDate(f.anchorEpochDay, locale)}",
                { onPickDate("anchor") },
                Modifier.fillMaxWidth(),
            )
            if (showMonthEnd) {
                SwitchRow(stringResource(R.string.recurring_last_day_of_month), f.monthEnd,
                    { vm.updateForm { copy(monthEnd = it) } })
                if (!f.monthEnd && anchorDate.dayOfMonth >= 29) {
                    Text(
                        stringResource(R.string.recurring_month_end_hint, anchorDate.dayOfMonth),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SecondaryButton(
                "${stringResource(R.string.recurring_time)}: ${formatRecurringTime(f.timeMinutes)}",
                onPickTime,
                Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.recurring_time_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            EndAndPreviewSection(state, vm, locale, onPickDate)
        }
    }
}

@Composable
private fun FrequencyPicker(f: RecurringEditorForm, vm: RecurringBillEditorViewModel) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        FrequencyPreset.entries.forEach { preset ->
            ValnookFilterChip(f.preset == preset, { vm.updateForm { copy(preset = preset) } }, {
                Text(stringResource(when (preset) {
                    FrequencyPreset.DAILY -> R.string.recurring_freq_daily
                    FrequencyPreset.WEEKLY -> R.string.recurring_freq_weekly
                    FrequencyPreset.BIWEEKLY -> R.string.recurring_freq_biweekly
                    FrequencyPreset.MONTHLY -> R.string.recurring_freq_monthly
                    FrequencyPreset.QUARTERLY -> R.string.recurring_freq_quarterly
                    FrequencyPreset.HALF_YEARLY -> R.string.recurring_freq_half_yearly
                    FrequencyPreset.YEARLY -> R.string.recurring_freq_yearly
                    FrequencyPreset.CUSTOM -> R.string.recurring_freq_custom
                }))
            })
        }
    }
    if (f.preset == FrequencyPreset.CUSTOM) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            Box(Modifier.weight(1f)) {
                Field(stringResource(R.string.recurring_custom_every), f.customEveryText,
                    { vm.updateForm { copy(customEveryText = it.filter(Char::isDigit).take(2)) } }, numeric = true)
            }
            Row(
                Modifier.weight(2f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                RepeatUnit.entries.forEach { unit ->
                    ValnookFilterChip(f.customUnit == unit, { vm.updateForm { copy(customUnit = unit) } }, {
                        Text(stringResource(when (unit) {
                            RepeatUnit.DAY -> R.string.recurring_unit_day
                            RepeatUnit.WEEK -> R.string.recurring_unit_week
                            RepeatUnit.MONTH -> R.string.recurring_unit_month
                            RepeatUnit.YEAR -> R.string.recurring_unit_year
                        }))
                    })
                }
            }
        }
    }
}

@Composable
private fun EndAndPreviewSection(
    state: RecurringEditorState,
    vm: RecurringBillEditorViewModel,
    locale: Locale,
    onPickDate: (String) -> Unit,
) {
    val f = state.form
    val rule = f.buildRuleOrNull()
    CapsuleChoiceRow(EndMode.entries, f.endMode, { vm.updateForm { copy(endMode = it) } }) { mode ->
        Text(stringResource(when (mode) {
            EndMode.NEVER -> R.string.recurring_ends_never
            EndMode.ON_DATE -> R.string.recurring_ends_date
            EndMode.AFTER_COUNT -> R.string.recurring_ends_count
        }))
    }
    if (f.endMode == EndMode.ON_DATE) {
        val endStr = formatRecurringDate(f.endEpochDay ?: f.anchorEpochDay, locale)
        SecondaryButton("${stringResource(R.string.recurring_end_date_label)}: $endStr",
            { onPickDate("end") }, Modifier.fillMaxWidth())
    } else if (f.endMode == EndMode.AFTER_COUNT) {
        Field(stringResource(R.string.recurring_end_count_label), f.endCountText,
            { vm.updateForm { copy(endCountText = it.filter(Char::isDigit).take(3)) } }, numeric = true)
    }
    if (!state.editing && f.anchorEpochDay < state.todayEpochDay) {
        val count = vm.previewBackfillCount()
        if (count > 0) {
            SwitchRow(
                pluralStringResource(R.plurals.recurring_backfill, count, count),
                f.backfill,
                { vm.updateForm { copy(backfill = it) } },
            )
            Text(
                stringResource(R.string.recurring_backfill_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (rule != null) {
        val startIndex = if (state.startFromBillId != null) 1 else 0
        val nextThree = if (f.backfill || f.anchorEpochDay >= state.todayEpochDay) {
            RecurringSchedule.upcoming(rule, startIndex, 3)
        } else {
            val first = RecurringSchedule.firstOnOrAfter(rule, startIndex, state.todayEpochDay)
            if (first == null) emptyList() else RecurringSchedule.upcoming(rule, first.index, 3)
        }
        Text(stringResource(R.string.recurring_coming_up), style = MaterialTheme.typography.labelLarge)
        Text(
            if (nextThree.isEmpty()) stringResource(R.string.recurring_no_more)
            else nextThree.joinToString(" · ") { formatRecurringDate(it.epochDay, locale) },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
