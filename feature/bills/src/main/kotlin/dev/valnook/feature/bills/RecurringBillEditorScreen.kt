package dev.valnook.feature.bills

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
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
        if (state.editing && state.itemState == RecurringState.PAUSED &&
            state.pauseReason != null && state.pauseReason != RecurringPauseReason.USER
        ) {
            item(key = "pause-banner") {
                val reasonRes = when (state.pauseReason) {
                    RecurringPauseReason.ACCOUNT_DELETED -> R.string.recurring_reason_account_deleted
                    RecurringPauseReason.CATEGORY_DELETED -> R.string.recurring_reason_category_deleted
                    else -> R.string.recurring_reason_failed
                }
                val text = if (state.pauseReason == RecurringPauseReason.CATEGORY_DELETED) {
                    val cat = (f.subCategoryId ?: f.categoryId)?.let { id -> state.categories.firstOrNull { it.id == id } }
                    stringResource(reasonRes, cat?.let { categoryName(it) }.orEmpty())
                } else {
                    stringResource(reasonRes)
                }
                HintMessage(text, isError = true)
            }
        }
        if (state.editing) {
            item(key = "edit-notice") { HintMessage(stringResource(R.string.recurring_edit_notice)) }
        }
        item(key = "type-choice") {
            CapsuleChoiceRow(
                listOf(BillType.EXPENSE, BillType.INCOME, BillType.TRANSFER),
                f.type,
                vm::setType,
            ) {
                Text(stringResource(when (it) {
                    BillType.EXPENSE -> R.string.bill_expense
                    BillType.INCOME -> R.string.bill_income
                    else -> R.string.bill_transfer
                }))
            }
        }
        item(key = "basics") {
            BasicsSection(state, accounts, locale, vm) { pickingAccount = it }
        }
        if (f.type != BillType.TRANSFER) {
            item(key = "categories") {
                CategorySection(state, vm, onManageCategories)
            }
        }
        item(key = "repeat") {
            RepeatSection(state, vm, locale, { dateTarget = it }, { timeOpen = true })
        }
        item(key = "more") {
            MoreOptionsSection(state, vm) { tagsOpen = true }
        }
        item(key = "save") {
            SaveSection(state, vm)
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
                vm.pickAccount(target, id)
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
) {
    val f = state.form
    val external = stringResource(R.string.bill_external_account)
    val choose = stringResource(R.string.bill_choose_account)
    FormSection(null) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            FilledField(
                stringResource(R.string.recurring_field_name),
                f.name,
                { vm.updateForm { copy(name = it.take(60)) } },
                Modifier.fillMaxWidth().testTag("recurring-name"),
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(112.dp)) {
                    CurrencyChoice(
                        selected = f.currencyCode,
                        on_change = { vm.updateForm { copy(currencyCode = it) } },
                        options = Currency.options(if (locale.language == "zh") "zh" else "en"),
                    ) { open ->
                        FilledChoiceField(
                            stringResource(R.string.recurring_currency),
                            f.currencyCode,
                            open,
                            enabled = f.type != BillType.TRANSFER,
                        )
                    }
                }
                FilledField(
                    stringResource(R.string.bill_amount),
                    f.amountText,
                    { vm.updateForm { copy(amountText = it) } },
                    Modifier.weight(1f),
                    numeric = true,
                )
            }
            if (f.type == BillType.TRANSFER) {
                val fromText = if (f.transferKind == TransferKind.FROM_EXTERNAL) external
                else accounts[f.cashAccountId]?.label() ?: choose
                val toText = if (f.transferKind == TransferKind.TO_EXTERNAL) external
                else accounts[f.toCashAccountId]?.label() ?: choose
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                        FilledChoiceField(stringResource(R.string.bill_transfer_from), fromText, { onPickAccount("from") })
                        FilledChoiceField(stringResource(R.string.bill_transfer_to), toText, { onPickAccount("to") })
                    }
                    IconButton(vm::swapTransferSides, Modifier.padding(start = 4.dp).testTag("recurring-transfer-swap")) {
                        FaIcon(R.drawable.bill_swap_sides, stringResource(R.string.bill_transfer_swap), Modifier.size(18.dp),
                            MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (f.transferKind != TransferKind.INTERNAL) {
                    FilledField(
                        stringResource(R.string.bill_counterparty),
                        f.counterparty,
                        { vm.updateForm { copy(counterparty = it.take(BillRules.MAX_COUNTERPARTY_LENGTH)) } },
                        Modifier.fillMaxWidth(),
                    )
                }
            } else {
                FilledChoiceField(
                    stringResource(R.string.bill_account),
                    accounts[f.cashAccountId]?.label() ?: stringResource(R.string.bill_no_account),
                    { onPickAccount("own") },
                )
            }
        }
    }
}

@Composable
private fun CategorySection(
    state: RecurringEditorState,
    vm: RecurringBillEditorViewModel,
    onManageCategories: (() -> Unit)?,
) {
    val f = state.form
    val parent = f.categoryId?.let { id -> state.categories.firstOrNull { it.id == id } }
    val sub = f.subCategoryId?.let { id -> state.categories.firstOrNull { it.id == id } }
    val path = listOfNotNull(parent?.let { categoryName(it) }, sub?.let { categoryName(it) }).joinToString(" › ")
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.bill_category), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (path.isNotEmpty()) {
                Text(
                    path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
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

@Composable
private fun MoreOptionsSection(
    state: RecurringEditorState,
    vm: RecurringBillEditorViewModel,
    onOpenTags: () -> Unit,
) {
    val f = state.form
    val tagsLabel = if (state.selectedTags.isEmpty()) stringResource(R.string.recurring_tags_none)
    else state.selectedTags.joinToString(" · ") { it.name }
    FormSection(stringResource(R.string.recurring_section_more)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            FilledField(
                stringResource(R.string.bill_note),
                f.note,
                { vm.updateForm { copy(note = it.take(500)) } },
                Modifier.fillMaxWidth(),
            )
            FilledChoiceField(stringResource(R.string.bill_tags), tagsLabel, onOpenTags)
            if (f.type != BillType.TRANSFER) {
                SwitchRow(
                    stringResource(R.string.bill_count_in_stats),
                    f.countInStats,
                    { vm.updateForm { copy(countInStats = it) } },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                )
                if (f.type == BillType.EXPENSE) {
                    SwitchRow(
                        stringResource(R.string.bill_reimbursable),
                        f.reimbursable,
                        { vm.updateForm { copy(reimbursable = it) } },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SaveSection(state: RecurringEditorState, vm: RecurringBillEditorViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        if (state.editing && state.itemState == RecurringState.PAUSED) {
            GlassCard {
                SwitchRow(
                    stringResource(R.string.recurring_resume_after_save),
                    state.form.resumeAfterSave,
                    { vm.updateForm { copy(resumeAfterSave = it) } },
                    Modifier.testTag("recurring-resume-after-save"),
                )
            }
        }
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
    FormSection(stringResource(R.string.recurring_section_repeat)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            FrequencyPicker(f, vm)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                FilledChoiceField(
                    stringResource(R.string.recurring_first_date),
                    formatRecurringDate(f.anchorEpochDay, locale),
                    { onPickDate("anchor") },
                    Modifier.weight(1f),
                )
                FilledChoiceField(
                    stringResource(R.string.recurring_time),
                    formatRecurringTime(f.timeMinutes),
                    onPickTime,
                    Modifier.weight(0.75f),
                )
            }
            LedgerTimeZoneHint()
            if (showMonthEnd) {
                SwitchRow(
                    stringResource(R.string.recurring_last_day_of_month),
                    f.monthEnd,
                    { vm.updateForm { copy(monthEnd = it) } },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                )
                if (!f.monthEnd && anchorDate.dayOfMonth >= 29) {
                    Text(
                        stringResource(R.string.recurring_month_end_hint, anchorDate.dayOfMonth),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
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
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledField(
                stringResource(R.string.recurring_custom_every),
                f.customEveryText,
                { vm.updateForm { copy(customEveryText = it.filter(Char::isDigit).take(2)) } },
                Modifier.width(96.dp),
                numeric = true,
            )
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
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
        FilledChoiceField(
            stringResource(R.string.recurring_end_date_label),
            formatRecurringDate(f.endEpochDay ?: f.anchorEpochDay, locale),
            { onPickDate("end") },
        )
    } else if (f.endMode == EndMode.AFTER_COUNT) {
        FilledField(
            stringResource(R.string.recurring_end_count_label),
            f.endCountText,
            { vm.updateForm { copy(endCountText = it.filter(Char::isDigit).take(3)) } },
            Modifier.fillMaxWidth(),
            numeric = true,
        )
    }
    if (!state.editing && f.anchorEpochDay < state.todayEpochDay) {
        val count = vm.previewBackfillCount()
        if (count > 0) {
            SwitchRow(
                pluralStringResource(R.plurals.recurring_backfill, count, count),
                f.backfill,
                { vm.updateForm { copy(backfill = it) } },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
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
