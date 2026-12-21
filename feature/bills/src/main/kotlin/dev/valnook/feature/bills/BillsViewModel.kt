package dev.valnook.feature.bills

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillCounter
import dev.valnook.domain.repository.BillRepository
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

/** Which bills the list shows; every part narrows it, null meaning no limit. */
data class BillFilter(
    val type: BillType? = null,
    val categoryId: Long? = null,
    val cashAccountId: Long? = null,
    /** True: only bills counted in income and expense; false: only those left out. */
    val counted: Boolean? = null,
    /** Bills with any of these tags; a refund or reimbursement goes by its bill's. Empty: any. */
    val tagIds: Set<Long> = emptySet(),
    /** Only bills without tags; never set together with [tagIds]. */
    val untagged: Boolean = false,
) {
    val active: Boolean get() = type != null || categoryId != null || cashAccountId != null || counted != null ||
        tagIds.isNotEmpty() || untagged

    /**
     * A type keeps the bills its total counts, by [listedType]. A top-level category matches its bills and its
     * sub-categories' (a bill's sub-category always belongs to its category); a sub-category matches only its own.
     */
    fun matches(bill: Bill): Boolean =
        (type == null || bill.listedType == type) &&
            (categoryId == null || bill.categoryId == categoryId || bill.subCategoryId == categoryId) &&
            (cashAccountId == null || bill.cashAccountId == cashAccountId || bill.toCashAccountId == cashAccountId) &&
            (counted == null || (bill.type != BillType.TRANSFER && bill.counted == counted)) &&
            (tagIds.isEmpty() || bill.tagIds.any { it in tagIds }) &&
            (!untagged || bill.tagIds.isEmpty())

    /** Adds tag [id] to the tags looked for, or takes it out; "untagged" goes, as the two cannot both hold. */
    fun withTag(id: Long): BillFilter = copy(tagIds = if (id in tagIds) tagIds - id else tagIds + id, untagged = false)

    /** Looks only for bills without tags, or stops; the tags looked for go, as the two cannot both hold. */
    fun withUntagged(on: Boolean): BillFilter = copy(untagged = on, tagIds = if (on) emptySet() else tagIds)

    /** Picks [category] (null: any), and the type of its kind with it, so the two never contradict each other. */
    fun withCategory(category: BillCategory?): BillFilter =
        if (category == null) copy(categoryId = null) else copy(categoryId = category.id, type = category.kind.billType)

    /**
     * Picks [type] (null: any). The category goes when it cannot match that type: always for a transfer, which has
     * none, and when it is of the other kind. [categories] are looked up for the current category's kind.
     */
    fun withType(type: BillType?, categories: Map<Long, BillCategory>): BillFilter {
        val kind = categoryId?.let(categories::get)?.kind
        val conflicts = type == BillType.TRANSFER || (type != null && kind != null && kind.billType != type)
        return copy(type = type, categoryId = if (conflicts) null else categoryId)
    }
}

/**
 * The type a bill is listed under by the type filter, so that a type lists exactly the bills its total counts: a
 * refund or reimbursement comes off the expense it belongs to, so it is listed under expense; no bill comes off
 * income. Every other bill is listed under its own type.
 */
val Bill.listedType: BillType get() = if (isSettlement) BillType.EXPENSE else type

/**
 * A stretch of bills: one month, one year, or everything. A note search looks there besides the month on screen (the
 * default, null); a tag's page counts its bills there.
 */
sealed interface BillSearchScope {
    data class Month(val month: YearMonth) : BillSearchScope
    data class Year(val year: Int) : BillSearchScope
    data object All : BillSearchScope

    fun encode(): String = when (this) { is Month -> "M:$month"; is Year -> "Y:$year"; All -> "ALL" }

    companion object {
        fun decode(text: String?): BillSearchScope? = when {
            text == null -> null
            text == "ALL" -> All
            text.startsWith("M:") -> runCatching { Month(YearMonth.parse(text.removePrefix("M:"))) }.getOrNull()
            text.startsWith("Y:") -> text.removePrefix("Y:").toIntOrNull()?.let(::Year)
            else -> null
        }
    }
}

data class BillDay(val date: LocalDate, val bills: List<Bill>, val totals: BillTotals)

data class BillsState(
    val month: YearMonth,
    val query: String,
    val filter: BillFilter,
    val days: List<BillDay> = emptyList(),
    /**
     * The header's expense and income: of the bills the filter keeps while one is set, of every bill in the month
     * (or cycle) otherwise. Null while searching, and while the type filter keeps only transfers, which are neither.
     */
    val monthTotals: BillTotals? = null,
    /** How many bills the list shows while a filter narrows it; null when the header counts the whole month. */
    val filteredCount: Int? = null,
    /** The search found as many bills as it fetches at most: older matches are left out. */
    val searchCapped: Boolean = false,
    val categories: Map<Long, BillCategory> = emptyMap(),
    val allCategories: List<BillCategory> = emptyList(),
    /** Every tag by id, hidden ones included: a row shows its bill's tags whether or not they are hidden. */
    val tags: Map<Long, BillTag> = emptyMap(),
    val tagList: List<BillTag> = emptyList(),
    val accounts: Map<Long, BillAccountChoice> = emptyMap(),
    val accountList: List<BillAccountChoice> = emptyList(),
    val base: Currency? = null,
    val loaded: Boolean = false,
    val firstMonth: YearMonth? = null,
    /** Where a search looks; null is the month on screen. */
    val scope: BillSearchScope? = null,
    /** The months and years there are bills in, newest first, to search one of. */
    val months: List<YearMonth> = emptyList(),
    /** The billing cycle shown instead of [month]; only while the account filter is a credit card with a statement day. */
    val cycle: CreditCycle? = null,
    /** That card's statement settings, to page its cycles; null when the account filter is not such a card. */
    val cycleProfile: CreditAccountProfile? = null,
    /** The card's cycle that holds today, and its cycles to choose from, newest first. */
    val currentCycle: CreditCycle? = null,
    val cycles: List<CreditCycle> = emptyList(),
    val showAccountGroup: Boolean = false,
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BillsViewModel(
    private val bills: BillRepository,
    settings: Flow<AppSettings>,
    fx: Flow<FxContext>,
    private val clock: Clock,
    private val saved: SavedStateHandle,
    /** The month to open on when none was saved; this month when null. */
    initialMonth: YearMonth? = null,
    /** The filter to open with when none was saved. */
    initialFilter: BillFilter = BillFilter(),
    private val ledgerZone: StateFlow<java.time.ZoneId> = MutableStateFlow(clock.zone),
) : ViewModel() {
    private val month = MutableStateFlow(saved.get<String>("month")?.let(YearMonth::parse) ?: initialMonth ?: YearMonth.now(clock))
    private val query = MutableStateFlow(saved.get<String>("query") ?: "")
    // A change saves every part, even an empty one, so with none of them saved the filter was never changed.
    private val filter = MutableStateFlow(if (FILTER_KEYS.none(saved::contains)) initialFilter else BillFilter(
        saved.get<String>("type")?.let(BillType::valueOf), saved.get<Long>("category"), saved.get<Long>("account"),
        saved.get<Boolean>("counted"), saved.get<LongArray>("tags")?.toSet().orEmpty(), saved.get<Boolean>("untagged") ?: false))

    private val scope = MutableStateFlow(BillSearchScope.decode(saved.get<String>("scope")))
    /** The statement month of the cycle shown, while the account filter is a credit card; null shows [month]. */
    private val cycleMonth = MutableStateFlow(saved.get<String>("cycle")?.let(YearMonth::parse))

    private val counter = BillCounter(bills, settings, fx) { clock.zone }
    private val accountChoices = bills.observeAccountChoices().shareIn(viewModelScope, SharingStarted.Eagerly, 1)
    private val categoryList = bills.observeCategories().shareIn(viewModelScope, SharingStarted.Eagerly, 1)
    private val tagList = bills.observeTags().shareIn(viewModelScope, SharingStarted.Eagerly, 1)

    init {
        // A tag deleted or merged away while it is filtered by leaves the filter, not an empty list nobody can clear.
        viewModelScope.launch {
            tagList.collect { list ->
                val known = list.mapTo(mutableSetOf()) { it.id }
                updateFilter { f -> f.copy(tagIds = f.tagIds.filterTo(mutableSetOf()) { it in known }) }
            }
        }
    }
    /** The latest categories by id, to keep the type and category filters consistent. */
    private val categoryMap = categoryList.map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /**
     * The cycle to list and the card it is for, once the card's statement settings are known; null lists [month].
     * Without a cycle chosen it does not wait for the accounts, so a month is asked for at once.
     */
    private val cycle = cycleMonth.flatMapLatest { m ->
        if (m == null) flowOf(null) else combine(filter, accountChoices) { f, accounts ->
            val profile = cycleProfile(f, accounts) ?: return@combine null
            runCatching { CreditBillingCalendar.cycle(m, profile) }.getOrNull()?.let { CardCycle(f.cashAccountId, it) }
        }
    }.distinctUntilChanged()

    private val listed = combine(combine(month, query, scope, cycle) { m, q, s, c -> Request(m, q.trim(), s, c) }, ledgerZone) {
        req, zone -> req to zone
    }.flatMapLatest { (req, zone) ->
        val (m, q, s, card) = req
        fun start(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val c = card?.cycle
        val found = if (q.isEmpty()) {
            if (c != null) bills.observeRange(c.start, c.end.plusDays(1), zone) else bills.observeMonth(m, zone)
        } else {
            fun search(from: LocalDate?, until: LocalDate?) =
                bills.observeSearch(q, from?.let(::start), until?.let(::start), SEARCH_LIMIT)
            when (s) {
                null -> if (c != null) search(c.start, c.end.plusDays(1)) else search(m.atDay(1), m.plusMonths(1).atDay(1))
                is BillSearchScope.Month -> search(s.month.atDay(1), s.month.plusMonths(1).atDay(1))
                is BillSearchScope.Year -> search(LocalDate.of(s.year, 1, 1), LocalDate.of(s.year + 1, 1, 1))
                BillSearchScope.All -> search(null, null)
            }
        }
        // Each list is counted at its own days' rates, so the month and day totals agree with the statistics.
        found.flatMapLatest { list ->
            // The search fetches the newest matches only; a full fetch may have left older ones out.
            val capped = q.isNotEmpty() && list.size >= SEARCH_LIMIT
            counter.observe(list).map { Fetched(m, q, s, card, it, capped) }
        }
    }

    val state: StateFlow<BillsState> = combine(listed, filter, combine(categoryList, tagList, ::Pair), accountChoices,
        bills.observeFirstBillAt()) { fetched, filterValue, (categories, tags), accounts, first ->
        // A cycle listed for another account than the filter's now is not loaded yet: the account changed and the
        // month is still being asked for. The screen keeps what it shows until then, as for another month.
        if (fetched.cycle != null && fetched.cycle.cashAccountId != filterValue.cashAccountId) return@combine null
        val listed = Listed(fetched.month, fetched.query, filterValue, fetched.counting.bills, fetched.scope)
        val counting = fetched.counting
        val shown = listed.bills.filter(listed.filter::matches)
        val days = shown.groupBy(counting::dateOf)
            .map { (date, list) -> BillDay(date, list, counting.totals(list)) }.sortedByDescending { it.date }
        val firstMonth = first?.let { YearMonth.from(Instant.ofEpochMilli(it).atZone(clock.zone)) }
        val profile = cycleProfile(listed.filter, accounts)
        val today = LocalDate.now(clock)
        val current = profile?.let { runCatching { CreditBillingCalendar.currentCycle(today, it) }.getOrNull() }
        val shownCycle = fetched.cycle?.cycle?.takeIf { profile != null }
        // With a filter set (a cycle always has one: its card), the header counts what the list shows; without one,
        // every bill in the month. A search shows none: its matches can come from any month. Transfers alone have
        // none either: they are neither income nor expense, so the header only counts them.
        val narrowed = listed.query.isEmpty() && listed.filter.active
        val totals = when {
            listed.query.isNotEmpty() || listed.filter.type == BillType.TRANSFER -> null
            narrowed -> counting.totals(shown)
            else -> counting.totals()
        }
        BillsState(listed.month, listed.query, listed.filter, days, totals,
            if (narrowed) shown.size else null, fetched.capped,
            categories.associateBy { it.id }, categories, tags.associateBy { it.id }, tags,
            accounts.associateBy { it.cashAccountId }, accounts,
            counting.base, true, firstMonth,
            listed.scope, first?.let { firstAt ->
                val from = YearMonth.from(Instant.ofEpochMilli(firstAt).atZone(clock.zone))
                val to = maxOf(YearMonth.now(clock), listed.month)
                generateSequence(to) { it.minusMonths(1) }.takeWhile { !it.isBefore(from) }.toList()
            } ?: listOf(listed.month), shownCycle, profile?.takeIf { current != null }, current,
            if (profile == null || current == null) emptyList() else cycleChoices(profile, current, firstMonth, shownCycle))
    }.filterNotNull().stateIn(viewModelScope, SharingStarted.Eagerly, BillsState(month.value, query.value, filter.value))

    /** The filtered account's statement settings, when it is a credit card that has them. */
    private fun cycleProfile(filter: BillFilter, accounts: List<BillAccountChoice>): CreditAccountProfile? =
        filter.cashAccountId?.let { id -> accounts.firstOrNull { it.cashAccountId == id }?.creditProfile }

    /**
     * The card's cycles to pick from, newest first: from the one holding today back to the one holding the first bill,
     * at most [CYCLE_CHOICES]; the one shown is kept when it is outside them.
     */
    private fun cycleChoices(profile: CreditAccountProfile, current: CreditCycle, firstMonth: YearMonth?,
        shown: CreditCycle?): List<CreditCycle> {
        val list = generateSequence(current) { CreditBillingCalendar.cycle(it.month.minusMonths(1), profile) }
            .takeWhile { firstMonth == null || !it.end.isBefore(firstMonth.atDay(1)) }.take(CYCLE_CHOICES).toList()
            .ifEmpty { listOf(current) }
        return if (shown == null || shown in list) list else (list + shown).sortedByDescending { it.start }
    }

    /** A card's cycle as asked for: [cashAccountId] is the account filter it was worked out for. */
    private data class CardCycle(val cashAccountId: Long?, val cycle: CreditCycle)

    private data class Request(val month: YearMonth, val query: String, val scope: BillSearchScope?, val cycle: CardCycle?)

    private data class Fetched(val month: YearMonth, val query: String, val scope: BillSearchScope?,
        val cycle: CardCycle?, val counting: BillCounting, val capped: Boolean)

    private data class Listed(val month: YearMonth, val query: String, val filter: BillFilter, val bills: List<Bill>,
        val scope: BillSearchScope?)

    fun setMonth(value: YearMonth) { month.value = value; saved["month"] = value.toString() }
    fun setQuery(value: String) { query.value = value; saved["query"] = value }
    /** Null searches the month on screen. */
    fun setScope(value: BillSearchScope?) { scope.value = value; saved["scope"] = value?.encode() }
    /** Shows the credit card's cycle with its statement in [statementMonth]; null goes back to the month. */
    fun setCycle(statementMonth: YearMonth?) { cycleMonth.value = statementMonth; saved["cycle"] = statementMonth?.toString() }

    /**
     * Changes the filter from its latest value, not from what the screen last showed: the shown state can lag behind
     * while bills load, and a change built on it would undo the one before.
     */
    fun updateFilter(change: (BillFilter) -> BillFilter) {
        val before = filter.value
        val value = change(before)
        if (value == before) return
        // A cycle belongs to the card it was chosen for; it goes before the new account is seen.
        if (value.cashAccountId != before.cashAccountId) setCycle(null)
        filter.value = value
        saved["type"] = value.type?.name; saved["category"] = value.categoryId
        saved["account"] = value.cashAccountId; saved["counted"] = value.counted
        saved["tags"] = value.tagIds.toLongArray(); saved["untagged"] = value.untagged
    }

    /** The category goes with a type it cannot match (see [BillFilter.withType]). */
    fun setType(type: BillType?) = updateFilter { it.withType(type, categoryMap.value) }
    /** The type follows the category's kind (see [BillFilter.withCategory]). */
    fun setCategory(categoryId: Long?) = updateFilter { it.withCategory(categoryId?.let(categoryMap.value::get)) }
    fun setAccount(cashAccountId: Long?) = updateFilter { it.copy(cashAccountId = cashAccountId) }
    fun setCounted(counted: Boolean?) = updateFilter { it.copy(counted = counted) }
    fun toggleTag(id: Long) = updateFilter { it.withTag(id) }
    fun setUntagged(on: Boolean) = updateFilter { it.withUntagged(on) }
    /** Looks for bills with any tag again. */
    fun clearTags() = updateFilter { it.copy(tagIds = emptySet(), untagged = false) }
    /** Clears every filter; with the account gone, a cycle goes back to the month. */
    fun clearFilter() = updateFilter { BillFilter() }
}

/** Where [BillsViewModel] saves the parts of its filter. */
private val FILTER_KEYS = listOf("type", "category", "account", "counted", "tags", "untagged")

/** How many of a card's cycles the cycle filter offers, newest first: two years. */
private const val CYCLE_CHOICES = 24

/** The most bills a note search fetches, newest first. */
internal const val SEARCH_LIMIT = 500
