package dev.valnook.feature.bills

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

enum class BillTab { EXPENSE, INCOME, TRANSFER }

/** What the keypad types into. */
enum class BillField { AMOUNT, DISCOUNT, FEE, TO_AMOUNT, RATE, ACCOUNT_AMOUNT }

/** The discount box takes either the discount or what was actually paid. */
enum class DiscountMode { DISCOUNT, PAID }

/** The three linked figures of a transfer between currencies; the one changed longest ago follows the others. */
enum class TransferFigure { OUT, IN, RATE }

/**
 * Everything the form holds. Amounts are keypad expressions; a rate is typed in the direction shown and kept as
 * text. Categories are kept per tab so switching tabs loses nothing.
 */
data class BillForm(
    val tab: BillTab = BillTab.EXPENSE,
    val amount: BillExpression = BillExpression(),
    val discount: BillExpression = BillExpression(),
    val discountMode: DiscountMode = DiscountMode.DISCOUNT,
    /** The currency paid in; null follows the account's. */
    val currencyCode: String? = null,
    val cashAccountId: Long? = null,
    /** Set once the user picks the account, so a category's remembered account no longer replaces it. */
    val accountChosen: Boolean = false,
    val fromExternal: Boolean = false,
    val toCashAccountId: Long? = null,
    val toExternal: Boolean = false,
    val counterparty: String = "",
    val fee: BillExpression = BillExpression(),
    val toAmount: BillExpression = BillExpression(),
    /** A rate typed for this bill (source to destination); null uses the suggested one. */
    val rate: String? = null,
    /** Whether the rate is typed and shown the other way round (1 destination = ? source). */
    val rateInverted: Boolean = false,
    /** The amount the account actually moved, typed instead of a rate (expense and income). */
    val accountAmount: BillExpression? = null,
    val transferEdits: List<TransferFigure> = listOf(TransferFigure.IN, TransferFigure.RATE, TransferFigure.OUT),
    val expenseCategoryId: Long? = null,
    val expenseSubId: Long? = null,
    val incomeCategoryId: Long? = null,
    val incomeSubId: Long? = null,
    val occurredAt: LocalDateTime,
    val countInStats: Boolean = true,
    val note: String = "",
    val target: BillField = BillField.AMOUNT,
    /** An expense someone is to pay back, and who ([payer], optional); kept apart from a transfer's other side. */
    val reimbursable: Boolean = false,
    val payer: String = "",
    /** The bill's pictures in order. */
    val images: List<BillImage> = emptyList(),
    /** The pictures the bill had when the form opened; the others were added here and go if it closes unsaved. */
    val savedImages: List<String> = emptyList(),
    /** Whether it counted before it was marked to be paid back in this form, to go back to when unmarked; null otherwise. */
    val countedBeforeReimbursable: Boolean? = null,
    /** The note this form wrote for a transfer to a credit card; see [withRepaymentNote]. Null when it wrote none. */
    val autoNote: String? = null,
    /** The bill's tags; ones deleted since are left out when it is shown or saved ([BillEditorState.selectedTags]). */
    val tagIds: List<Long> = emptyList(),
) {
    /** Pictures added in this form, not yet on the bill. */
    val addedImages: List<String> get() = images.map { it.key }.filter { it !in savedImages }
    val categoryId: Long? get() = if (tab == BillTab.INCOME) incomeCategoryId else expenseCategoryId
    val subCategoryId: Long? get() = if (tab == BillTab.INCOME) incomeSubId else expenseSubId
}

/** What the form works out from [BillForm], for the screen and for saving. */
data class BillPreview(
    val currency: Currency?,
    val accountCurrency: Currency?,
    val toCurrency: Currency?,
    val amountMinor: Long?,
    val discountMinor: Long,
    val paidMinor: Long?,
    /** What the own account moves (expense and income), or the received amount (transfer). */
    val convertedMinor: Long?,
    val rate: BigDecimal?,
    val rateSource: BillRateSource?,
    val crossCurrency: Boolean,
    val missingRate: Boolean,
    val problem: BillProblem?,
)

/** [FEE]: a transfer's fee, which may be negative, takes the whole amount out of it or more. */
enum class BillProblem { AMOUNT, DISCOUNT, ACCOUNT, CATEGORY, RATE, SAME_ACCOUNT, BOTH_EXTERNAL, DIVIDE, FEE }

enum class BillSavePhase { IDLE, WORKING, UNKNOWN, SAVED }

data class BillEditorState(
    val loaded: Boolean = false,
    val failed: Boolean = false,
    val editing: Boolean = false,
    val form: BillForm,
    val preview: BillPreview,
    val categories: List<BillCategory> = emptyList(),
    val accounts: List<BillAccountChoice> = emptyList(),
    val recentNotes: List<String> = emptyList(),
    val baseCurrency: Currency? = null,
    val autoRates: Boolean = false,
    val phase: BillSavePhase = BillSavePhase.IDLE,
    val error: ErrorCode? = null,
    /** Bumps on each save that keeps the page open ("record another"), for the page to acknowledge it. */
    val savedCount: Int = 0,
    /** Confirm was pressed while something was missing: the page says what. */
    val attempted: Boolean = false,
    /** Pictures still being read and compressed. */
    val imagesWorking: Int = 0,
    /** A picked picture could not be read or brought within the limits. */
    val imageFailed: Boolean = false,
    /** Every tag, hidden ones included, in the user's order. */
    val tags: List<BillTag> = emptyList(),
    /** Why the last tag could not be made; cleared by the next try. */
    val tagError: ErrorCode? = null,
    val tagBusy: Boolean = false,
    val recurringName: String? = null,
) {
    /** The form's tags that still exist, in the tags' own order. */
    val selectedTags: List<BillTag> get() = tags.filter { it.id in form.tagIds }
}

/**
 * The bill form. A new bill when [billId] and [copyFromId] are null; [billId] edits one; [copyFromId] starts a new one
 * from another bill's category, account, amount and note, dated now. [prefill] (an encoded [BillForm], see
 * [BillPrefill]) starts a new bill already filled in, saved under [operation] when given, so whoever filled it in can
 * find out afterwards whether it was saved.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BillEditorViewModel(
    private val billId: Long?,
    private val copyFromId: Long?,
    initialTab: BillTab,
    private val bills: BillRepository,
    private val commands: FinancialCommands,
    settings: Flow<AppSettings>,
    fx: Flow<FxContext>,
    private val clock: Clock,
    private val saved: SavedStateHandle,
    /** The device's bill pictures; without it (tests) pictures cannot be added. */
    private val images: BillImageLibrary? = null,
    prefill: String? = null,
    operation: String? = null,
) : ViewModel() {
    private var operationId: String = saved.get<String>("operation") ?: operation?.also { saved["operation"] = it } ?: newOperation()
    private val form = MutableStateFlow(saved.get<String>("form")?.let(::decode)
        ?: prefill?.takeIf { billId == null && copyFromId == null }?.let(::decode)?.copy(target = BillField.AMOUNT)
        ?: BillForm(tab = initialTab, occurredAt = now()))
    private val meta = MutableStateFlow(Meta(
        loaded = saved.get<Boolean>("loaded") ?: (billId == null && copyFromId == null),
        revision = saved.get<Long>("revision"),
        phase = saved.get<String>("phase")?.let(BillSavePhase::valueOf)?.let { if (it == BillSavePhase.WORKING) BillSavePhase.UNKNOWN else it }
            ?: BillSavePhase.IDLE))
    private val dayRates = MutableStateFlow<Map<String, BigDecimal>>(emptyMap())
    private val settingsState = settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val fxState = fx.stateIn(viewModelScope, SharingStarted.Eagerly, FxContext())

    private data class Meta(val loaded: Boolean, val revision: Long?, val failed: Boolean = false,
        val phase: BillSavePhase = BillSavePhase.IDLE, val error: ErrorCode? = null, val savedCount: Int = 0,
        val attempted: Boolean = false, val imagesWorking: Int = 0, val imageFailed: Boolean = false,
        val tagError: ErrorCode? = null, val tagBusy: Boolean = false, val recurringName: String? = null)

    private val categories = bills.observeCategories().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val accounts = bills.observeAccountChoices().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** Null until read, so a save never drops tags only because they were not read yet. */
    private val tags = bills.observeTags().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val notes = form.map { it.categoryId to it.subCategoryId }.distinctUntilChanged()
        .flatMapLatest { (category, sub) -> if (category == null) flowOf(emptyList()) else bills.observeRecentNotes(category, sub) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val state: StateFlow<BillEditorState> = combine(
        combine(form, meta, categories, accounts, notes) { f, m, c, a, n -> listOf(f, m, c, a, n) },
        settingsState, fxState, dayRates, tags) { parts, settingsValue, fxValue, day, tagList ->
        @Suppress("UNCHECKED_CAST") val f = parts[0] as BillForm
        val m = parts[1] as Meta
        @Suppress("UNCHECKED_CAST") val c = parts[2] as List<BillCategory>
        @Suppress("UNCHECKED_CAST") val a = parts[3] as List<BillAccountChoice>
        @Suppress("UNCHECKED_CAST") val n = parts[4] as List<String>
        BillEditorState(m.loaded, m.failed, billId != null, f, preview(f, a, settingsValue, fxValue, day), c, a, n,
            settingsValue?.baseCurrency, fxValue.autoEnabled, m.phase, m.error, m.savedCount, m.attempted,
            m.imagesWorking, m.imageFailed, tagList.orEmpty(), m.tagError, m.tagBusy, m.recurringName)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BillEditorState(form = form.value,
        preview = preview(form.value, emptyList(), null, FxContext(), emptyMap())))

    init {
        // A form put back after the app was ended holds the pictures it had added again.
        images?.hold(form.value.addedImages)
        // A new bill starts on no account; choosing a category brings the account it was last used with.
        if (!meta.value.loaded) viewModelScope.launch { load() }
        // The stored rates of the bill's day, for its suggested rate.
        viewModelScope.launch {
            combine(form.map { it.occurredAt.toLocalDate() }.distinctUntilChanged(),
                settingsState.map { it?.baseCurrency }.distinctUntilChanged()) { day, base -> day to base }
                .collectLatest { (day, base) ->
                    dayRates.value = if (base == null) emptyMap() else runCatching { bills.storedRatesOn(base.code, day) }.getOrDefault(emptyMap())
                }
        }
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock).withSecond(0).withNano(0)

    private fun newOperation(): String = UUID.randomUUID().toString().also { saved["operation"] = it }

    private suspend fun load() {
        try {
            val bill = bills.observeBill(billId ?: copyFromId ?: return).first() ?: throw DomainException(ErrorCode.NOT_FOUND)
            val copy = billId == null
            // A copy starts without pictures: a receipt belongs to one purchase.
            val held = if (copy) emptyList() else bills.observeImages(bill.id).first()
            setForm(formOf(bill, copy).copy(images = held, savedImages = held.map { it.key }))
            setMeta(meta.value.copy(loaded = true, revision = if (copy) null else bill.revision,
                recurringName = if (copy) null else bill.recurringName))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { setMeta(meta.value.copy(failed = true)) }
    }

    private fun formOf(bill: Bill, copy: Boolean): BillForm {
        val tab = when (bill.type) { BillType.INCOME -> BillTab.INCOME; BillType.TRANSFER -> BillTab.TRANSFER; else -> BillTab.EXPENSE }
        val time = if (copy) now() else Instant.ofEpochMilli(bill.occurredAtMs).atZone(clock.zone).toLocalDateTime()
        val fraction = bill.currency.fraction_digits
        val cross = bill.type != BillType.TRANSFER && bill.currency != bill.accountCurrency
        val transferCross = bill.type == BillType.TRANSFER && bill.transferKind == TransferKind.INTERNAL &&
            bill.toCurrency != null && bill.toCurrency != bill.accountCurrency
        return BillForm(
            tab = tab,
            amount = BillExpression.of(bill.amountMinor, fraction),
            discount = if (bill.discountMinor > 0) BillExpression.of(bill.discountMinor, fraction) else BillExpression(),
            currencyCode = if (bill.currency != bill.accountCurrency) bill.currency.code else null,
            cashAccountId = bill.cashAccountId,
            accountChosen = true,
            fromExternal = bill.transferKind == TransferKind.FROM_EXTERNAL,
            toCashAccountId = bill.toCashAccountId,
            toExternal = bill.transferKind == TransferKind.TO_EXTERNAL,
            counterparty = bill.counterparty,
            fee = if (bill.feeMinor != 0L) BillExpression.of(bill.feeMinor, bill.accountCurrency.fraction_digits) else BillExpression(),
            toAmount = bill.toAmountMinor?.let { BillExpression.of(it, (bill.toCurrency ?: bill.accountCurrency).fraction_digits) } ?: BillExpression(),
            // An edit keeps the bill's own rate unless the user changes it.
            rate = if (cross || transferCross) bill.rate.stripTrailingZeros().toPlainString() else null,
            accountAmount = if (cross && bill.rateSource == BillRateSource.DERIVED)
                BillExpression.of(bill.accountAmountMinor, bill.accountCurrency.fraction_digits) else null,
            transferEdits = listOf(TransferFigure.RATE, TransferFigure.OUT, TransferFigure.IN),
            expenseCategoryId = if (tab == BillTab.EXPENSE) bill.categoryId else null,
            expenseSubId = if (tab == BillTab.EXPENSE) bill.subCategoryId else null,
            incomeCategoryId = if (tab == BillTab.INCOME) bill.categoryId else null,
            incomeSubId = if (tab == BillTab.INCOME) bill.subCategoryId else null,
            occurredAt = time,
            countInStats = bill.countInStats,
            note = bill.note,
            reimbursable = bill.reimbursable,
            payer = if (bill.reimbursable) bill.counterparty else "",
            // A copy keeps the tags as it keeps the category: a trip's next bill belongs to the same trip.
            tagIds = bill.tagIds,
        )
    }

    private fun setForm(value: BillForm) {
        form.value = value
        saved["form"] = encode(value)
    }

    private fun setMeta(value: Meta) {
        meta.value = value
        saved["loaded"] = value.loaded
        saved["revision"] = value.revision
        saved["phase"] = value.phase.name
    }

    private val editable: Boolean get() = meta.value.phase == BillSavePhase.IDLE

    fun update(transform: (BillForm) -> BillForm) {
        if (editable) setForm(transform(form.value))
        if (meta.value.error != null) setMeta(meta.value.copy(error = null))
    }

    fun selectTab(tab: BillTab) = update { it.copy(tab = tab, target = BillField.AMOUNT).withRepaymentNote(accounts.value) }

    fun focus(field: BillField) = update { it.copy(target = field) }

    /** A key on the keypad, typed into the field in focus. */
    fun press(key: BillKey) = update { f ->
        val preview = state.value.preview
        when (f.target) {
            BillField.AMOUNT -> f.copy(amount = f.amount.press(key, (if (f.tab == BillTab.TRANSFER) preview.accountCurrency else preview.currency)?.fraction_digits ?: 2))
                .let { if (it.tab == BillTab.TRANSFER) touched(it, TransferFigure.OUT) else it }
            BillField.DISCOUNT -> f.copy(discount = f.discount.press(key, preview.currency?.fraction_digits ?: 2))
            BillField.FEE -> f.copy(fee = f.fee.press(key, preview.accountCurrency?.fraction_digits ?: 2, signed = true))
            BillField.TO_AMOUNT -> touched(f.copy(toAmount = f.toAmount.press(key, preview.toCurrency?.fraction_digits ?: 2)), TransferFigure.IN)
            BillField.ACCOUNT_AMOUNT -> f.copy(accountAmount = (f.accountAmount ?: BillExpression()).press(key, preview.accountCurrency?.fraction_digits ?: 2))
            BillField.RATE -> {
                val typed = BillExpression(f.rate?.takeIf { !f.rateInverted } ?: f.rate?.let { invertedText(it) } ?: "")
                    .press(key, BillRules.RATE_SCALE)
                val value = typed.value(BillRules.RATE_SCALE)
                val rate = when {
                    typed.isEmpty -> null
                    value == null || value.signum() <= 0 -> f.rate
                    f.rateInverted -> BigDecimal.ONE.divide(value, BillRules.RATE_SCALE, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                    else -> typed.text
                }
                touched(f.copy(rate = rate, accountAmount = null), TransferFigure.RATE)
            }
        }
    }

    private fun invertedText(rate: String): String = rate.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
        ?.let { BigDecimal.ONE.divide(it, BillRules.RATE_SCALE, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() } ?: ""

    /** Marks [figure] as just changed and works out the transfer figure changed longest ago from the other two. */
    private fun touched(f: BillForm, figure: TransferFigure): BillForm {
        if (f.tab != BillTab.TRANSFER) return f
        val order = f.transferEdits - figure + figure
        val next = f.copy(transferEdits = order)
        val preview = preview(next, accounts.value, settingsState.value, fxState.value, dayRates.value)
        if (!preview.crossCurrency) return next
        val from = preview.accountCurrency ?: return next
        val to = preview.toCurrency ?: return next
        val out = next.amount.minor(from.fraction_digits)
        val received = next.toAmount.minor(to.fraction_digits)
        val rate = next.rate?.toBigDecimalOrNull() ?: preview.rate
        return when (order.first()) {
            TransferFigure.IN -> if (out != null && rate != null) next.copy(toAmount = BillExpression.of(BillRules.convert(out, from, to, rate), to.fraction_digits)) else next
            TransferFigure.OUT -> if (received != null && rate != null && rate.signum() > 0)
                next.copy(amount = BillExpression.of(BillRules.convert(received, to, from,
                    BigDecimal.ONE.divide(rate, 24, RoundingMode.HALF_UP)), from.fraction_digits)) else next
            TransferFigure.RATE -> if (out != null && received != null && out > 0 && received > 0)
                next.copy(rate = BillRules.derivedRate(out, from, received, to).toPlainString()) else next
        }
    }

    /** The confirm key: "=" works the expression out; otherwise it saves. */
    fun confirm(again: Boolean = false) {
        val f = form.value
        val field = when (f.target) {
            BillField.AMOUNT -> f.amount
            BillField.DISCOUNT -> f.discount
            BillField.FEE -> f.fee
            BillField.TO_AMOUNT -> f.toAmount
            BillField.ACCOUNT_AMOUNT -> f.accountAmount ?: BillExpression()
            BillField.RATE -> BillExpression()
        }
        if (field.hasOperator) {
            val digits = 12
            update { current -> when (current.target) {
                BillField.AMOUNT -> current.copy(amount = current.amount.settled(state.value.preview.currency?.fraction_digits ?: digits))
                BillField.DISCOUNT -> current.copy(discount = current.discount.settled(state.value.preview.currency?.fraction_digits ?: digits))
                BillField.FEE -> current.copy(fee = current.fee.settled(state.value.preview.accountCurrency?.fraction_digits ?: digits, signed = true))
                BillField.TO_AMOUNT -> current.copy(toAmount = current.toAmount.settled(state.value.preview.toCurrency?.fraction_digits ?: digits))
                BillField.ACCOUNT_AMOUNT -> current.copy(accountAmount = current.accountAmount?.settled(state.value.preview.accountCurrency?.fraction_digits ?: digits))
                BillField.RATE -> current
            } }
            return
        }
        if (state.value.preview.problem != null) { setMeta(meta.value.copy(attempted = true)); return }
        save(again)
    }

    /** [cashAccountId] null keeps the bill on no account. */
    fun chooseAccount(cashAccountId: Long?) = update { f ->
        val following = f.currencyCode == null
        f.copy(cashAccountId = cashAccountId, fromExternal = false, accountChosen = true,
            // A rate typed for the old pair no longer applies.
            rate = if (following) null else f.rate, accountAmount = null)
    }

    fun chooseTransferSource(cashAccountId: Long?) = update { f ->
        f.copy(cashAccountId = cashAccountId, fromExternal = cashAccountId == null, accountChosen = true, rate = null,
            toExternal = if (cashAccountId == null) false else f.toExternal).withRepaymentNote(accounts.value)
    }

    fun chooseTransferTarget(cashAccountId: Long?) = update { f ->
        f.copy(toCashAccountId = cashAccountId, toExternal = cashAccountId == null, rate = null,
            fromExternal = if (cashAccountId == null) false else f.fromExternal).withRepaymentNote(accounts.value)
    }

    /**
     * Swaps the transfer's two sides. Between currencies what left and what arrived swap with them, and a rate given
     * for the old direction is turned round.
     */
    fun swapTransferSides() = update { f ->
        fun currency(id: Long?, outside: Boolean) = if (outside) null else accounts.value.firstOrNull { it.cashAccountId == id }?.currency
        val fromCurrency = currency(f.cashAccountId, f.fromExternal)
        val toCurrency = currency(f.toCashAccountId, f.toExternal)
        val cross = fromCurrency != null && toCurrency != null && fromCurrency != toCurrency
        f.copy(cashAccountId = f.toCashAccountId, toCashAccountId = f.cashAccountId, fromExternal = f.toExternal,
            toExternal = f.fromExternal, accountChosen = true,
            rate = if (cross) f.rate?.let(::invertedText)?.takeIf { it.isNotEmpty() } else null,
            amount = if (cross) f.toAmount else f.amount, toAmount = if (cross) f.amount else f.toAmount,
            transferEdits = if (cross) f.transferEdits.map { when (it) {
                TransferFigure.OUT -> TransferFigure.IN; TransferFigure.IN -> TransferFigure.OUT; else -> it } } else f.transferEdits,
            target = if (cross && f.target == BillField.AMOUNT) BillField.TO_AMOUNT
                else if (cross && f.target == BillField.TO_AMOUNT) BillField.AMOUNT else f.target,
        ).withRepaymentNote(accounts.value)
    }

    fun chooseCurrency(code: String) = update { f ->
        val accountCurrency = accounts.value.firstOrNull { it.cashAccountId == f.cashAccountId }?.currency?.code
            ?: settingsState.value?.baseCurrency?.code
        f.copy(currencyCode = code.takeIf { it != accountCurrency }, rate = null, accountAmount = null)
    }

    /**
     * A category tap. Until the user picks the account themselves, a new bill takes the account the category was last
     * used with: a top-level category's own (none when it has none), a subcategory's when it has one.
     */
    fun chooseCategory(categoryId: Long, subCategoryId: Long?) = update { f ->
        val next = if (f.tab == BillTab.INCOME) f.copy(incomeCategoryId = categoryId, incomeSubId = subCategoryId)
            else f.copy(expenseCategoryId = categoryId, expenseSubId = subCategoryId)
        if (billId != null || f.accountChosen) next else {
            val all = categories.value
            fun remembered(id: Long) = all.firstOrNull { it.id == id }?.lastCashAccountId
                ?.takeIf { account -> accounts.value.any { it.cashAccountId == account } }
            val account = if (subCategoryId == null) remembered(categoryId) else remembered(subCategoryId) ?: next.cashAccountId
            if (account == next.cashAccountId) next else next.copy(cashAccountId = account,
                rate = if (next.currencyCode == null) null else next.rate, accountAmount = null)
        }
    }

    fun setTime(value: LocalDateTime) = update { it.copy(occurredAt = value.withSecond(0).withNano(0)) }

    /** Today, yesterday or the day before, at the time already set. */
    fun setDaysAgo(days: Long) = update {
        it.copy(occurredAt = LocalDateTime.of(LocalDate.now(clock).minusDays(days), it.occurredAt.toLocalTime()))
    }

    fun setNote(value: String) = update { it.copy(note = value.take(BillRules.MAX_NOTE_LENGTH)) }

    fun setCounterparty(value: String) = update { it.copy(counterparty = value) }

    // Chosen by hand: unmarking a reimbursement later keeps this instead of what it was before.
    fun setCountInStats(value: Boolean) = update { it.copy(countInStats = value, countedBeforeReimbursable = null) }

    /** Marking an expense to be paid back leaves it out of income and expense at first; it can be counted again. */
    /** Marking it to be paid back takes it out of income and expense; unmarking it in the same form puts that back. */
    fun setReimbursable(value: Boolean) = update {
        if (value == it.reimbursable) it
        else if (value) it.copy(reimbursable = true, countInStats = false, countedBeforeReimbursable = it.countInStats)
        else it.copy(reimbursable = false, countInStats = it.countedBeforeReimbursable ?: it.countInStats, countedBeforeReimbursable = null)
    }

    fun setPayer(value: String) = update { it.copy(payer = value.take(BillRules.MAX_COUNTERPARTY_LENGTH)) }

    // Tags

    /**
     * Puts tag [id] on the bill, or takes it off. A hidden tag can only come off, and no more than
     * [BillTagRules.MAX_PER_BILL] go on.
     */
    fun toggleTag(id: Long) = update { f ->
        val current = liveTagIds(f)
        when {
            id in current -> f.copy(tagIds = current - id)
            current.size >= BillTagRules.MAX_PER_BILL || state.value.tags.none { it.id == id && !it.hidden } -> f.copy(tagIds = current)
            else -> f.copy(tagIds = current + id)
        }
    }

    /** Picks [tag] for the "#..." typed at the end of the note, which then leaves the note. */
    fun pickTagFromNote(tag: BillTag) {
        update { f -> f.copy(note = noteWithoutTagQuery(f.note)) }
        if (tag.id !in form.value.tagIds) toggleTag(tag.id)
    }

    /**
     * Makes the tag [name] and puts it on the bill; from the note ([fromNote]) the "#..." typed there goes too. The tag
     * stays even if the bill is never saved.
     */
    fun createTag(name: String, fromNote: Boolean = false) {
        if (meta.value.tagBusy || !editable) return
        if (!BillTagRules.validName(name)) { setMeta(meta.value.copy(tagError = ErrorCode.NAME)); return }
        setMeta(meta.value.copy(tagBusy = true, tagError = null))
        viewModelScope.launch {
            try {
                val id = commands.execute(SaveBillTag(UUID.randomUUID().toString(), null, null, name,
                    BillTagRules.nextColor(state.value.tags.size))).id
                // The new tag reaches the list a moment later; the form takes it now.
                madeTags += id
                update { f ->
                    val current = liveTagIds(f)
                    f.copy(note = if (fromNote) noteWithoutTagQuery(f.note) else f.note,
                        tagIds = if (current.size < BillTagRules.MAX_PER_BILL) current + id else current)
                }
                setMeta(meta.value.copy(tagBusy = false))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: DomainException) { setMeta(meta.value.copy(tagBusy = false, tagError = error.code)) }
            catch (_: Exception) { setMeta(meta.value.copy(tagBusy = false, tagError = ErrorCode.FORMAT)) }
        }
    }

    fun clearTagError() { if (meta.value.tagError != null) setMeta(meta.value.copy(tagError = null)) }

    fun setDiscountMode(mode: DiscountMode) = update { f ->
        if (f.discountMode == mode) f else {
            // The same number stays meaningful: a discount of 15.70 on 68 becomes paid 52.30, and back.
            val digits = state.value.preview.currency?.fraction_digits ?: 2
            val amount = f.amount.minor(digits)
            val entered = f.discount.minor(digits)
            val swapped = if (amount != null && entered != null && entered in 0..amount) BillExpression.of(amount - entered, digits) else f.discount
            f.copy(discountMode = mode, discount = swapped, target = BillField.DISCOUNT)
        }
    }

    /** The picker's pinned sub-accounts, in order. */
    fun saveFavorites(orderedIds: List<Long>) {
        viewModelScope.launch {
            runCatching { commands.execute(SaveBillFavorites(UUID.randomUUID().toString(), orderedIds)) }
        }
    }

    fun flipRateDirection() = update { it.copy(rateInverted = !it.rateInverted) }

    /** Back to the suggested rate and the amount it gives. */
    fun resetRate() = update { touched(it.copy(rate = null, accountAmount = null), TransferFigure.RATE) }

    // Pictures

    /**
     * Reads, compresses and stores each picked picture, up to the room left on the bill, adding it in order. A picture
     * already on the form is not added twice.
     */
    fun addPictures(sources: List<suspend () -> ByteArray>) {
        val library = images ?: return
        if (!editable) return
        val room = BillImageRules.MAX_PER_BILL - form.value.images.size - meta.value.imagesWorking
        val picked = sources.take(room.coerceAtLeast(0))
        if (picked.isEmpty()) return
        setMeta(meta.value.copy(imagesWorking = meta.value.imagesWorking + picked.size, imageFailed = false))
        viewModelScope.launch {
            picked.forEach { source ->
                try {
                    val image = library.store(source())
                    val current = form.value
                    if (editable && current.images.none { it.key == image.key } && current.images.size < BillImageRules.MAX_PER_BILL)
                        setForm(current.copy(images = current.images + image))
                    else if (current.images.none { it.key == image.key }) library.drop(listOf(image.key))
                    else library.saved(listOf(image.key))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { setMeta(meta.value.copy(imageFailed = true)) }
                finally { setMeta(meta.value.copy(imagesWorking = meta.value.imagesWorking - 1)) }
            }
        }
    }

    /** Takes picture [key] off the form; one added here is deleted unless a bill holds it. */
    fun removeImage(key: String) {
        val current = form.value
        if (!editable || current.images.none { it.key == key }) return
        setForm(current.copy(images = current.images.filter { it.key != key }))
        if (key !in current.savedImages) images?.drop(listOf(key))
    }

    override fun onCleared() {
        // Closed without saving: pictures added here go, unless a bill holds them after all (a save whose outcome
        // was unknown may have gone through).
        if (meta.value.phase != BillSavePhase.SAVED) images?.drop(form.value.addedImages)
    }

    // Saving

    fun save(again: Boolean = false) {
        if (!editable && meta.value.phase != BillSavePhase.UNKNOWN) return
        val current = state.value
        val command = try {
            SaveBill(operationId, billId, if (billId == null) null else meta.value.revision ?: throw DomainException(ErrorCode.NOT_FOUND),
                draft(current.form, current.preview))
        } catch (error: DomainException) { setMeta(meta.value.copy(error = error.code)); return }
        val reconcile = meta.value.phase == BillSavePhase.UNKNOWN
        setMeta(meta.value.copy(phase = BillSavePhase.WORKING, error = null))
        viewModelScope.launch {
            try {
                if (reconcile) commands.operationResult(command.operation_id) ?: commands.execute(command)
                else commands.execute(command)
                images?.saved(current.form.addedImages)
                if (again && billId == null) {
                    operationId = newOperation()
                    setForm(current.form.copy(amount = BillExpression(), discount = BillExpression(), fee = BillExpression(),
                        toAmount = BillExpression(), accountAmount = null, note = "", target = BillField.AMOUNT,
                        images = emptyList(), savedImages = emptyList(), autoNote = null).withRepaymentNote(accounts.value))
                    setMeta(meta.value.copy(phase = BillSavePhase.IDLE, savedCount = meta.value.savedCount + 1))
                } else setMeta(meta.value.copy(phase = BillSavePhase.SAVED))
                setMeta(meta.value.copy(attempted = false))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: DomainException) { setMeta(meta.value.copy(phase = BillSavePhase.IDLE, error = error.code)) }
            catch (_: Exception) { setMeta(meta.value.copy(phase = BillSavePhase.UNKNOWN)) }
        }
    }

    /**
     * True once for a finished save, then false, also for this page put back after the app was ended. The page closes
     * on it, from an effect keyed on the phase it last drew: one drawn before the save finished can find the save done,
     * and the effect for the saved phase asks again. A second true would close the page underneath as well, and on a
     * first page close the app.
     */
    fun consumeSaved(): Boolean {
        if (meta.value.phase != BillSavePhase.SAVED || saved.get<Boolean>("consumed") == true) return false
        saved["consumed"] = true
        return true
    }

    /** Tags deleted while the form was open are left out; until the tags are read, the form's go as they are. */
    private fun draft(f: BillForm, p: BillPreview): BillDraft = draftOf(f.copy(tagIds = liveTagIds(f)), p, clock.zone)

    /** Tags made here count as known before the list catches up with them. */
    private val madeTags = mutableSetOf<Long>()

    private fun liveTagIds(f: BillForm): List<Long> {
        val known = tags.value?.mapTo(mutableSetOf()) { it.id } ?: return f.tagIds
        return f.tagIds.filter { it in known || it in madeTags }
    }

    companion object {
        /**
         * The bill [f] saves as, with [p] its preview; throws [DomainException] for what [BillPreview.problem] names.
         * The one way a form becomes a bill, for this page and for drafts saved without opening it.
         */
        fun draftOf(f: BillForm, p: BillPreview, zone: java.time.ZoneId): BillDraft {
            p.problem?.let { throw DomainException(when (it) {
                BillProblem.AMOUNT, BillProblem.DIVIDE, BillProblem.FEE -> ErrorCode.POSITIVE
                BillProblem.DISCOUNT -> ErrorCode.FORMAT
                BillProblem.ACCOUNT, BillProblem.SAME_ACCOUNT, BillProblem.BOTH_EXTERNAL -> ErrorCode.WRONG_CASH_ACCOUNT
                BillProblem.CATEGORY -> ErrorCode.FORMAT
                BillProblem.RATE -> ErrorCode.CURRENCY
            }) }
            val time = f.occurredAt.atZone(zone).toInstant().toEpochMilli()
            val amount = p.amountMinor!!
            if (f.tab == BillTab.TRANSFER) {
                val kind = when { f.fromExternal -> TransferKind.FROM_EXTERNAL; f.toExternal -> TransferKind.TO_EXTERNAL; else -> TransferKind.INTERNAL }
                val fee = if (kind == TransferKind.FROM_EXTERNAL) 0 else f.fee.minor(p.accountCurrency!!.fraction_digits) ?: 0
                return BillDraft(BillType.TRANSFER, time, amount, p.accountCurrency!!.code, 0,
                    if (kind == TransferKind.FROM_EXTERNAL) null else f.cashAccountId, amount, p.rate ?: BigDecimal.ONE,
                    p.rateSource ?: BillRateSource.SAME, kind, if (kind == TransferKind.TO_EXTERNAL) null else f.toCashAccountId,
                    when (kind) { TransferKind.TO_EXTERNAL -> null; TransferKind.FROM_EXTERNAL -> amount; else -> p.convertedMinor },
                    fee, if (kind == TransferKind.INTERNAL) "" else f.counterparty, countInStats = false, note = f.note,
                    images = f.images, tagIds = f.tagIds)
            }
            return BillDraft(if (f.tab == BillTab.INCOME) BillType.INCOME else BillType.EXPENSE, time, amount, p.currency!!.code,
                p.discountMinor, f.cashAccountId, p.convertedMinor!!, p.rate ?: BigDecimal.ONE, p.rateSource ?: BillRateSource.SAME,
                categoryId = f.categoryId, subCategoryId = f.subCategoryId, countInStats = f.countInStats, note = f.note,
                reimbursable = f.tab == BillTab.EXPENSE && f.reimbursable,
                counterparty = if (f.tab == BillTab.EXPENSE && f.reimbursable) f.payer else "", images = f.images,
                tagIds = f.tagIds)
        }

        /** Works out every figure the form shows and whether it can be saved. */
        fun preview(f: BillForm, accounts: List<BillAccountChoice>, settings: AppSettings?, fx: FxContext,
            dayRates: Map<String, BigDecimal>): BillPreview {
            val own = accounts.firstOrNull { it.cashAccountId == f.cashAccountId }
            if (f.tab == BillTab.TRANSFER) return transferPreview(f, accounts, settings, fx, dayRates)
            // On no account the bill keeps its own currency (the base one unless chosen) and is not converted.
            val currency = f.currencyCode?.let(Currency::of) ?: own?.currency ?: settings?.baseCurrency
            val accountCurrency = own?.currency ?: currency
            val digits = currency?.fraction_digits ?: 2
            val amount = f.amount.minor(digits)
            val entered = f.discount.minor(digits)
            val discount = when {
                entered == null -> 0L
                f.discountMode == DiscountMode.DISCOUNT -> entered
                amount != null -> amount - entered
                else -> 0L
            }
            val paid = amount?.let { it - discount }
            val cross = currency != null && accountCurrency != null && currency != accountCurrency
            var rate: BigDecimal? = null
            var source: BillRateSource? = null
            var converted: Long? = null
            // The rate is looked up whatever the amount, so an empty or zero amount never reads as a missing rate.
            // Only converting, and working a rate out of two amounts, need an amount above 0.
            val positive = paid?.takeIf { it > 0 }
            if (currency != null && accountCurrency != null) {
                if (!cross) { rate = BigDecimal.ONE; source = BillRateSource.SAME; converted = positive }
                else {
                    val typedAmount = f.accountAmount?.minor(accountCurrency.fraction_digits)
                    val typedRate = f.rate?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                    when {
                        positive != null && typedAmount != null && typedAmount > 0 -> {
                            converted = typedAmount; source = BillRateSource.DERIVED
                            rate = BillRules.derivedRate(positive, currency, typedAmount, accountCurrency)
                        }
                        typedRate != null -> {
                            rate = typedRate.setScale(BillRules.RATE_SCALE, RoundingMode.HALF_UP).stripTrailingZeros()
                            source = BillRateSource.ONE_TIME
                            converted = positive?.let { runCatching { BillRules.convert(it, currency, accountCurrency, rate) }.getOrNull() }
                        }
                        settings != null -> BillRates.suggest(currency, accountCurrency, settings, fx, dayRates)?.let { suggested ->
                            rate = suggested.rate; source = suggested.source
                            converted = positive?.let { runCatching { BillRules.convert(it, currency, accountCurrency, suggested.rate) }.getOrNull() }
                        }
                    }
                }
            }
            val missingRate = cross && rate == null
            val problem = when {
                f.amount.text.isNotEmpty() && f.amount.value(digits) == null -> BillProblem.DIVIDE
                amount == null || amount <= 0 -> BillProblem.AMOUNT
                discount < 0 || discount >= amount -> BillProblem.DISCOUNT
                f.cashAccountId != null && own == null -> BillProblem.ACCOUNT
                f.categoryId == null -> BillProblem.CATEGORY
                missingRate || converted == null || converted <= 0 -> BillProblem.RATE
                else -> null
            }
            return BillPreview(currency, accountCurrency, null, amount, discount, paid, converted, rate, source, cross,
                missingRate, problem)
        }

        private fun transferPreview(f: BillForm, accounts: List<BillAccountChoice>, settings: AppSettings?, fx: FxContext,
            dayRates: Map<String, BigDecimal>): BillPreview {
            val from = if (f.fromExternal) null else accounts.firstOrNull { it.cashAccountId == f.cashAccountId }
            val to = if (f.toExternal) null else accounts.firstOrNull { it.cashAccountId == f.toCashAccountId }
            // The amount is in the source's currency, or the receiving account's when money comes from outside.
            val currency = from?.currency ?: to?.currency
            val toCurrency = if (f.fromExternal) currency else to?.currency
            val amount = currency?.let { f.amount.minor(it.fraction_digits) }
            val cross = from != null && to != null && from.currency != to.currency
            var rate: BigDecimal? = BigDecimal.ONE
            var source: BillRateSource? = BillRateSource.SAME
            var received: Long? = amount
            if (cross) {
                val typedRate = f.rate?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                val suggestion = settings?.let { BillRates.suggest(from!!.currency, to!!.currency, it, fx, dayRates) }
                rate = typedRate?.setScale(BillRules.RATE_SCALE, RoundingMode.HALF_UP)?.stripTrailingZeros() ?: suggestion?.rate
                source = if (typedRate != null) BillRateSource.ONE_TIME else suggestion?.source
                received = f.toAmount.minor(to!!.currency.fraction_digits)
                // Whatever was typed, the stored rate has to give the received amount back exactly: if rounding means
                // it does not, the rate is worked out from the two amounts instead.
                if (amount != null && amount > 0 && received != null && received > 0 && rate != null &&
                    runCatching { BillRules.convert(amount, from.currency, to.currency, rate) }.getOrNull() != received) {
                    rate = BillRules.derivedRate(amount, from.currency, received, to.currency); source = BillRateSource.DERIVED
                }
            }
            val missingRate = cross && rate == null
            // Money from outside has no fee; any other comes out of the source with the amount.
            val fee = if (f.fromExternal) 0L else currency?.let { f.fee.minor(it.fraction_digits) } ?: 0L
            val problem = when {
                f.amount.text.isNotEmpty() && currency != null && f.amount.value(currency.fraction_digits) == null -> BillProblem.DIVIDE
                f.fromExternal && f.toExternal -> BillProblem.BOTH_EXTERNAL
                (!f.fromExternal && from == null) || (!f.toExternal && to == null) -> BillProblem.ACCOUNT
                from != null && to != null && from.cashAccountId == to.cashAccountId -> BillProblem.SAME_ACCOUNT
                amount == null || amount <= 0 -> BillProblem.AMOUNT
                fee <= -amount -> BillProblem.FEE
                missingRate || received == null || received <= 0 -> BillProblem.RATE
                else -> null
            }
            return BillPreview(currency, currency, toCurrency, amount, 0, amount, received, rate, source, cross, missingRate, problem)
        }

        internal fun encode(f: BillForm): String = JSONObject().apply {
            put("tab", f.tab.name); put("amount", f.amount.text); put("discount", f.discount.text)
            put("discountMode", f.discountMode.name); putOpt("currency", f.currencyCode); putOpt("cash", f.cashAccountId)
            put("chosen", f.accountChosen); put("fromExternal", f.fromExternal); putOpt("to", f.toCashAccountId)
            put("toExternal", f.toExternal); put("counterparty", f.counterparty); put("fee", f.fee.text)
            put("toAmount", f.toAmount.text); putOpt("rate", f.rate); put("rateInverted", f.rateInverted)
            putOpt("accountAmount", f.accountAmount?.text); put("edits", JSONArray(f.transferEdits.map { it.name }))
            putOpt("expense", f.expenseCategoryId); putOpt("expenseSub", f.expenseSubId)
            putOpt("income", f.incomeCategoryId); putOpt("incomeSub", f.incomeSubId); put("time", f.occurredAt.toString())
            put("count", f.countInStats); put("note", f.note); put("target", f.target.name)
            put("reimbursable", f.reimbursable); put("payer", f.payer)
            put("images", JSONArray(f.images.map { JSONObject().put("k", it.key).put("s", it.byteSize).put("w", it.width).put("h", it.height) }))
            put("savedImages", JSONArray(f.savedImages))
            putOpt("countedBefore", f.countedBeforeReimbursable); putOpt("autoNote", f.autoNote)
            put("tags", JSONArray(f.tagIds))
        }.toString()

        internal fun decode(text: String): BillForm? = runCatching {
            val o = JSONObject(text)
            fun long(key: String) = if (o.isNull(key) || !o.has(key)) null else o.getLong(key)
            fun string(key: String) = if (o.isNull(key) || !o.has(key)) null else o.getString(key)
            BillForm(BillTab.valueOf(o.getString("tab")), BillExpression(o.getString("amount")), BillExpression(o.getString("discount")),
                DiscountMode.valueOf(o.getString("discountMode")), string("currency"), long("cash"), o.getBoolean("chosen"),
                o.getBoolean("fromExternal"), long("to"), o.getBoolean("toExternal"), o.getString("counterparty"),
                BillExpression(o.getString("fee")), BillExpression(o.getString("toAmount")), string("rate"),
                o.getBoolean("rateInverted"), string("accountAmount")?.let(::BillExpression),
                o.getJSONArray("edits").let { a -> (0 until a.length()).map { TransferFigure.valueOf(a.getString(it)) } },
                long("expense"), long("expenseSub"), long("income"), long("incomeSub"),
                LocalDateTime.parse(o.getString("time")), o.getBoolean("count"), o.getString("note"), BillField.valueOf(o.getString("target")),
                o.optBoolean("reimbursable", false), o.optString("payer", ""),
                o.optJSONArray("images")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }
                    .map { BillImage(it.getString("k"), it.getLong("s"), it.getInt("w"), it.getInt("h")) } }.orEmpty(),
                o.optJSONArray("savedImages")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                if (o.has("countedBefore")) o.getBoolean("countedBefore") else null, string("autoNote"),
                o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.getLong(it) } }.orEmpty())
        }.getOrNull()
    }
}
