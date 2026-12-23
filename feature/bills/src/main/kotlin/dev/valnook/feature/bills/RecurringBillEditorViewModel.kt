package dev.valnook.feature.bills

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.RecurringBillDraft
import dev.valnook.domain.model.RecurringBillRules
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.RecurringBillRepository
import dev.valnook.domain.repository.SaveBillTag
import dev.valnook.domain.repository.SaveRecurringBill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

enum class FrequencyPreset { DAILY, WEEKLY, BIWEEKLY, MONTHLY, QUARTERLY, HALF_YEARLY, YEARLY, CUSTOM }

enum class EndMode { NEVER, ON_DATE, AFTER_COUNT }

data class RecurringEditorForm(
    val name: String = "",
    val type: BillType = BillType.EXPENSE,
    val amountText: String = "",
    val currencyCode: String = "CNY",
    val cashAccountId: Long? = null,
    val toCashAccountId: Long? = null,
    val transferKind: TransferKind = TransferKind.INTERNAL,
    val counterparty: String = "",
    val categoryId: Long? = null,
    val subCategoryId: Long? = null,
    val note: String = "",
    val countInStats: Boolean = true,
    val reimbursable: Boolean = false,
    val tagIds: List<Long> = emptyList(),
    val preset: FrequencyPreset = FrequencyPreset.MONTHLY,
    val customUnit: RepeatUnit = RepeatUnit.MONTH,
    val customEveryText: String = "1",
    val anchorEpochDay: Long = 0L,
    val monthEnd: Boolean = false,
    val timeMinutes: Int = 0,
    val endMode: EndMode = EndMode.NEVER,
    val endEpochDay: Long? = null,
    val endCountText: String = "12",
    val backfill: Boolean = false,
    val resumeAfterSave: Boolean = false,
) {
    fun buildRuleOrNull(): RepeatRule? {
        val (unit, every) = when (preset) {
            FrequencyPreset.DAILY -> RepeatUnit.DAY to 1
            FrequencyPreset.WEEKLY -> RepeatUnit.WEEK to 1
            FrequencyPreset.BIWEEKLY -> RepeatUnit.WEEK to 2
            FrequencyPreset.MONTHLY -> RepeatUnit.MONTH to 1
            FrequencyPreset.QUARTERLY -> RepeatUnit.MONTH to 3
            FrequencyPreset.HALF_YEARLY -> RepeatUnit.MONTH to 6
            FrequencyPreset.YEARLY -> RepeatUnit.YEAR to 1
            FrequencyPreset.CUSTOM -> {
                val n = customEveryText.trim().toIntOrNull() ?: return null
                if (n !in 1..RecurringBillRules.MAX_EVERY) return null
                customUnit to n
            }
        }
        val allowMonthEnd = unit == RepeatUnit.MONTH || unit == RepeatUnit.YEAR
        val endDay = if (endMode == EndMode.ON_DATE) endEpochDay else null
        val endCnt = if (endMode == EndMode.AFTER_COUNT) {
            val n = endCountText.trim().toIntOrNull() ?: return null
            if (n !in 1..RecurringBillRules.MAX_END_COUNT) return null
            n
        } else null
        if (endDay != null && endDay < anchorEpochDay) return null
        return RepeatRule(unit, every, anchorEpochDay, allowMonthEnd && monthEnd, timeMinutes, endDay, endCnt)
    }
}

data class RecurringEditorState(
    val loaded: Boolean = false,
    val editing: Boolean = false,
    val form: RecurringEditorForm = RecurringEditorForm(),
    val categories: List<BillCategory> = emptyList(),
    val accounts: List<BillAccountChoice> = emptyList(),
    val tags: List<BillTag> = emptyList(),
    val todayEpochDay: Long = 0L,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val errorTextRes: Int? = null,
    val errorCode: ErrorCode? = null,
    val tagBusy: Boolean = false,
    val tagError: ErrorCode? = null,
    val startFromBillId: Long? = null,
    val itemState: RecurringState? = null,
    val pauseReason: RecurringPauseReason? = null,
) {
    val selectedTags: List<BillTag>
        get() = form.tagIds.mapNotNull { id -> tags.firstOrNull { it.id == id } }
}

class RecurringBillEditorViewModel(
    private val recurringId: Long?,
    private val fromBillId: Long?,
    private val recurringRepo: RecurringBillRepository,
    private val billsRepo: BillRepository,
    private val commands: FinancialCommands,
    private val clock: Clock,
    private val ledgerZone: StateFlow<ZoneId> = MutableStateFlow(clock.zone),
    private val prefill: String? = null,
    private val operationId: String? = null,
) : ViewModel() {
    private var expectedRevision: Long? = null
    private val mutable = MutableStateFlow(RecurringEditorState(editing = recurringId != null))
    val state: StateFlow<RecurringEditorState> = mutable.asStateFlow()

    init {
        load()
    }

    private fun load() {
        viewModelScope.launch {
            val today = Instant.ofEpochMilli(clock.millis()).atZone(ledgerZone.value).toLocalDate().toEpochDay()
            val cats = billsRepo.observeCategories().first()
            val accs = billsRepo.observeAccountChoices().first()
            val tags = billsRepo.observeTags().first()
            var form = RecurringEditorForm(
                anchorEpochDay = today,
                currencyCode = accs.firstOrNull()?.currency?.code ?: "CNY",
                cashAccountId = accs.firstOrNull()?.cashAccountId,
                categoryId = cats.firstOrNull { it.kind == dev.valnook.domain.model.BillCategoryKind.EXPENSE && it.parentId == null }?.id,
            )
            var startBill: Long? = null
            var itemState: RecurringState? = null
            var pauseReason: RecurringPauseReason? = null
            if (recurringId != null) {
                val existing = recurringRepo.observe(recurringId).first()
                if (existing != null) {
                    expectedRevision = existing.revision
                    itemState = existing.state
                    pauseReason = existing.pauseReason
                    val abnormalPaused = existing.state == RecurringState.PAUSED &&
                        existing.pauseReason != null && existing.pauseReason != RecurringPauseReason.USER
                    form = existing.toForm().copy(resumeAfterSave = abnormalPaused)
                }
            } else if (fromBillId != null) {
                val bill = billsRepo.observeBill(fromBillId).first()
                if (bill != null && bill.recurringId == null && RecurringBillRules.isSupportedType(bill.type)) {
                    startBill = bill.id
                    val date = Instant.ofEpochMilli(bill.occurredAtMs).atZone(ledgerZone.value).toLocalDate()
                    val cat = (bill.subCategoryId ?: bill.categoryId)?.let { id -> cats.firstOrNull { it.id == id } }
                    val defaultName = bill.note.trim().ifEmpty { cat?.customName.orEmpty() }
                    form = form.copy(
                        name = RecurringBillRules.truncateName(defaultName),
                        type = bill.type,
                        amountText = DecimalRules.format_display(bill.paidMinor, bill.currency.fraction_digits)
                            .replace(",", ""),
                        currencyCode = bill.currency.code,
                        cashAccountId = bill.cashAccountId,
                        toCashAccountId = bill.toCashAccountId,
                        transferKind = bill.transferKind ?: TransferKind.INTERNAL,
                        counterparty = bill.counterparty,
                        categoryId = bill.categoryId,
                        subCategoryId = bill.subCategoryId,
                        note = bill.note,
                        countInStats = bill.countInStats,
                        reimbursable = bill.reimbursable,
                        tagIds = bill.tagIds,
                        anchorEpochDay = date.toEpochDay(),
                        timeMinutes = Instant.ofEpochMilli(bill.occurredAtMs).atZone(ledgerZone.value).toLocalTime()
                            .let { it.hour * 60 + it.minute },
                    )
                }
            } else if (!prefill.isNullOrBlank()) {
                applyPrefill(prefill, form)?.let { form = it }
            }
            mutable.value = RecurringEditorState(
                loaded = true,
                editing = recurringId != null,
                form = form,
                categories = cats,
                accounts = accs,
                tags = tags,
                todayEpochDay = today,
                startFromBillId = startBill,
                itemState = itemState,
                pauseReason = pauseReason,
            )
        }
    }

    fun updateForm(block: RecurringEditorForm.() -> RecurringEditorForm) {
        mutable.update { it.copy(form = it.form.block(), errorTextRes = null, errorCode = null) }
    }

    fun setType(newType: BillType) {
        mutable.update { st ->
            val f = st.form
            if (f.type == newType) return@update st
            val next = if (newType == BillType.TRANSFER) {
                val synced = transferCurrency(f.transferKind, f.cashAccountId, f.toCashAccountId, st.accounts, f.currencyCode)
                f.copy(type = newType, currencyCode = synced)
            } else {
                val kind = if (newType == BillType.INCOME) BillCategoryKind.INCOME else BillCategoryKind.EXPENSE
                val firstCat = st.categories.firstOrNull { it.kind == kind && it.parentId == null && !it.hidden }?.id
                    ?: st.categories.firstOrNull { it.kind == kind && it.parentId == null }?.id
                f.copy(type = newType, categoryId = firstCat, subCategoryId = null)
            }
            st.copy(form = next, errorTextRes = null, errorCode = null)
        }
    }

    fun pickAccount(target: String, id: Long?) {
        mutable.update { st ->
            val f = st.form
            val next = when (target) {
                "own" -> f.copy(cashAccountId = id)
                "from" -> {
                    val kind = when {
                        id == null -> TransferKind.FROM_EXTERNAL
                        f.transferKind == TransferKind.TO_EXTERNAL -> TransferKind.TO_EXTERNAL
                        f.toCashAccountId == null -> TransferKind.INTERNAL
                        else -> TransferKind.INTERNAL
                    }
                    val currency = transferCurrency(kind, id, f.toCashAccountId, st.accounts, f.currencyCode)
                    f.copy(cashAccountId = id, transferKind = kind, currencyCode = currency)
                }
                else -> {
                    val kind = when {
                        id == null -> TransferKind.TO_EXTERNAL
                        f.transferKind == TransferKind.FROM_EXTERNAL -> TransferKind.FROM_EXTERNAL
                        f.cashAccountId == null -> TransferKind.INTERNAL
                        else -> TransferKind.INTERNAL
                    }
                    val currency = transferCurrency(kind, f.cashAccountId, id, st.accounts, f.currencyCode)
                    f.copy(toCashAccountId = id, transferKind = kind, currencyCode = currency)
                }
            }
            st.copy(form = next, errorTextRes = null, errorCode = null)
        }
    }

    fun swapTransferSides() {
        mutable.update { st ->
            val f = st.form
            val newKind = when (f.transferKind) {
                TransferKind.TO_EXTERNAL -> TransferKind.FROM_EXTERNAL
                TransferKind.FROM_EXTERNAL -> TransferKind.TO_EXTERNAL
                TransferKind.INTERNAL -> TransferKind.INTERNAL
            }
            val newFrom = f.toCashAccountId
            val newTo = f.cashAccountId
            val currency = transferCurrency(newKind, newFrom, newTo, st.accounts, f.currencyCode)
            st.copy(
                form = f.copy(
                    cashAccountId = newFrom,
                    toCashAccountId = newTo,
                    transferKind = newKind,
                    currencyCode = currency,
                ),
                errorTextRes = null,
                errorCode = null,
            )
        }
    }

    private fun transferCurrency(
        kind: TransferKind,
        fromId: Long?,
        toId: Long?,
        accounts: List<BillAccountChoice>,
        fallback: String,
    ): String {
        val governingId = if (kind == TransferKind.FROM_EXTERNAL) toId else fromId
        return governingId?.let { id -> accounts.firstOrNull { it.cashAccountId == id }?.currency?.code } ?: fallback
    }

    fun toggleTag(tagId: Long) {
        mutable.update { st ->
            val current = st.form.tagIds
            val next = if (tagId in current) current - tagId else current + tagId
            st.copy(form = st.form.copy(tagIds = next))
        }
    }

    fun clearTagError() = mutable.update { it.copy(tagError = null) }

    fun createTag(rawName: String) {
        if (mutable.value.tagBusy) return
        mutable.update { it.copy(tagBusy = true, tagError = null) }
        viewModelScope.launch {
            try {
                val color = dev.valnook.domain.model.BillTagRules.nextColor(mutable.value.tags.size)
                val id = commands.execute(SaveBillTag(UUID.randomUUID().toString(), null, null, rawName, color)).id
                val tags = billsRepo.observeTags().first()
                mutable.update { st ->
                    st.copy(tags = tags, tagBusy = false, form = st.form.copy(tagIds = st.form.tagIds + id))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: DomainException) {
                mutable.update { it.copy(tagBusy = false, tagError = e.code) }
            } catch (_: Exception) {
                mutable.update { it.copy(tagBusy = false, tagError = ErrorCode.FORMAT) }
            }
        }
    }

    fun save() {
        val st = mutable.value
        if (st.saving) return
        val f = st.form
        val name = f.name.trim()
        if (name.isEmpty()) {
            mutable.update { it.copy(errorTextRes = R.string.recurring_err_name) }
            return
        }
        val isTransfer = f.type == BillType.TRANSFER
        val resolvedCurrencyCode = if (isTransfer) {
            transferCurrency(f.transferKind, f.cashAccountId, f.toCashAccountId, st.accounts, f.currencyCode)
        } else {
            f.currencyCode
        }
        val currency = runCatching { Currency.of(resolvedCurrencyCode) }.getOrNull() ?: Currency.of("CNY")
        val amountMinor = runCatching { DecimalRules.parse_minor(f.amountText.trim(), currency) }
            .getOrNull()?.takeIf { it > 0L }
        if (amountMinor == null) {
            mutable.update { it.copy(errorTextRes = R.string.recurring_err_amount) }
            return
        }
        val rule = f.buildRuleOrNull()
        if (rule == null) {
            val res = when {
                f.preset == FrequencyPreset.CUSTOM && f.customEveryText.toIntOrNull() !in 1..RecurringBillRules.MAX_EVERY ->
                    R.string.recurring_err_every
                f.endMode == EndMode.AFTER_COUNT -> R.string.recurring_err_count
                f.endMode == EndMode.ON_DATE -> R.string.recurring_err_end_date
                else -> R.string.recurring_err_every
            }
            mutable.update { it.copy(errorTextRes = res) }
            return
        }
        if (!isTransfer && f.categoryId == null) {
            mutable.update { it.copy(errorTextRes = R.string.recurring_err_category) }
            return
        }
        val transferError = if (isTransfer) when (f.transferKind) {
            TransferKind.INTERNAL -> when {
                f.cashAccountId == null || f.toCashAccountId == null -> R.string.recurring_err_account
                f.cashAccountId == f.toCashAccountId -> R.string.recurring_err_same_account
                else -> null
            }
            TransferKind.TO_EXTERNAL -> if (f.cashAccountId == null) R.string.recurring_err_account else null
            TransferKind.FROM_EXTERNAL -> if (f.toCashAccountId == null) R.string.recurring_err_account else null
        } else null
        if (transferError != null) {
            mutable.update { it.copy(errorTextRes = transferError) }
            return
        }
        val draft = RecurringBillDraft(
            name = name,
            type = f.type,
            amountMinor = amountMinor,
            currencyCode = currency.code,
            cashAccountId = if (isTransfer && f.transferKind == TransferKind.FROM_EXTERNAL) null else f.cashAccountId,
            toCashAccountId = if (isTransfer && f.transferKind != TransferKind.TO_EXTERNAL) f.toCashAccountId else null,
            transferKind = if (isTransfer) f.transferKind else null,
            counterparty = if (isTransfer && f.transferKind == TransferKind.INTERNAL) "" else f.counterparty.trim(),
            categoryId = if (isTransfer) null else f.categoryId,
            subCategoryId = if (isTransfer) null else f.subCategoryId,
            note = f.note.trim(),
            countInStats = if (isTransfer) false else f.countInStats,
            reimbursable = if (f.type == BillType.EXPENSE) f.reimbursable else false,
            tagIds = f.tagIds,
            rule = rule,
            backfill = f.backfill,
            startFromBillId = st.startFromBillId,
        )
        mutable.update { it.copy(saving = true, errorTextRes = null, errorCode = null) }
        viewModelScope.launch {
            try {
                commands.execute(
                    SaveRecurringBill(
                        operation_id = operationId ?: UUID.randomUUID().toString(),
                        recurringId = recurringId,
                        expectedRevision = expectedRevision,
                        draft = draft,
                        todayEpochDay = st.todayEpochDay,
                        resumeAfterSave = st.editing && st.itemState == RecurringState.PAUSED && f.resumeAfterSave,
                    ),
                )
                mutable.update { it.copy(saving = false, saved = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: DomainException) {
                val res = if (error.code == ErrorCode.RECURRING_LIMIT) R.string.recurring_err_limit else null
                mutable.update { it.copy(saving = false, errorTextRes = res, errorCode = if (res == null) error.code else null) }
            } catch (_: Exception) {
                mutable.update { it.copy(saving = false, errorCode = ErrorCode.FORMAT) }
            }
        }
    }

    private fun applyPrefill(raw: String, base: RecurringEditorForm): RecurringEditorForm? = runCatching {
        val o = JSONObject(raw)
        fun str(key: String): String? = if (o.has(key) && !o.isNull(key)) o.getString(key) else null
        fun lng(key: String): Long? = if (o.has(key) && !o.isNull(key)) o.getLong(key) else null
        fun int(key: String): Int? = if (o.has(key) && !o.isNull(key)) o.getInt(key) else null
        fun bool(key: String): Boolean? = if (o.has(key) && !o.isNull(key)) o.getBoolean(key) else null
        val type = str("type")?.let { BillType.valueOf(it) } ?: base.type
        val code = str("currencyCode") ?: base.currencyCode
        val currency = runCatching { Currency.of(code) }.getOrNull() ?: Currency.of(base.currencyCode)
        val amountMinor = lng("amountMinor")
        val unit = str("unit")?.let { RepeatUnit.entries.firstOrNull { u -> u.name == it } } ?: RepeatUnit.MONTH
        val every = int("every")?.coerceIn(1, RecurringBillRules.MAX_EVERY) ?: 1
        val preset = presetOf(unit, every)
        val endEpochDay = lng("endEpochDay")
        val endCount = int("endCount")
        val endMode = when {
            endEpochDay != null -> EndMode.ON_DATE
            endCount != null -> EndMode.AFTER_COUNT
            else -> EndMode.NEVER
        }
        val tagArray = o.optJSONArray("tagIds")
        val tagIds = if (tagArray == null) emptyList() else (0 until tagArray.length()).map { tagArray.getLong(it) }
        val transferKind = str("transferKind")?.let { TransferKind.entries.firstOrNull { k -> k.name == it } }
            ?: base.transferKind
        base.copy(
            name = str("name")?.let(RecurringBillRules::truncateName) ?: base.name,
            type = type,
            amountText = amountMinor?.takeIf { it > 0 }
                ?.let { DecimalRules.format_display(it, currency.fraction_digits).replace(",", "") } ?: "",
            currencyCode = currency.code,
            cashAccountId = if (o.has("cashAccountId")) lng("cashAccountId") else base.cashAccountId,
            toCashAccountId = if (o.has("toCashAccountId")) lng("toCashAccountId") else base.toCashAccountId,
            transferKind = transferKind,
            counterparty = str("counterparty").orEmpty(),
            categoryId = if (o.has("categoryId")) lng("categoryId") else base.categoryId,
            subCategoryId = if (o.has("subCategoryId")) lng("subCategoryId") else base.subCategoryId,
            note = str("note").orEmpty(),
            countInStats = bool("countInStats") ?: (type != BillType.TRANSFER),
            reimbursable = bool("reimbursable") ?: false,
            tagIds = tagIds,
            preset = preset,
            customUnit = unit,
            customEveryText = every.toString(),
            anchorEpochDay = lng("anchorEpochDay") ?: base.anchorEpochDay,
            monthEnd = bool("monthEnd") ?: false,
            timeMinutes = int("timeMinutes")?.coerceIn(0, RecurringBillRules.MAX_TIME_MINUTES) ?: base.timeMinutes,
            endMode = endMode,
            endEpochDay = endEpochDay,
            endCountText = endCount?.toString() ?: base.endCountText,
            backfill = bool("backfill") ?: false,
        )
    }.getOrNull()

    private fun presetOf(unit: RepeatUnit, every: Int): FrequencyPreset = when {
        unit == RepeatUnit.DAY && every == 1 -> FrequencyPreset.DAILY
        unit == RepeatUnit.WEEK && every == 1 -> FrequencyPreset.WEEKLY
        unit == RepeatUnit.WEEK && every == 2 -> FrequencyPreset.BIWEEKLY
        unit == RepeatUnit.MONTH && every == 1 -> FrequencyPreset.MONTHLY
        unit == RepeatUnit.MONTH && every == 3 -> FrequencyPreset.QUARTERLY
        unit == RepeatUnit.MONTH && every == 6 -> FrequencyPreset.HALF_YEARLY
        unit == RepeatUnit.YEAR && every == 1 -> FrequencyPreset.YEARLY
        else -> FrequencyPreset.CUSTOM
    }

    private fun dev.valnook.domain.model.RecurringBill.toForm(): RecurringEditorForm {
        val preset = presetOf(rule.unit, rule.every)
        val endMode = when {
            rule.endEpochDay != null -> EndMode.ON_DATE
            rule.endCount != null -> EndMode.AFTER_COUNT
            else -> EndMode.NEVER
        }
        return RecurringEditorForm(
            name = name,
            type = type,
            amountText = DecimalRules.format_display(amountMinor, currency.fraction_digits).replace(",", ""),
            currencyCode = currency.code,
            cashAccountId = cashAccountId,
            toCashAccountId = toCashAccountId,
            transferKind = transferKind ?: TransferKind.INTERNAL,
            counterparty = counterparty,
            categoryId = categoryId,
            subCategoryId = subCategoryId,
            note = note,
            countInStats = countInStats,
            reimbursable = reimbursable,
            tagIds = tagIds,
            preset = preset,
            customUnit = rule.unit,
            customEveryText = rule.every.toString(),
            anchorEpochDay = rule.anchorEpochDay,
            monthEnd = rule.monthEnd,
            timeMinutes = rule.timeMinutes,
            endMode = endMode,
            endEpochDay = rule.endEpochDay,
            endCountText = rule.endCount?.toString() ?: "12",
        )
    }

    fun previewBackfillCount(): Int {
        val st = mutable.value
        val rule = st.form.buildRuleOrNull() ?: return 0
        val startIndex = if (st.startFromBillId != null) 1 else 0
        return RecurringSchedule.countBefore(rule, startIndex, st.todayEpochDay)
    }
}
