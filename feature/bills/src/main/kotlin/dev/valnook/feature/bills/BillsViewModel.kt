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
) {
    val active: Boolean get() = type != null || categoryId != null || cashAccountId != null || counted != null

    fun matches(bill: Bill): Boolean =
        (type == null || bill.type == type) &&
            (categoryId == null || bill.categoryId == categoryId || bill.subCategoryId == categoryId) &&
            (cashAccountId == null || bill.cashAccountId == cashAccountId || bill.toCashAccountId == cashAccountId) &&
            (counted == null || (bill.type != BillType.TRANSFER && bill.counted == counted))
}

/** Where a note search looks besides the month on screen (the default, null): another month, a year, or everywhere. */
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
    val monthTotals: BillTotals? = null,
    val categories: Map<Long, BillCategory> = emptyMap(),
    val allCategories: List<BillCategory> = emptyList(),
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
) : ViewModel() {
    private val month = MutableStateFlow(saved.get<String>("month")?.let(YearMonth::parse) ?: initialMonth ?: YearMonth.now(clock))
    private val query = MutableStateFlow(saved.get<String>("query") ?: "")
    private val filter = MutableStateFlow(BillFilter(
        saved.get<String>("type")?.let(BillType::valueOf), saved.get<Long>("category"), saved.get<Long>("account"),
        saved.get<Boolean>("counted")))

    private val scope = MutableStateFlow(BillSearchScope.decode(saved.get<String>("scope")))
    /** The statement month of the cycle shown, while the account filter is a credit card; null shows [month]. */
    private val cycleMonth = MutableStateFlow(saved.get<String>("cycle")?.let(YearMonth::parse))

    private val counter = BillCounter(bills, settings, fx, clock.zone)
    private val accountChoices = bills.observeAccountChoices().shareIn(viewModelScope, SharingStarted.Eagerly, 1)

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

    private val listed = combine(month, query, scope, cycle) { m, q, s, c -> Request(m, q.trim(), s, c) }.flatMapLatest { (m, q, s, card) ->
        fun start(day: LocalDate) = day.atStartOfDay(clock.zone).toInstant().toEpochMilli()
        val c = card?.cycle
        val found = if (q.isEmpty()) {
            if (c != null) bills.observeRange(c.start, c.end.plusDays(1), clock.zone) else bills.observeMonth(m, clock.zone)
        } else {
            when (s) {
                null -> if (c != null) bills.observeSearch(q, start(c.start), start(c.end.plusDays(1)))
                    else bills.observeSearch(q, start(m.atDay(1)), start(m.plusMonths(1).atDay(1)))
                is BillSearchScope.Month -> bills.observeSearch(q, start(s.month.atDay(1)), start(s.month.plusMonths(1).atDay(1)))
                is BillSearchScope.Year -> bills.observeSearch(q, start(java.time.LocalDate.of(s.year, 1, 1)),
                    start(java.time.LocalDate.of(s.year + 1, 1, 1)))
                BillSearchScope.All -> bills.observeSearch(q, null, null)
            }
        }
        // Each list is counted at its own days' rates, so the month and day totals agree with the statistics.
        found.flatMapLatest { list -> counter.observe(list).map { Fetched(m, q, s, card, it) } }
    }

    val state: StateFlow<BillsState> = combine(listed, filter, bills.observeCategories(), accountChoices,
        bills.observeFirstBillAt()) { fetched, filterValue, categories, accounts, first ->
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
        // A cycle is one card's: its header counts what the list shows, where a month's counts every bill in it.
        val shownCycle = fetched.cycle?.cycle?.takeIf { profile != null }
        BillsState(listed.month, listed.query, listed.filter, days,
            if (listed.query.isNotEmpty()) null else if (shownCycle != null) counting.totals(shown) else counting.totals(),
            categories.associateBy { it.id }, categories, accounts.associateBy { it.cashAccountId }, accounts,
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
        val cycle: CardCycle?, val counting: BillCounting)

    private data class Listed(val month: YearMonth, val query: String, val filter: BillFilter, val bills: List<Bill>,
        val scope: BillSearchScope?)

    fun setMonth(value: YearMonth) { month.value = value; saved["month"] = value.toString() }
    fun setQuery(value: String) { query.value = value; saved["query"] = value }
    /** Null searches the month on screen. */
    fun setScope(value: BillSearchScope?) { scope.value = value; saved["scope"] = value?.encode() }
    /** Shows the credit card's cycle with its statement in [statementMonth]; null goes back to the month. */
    fun setCycle(statementMonth: YearMonth?) { cycleMonth.value = statementMonth; saved["cycle"] = statementMonth?.toString() }
    fun setFilter(value: BillFilter) {
        // A cycle belongs to the card it was chosen for.
        if (value.cashAccountId != filter.value.cashAccountId) setCycle(null)
        filter.value = value
        saved["type"] = value.type?.name; saved["category"] = value.categoryId
        saved["account"] = value.cashAccountId; saved["counted"] = value.counted
    }
}

/** How many of a card's cycles the cycle filter offers, newest first: two years. */
private const val CYCLE_CHOICES = 24
