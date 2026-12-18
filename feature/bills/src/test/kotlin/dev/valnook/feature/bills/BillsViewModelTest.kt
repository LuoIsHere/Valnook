package dev.valnook.feature.bills

import androidx.lifecycle.SavedStateHandle
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** The bill list's filters, and a credit card read by billing cycle instead of by month. Synthetic data only. */
@OptIn(ExperimentalCoroutinesApi::class)
class BillsViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = Clock.fixed(Instant.parse("2026-11-20T04:00:00Z"), zone)
    private val cny = Currency.of("CNY")

    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private fun choice(id: Long, name: String, profile: CreditAccountProfile?) = BillAccountChoice(id, 1, "Synthetic bank",
        name, cny, 0, profile != null, null, false, 0, true, 0, id, "account_balance", null, profile)
    private val card = choice(5, "Synthetic card", CreditAccountProfile(null, 7, CreditDueRule.AfterStatementDays(20), null))
    private val savings = choice(6, "Synthetic savings", null)
    private val otherCard = choice(7, "Synthetic card two", CreditAccountProfile(null, 15, CreditDueRule.AfterStatementDays(20), null))

    private var nextId = 1L
    private fun bill(on: String, amount: Long, account: Long, type: BillType = BillType.EXPENSE, category: Long? = FOOD,
        sub: Long? = null, counted: Boolean = true, note: String = "", tags: List<Long> = emptyList()) = Bill(
        id = nextId++, type = type, occurredAtMs = at(LocalDate.parse(on)), amountMinor = amount, currency = cny,
        discountMinor = 0, cashAccountId = account, accountCurrency = cny, accountAmountMinor = amount, rate = BigDecimal.ONE,
        rateSource = BillRateSource.SAME, transferKind = null, toCashAccountId = null, toCurrency = null, toAmountMinor = null,
        feeMinor = 0, counterparty = "", categoryId = category, subCategoryId = sub, countInStats = counted, reimbursable = false,
        reimburseState = ReimburseState.NONE, parentId = null, note = note, revision = 1, createdAtMs = 0, updatedAtMs = 0,
        tagIds = tags)
    private fun at(day: LocalDate) = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun category(id: Long, kind: BillCategoryKind, parent: Long? = null) = BillCategory(id, kind, parent, null,
        "Synthetic $id", "circle", "grey", id, false, null, 1)
    private val categories = listOf(category(FOOD, BillCategoryKind.EXPENSE), category(TRAVEL, BillCategoryKind.EXPENSE),
        category(PAY, BillCategoryKind.INCOME), category(LUNCH, BillCategoryKind.EXPENSE, FOOD),
        category(DINNER, BillCategoryKind.EXPENSE, FOOD))

    /** One card bill in the cycle that ended on 11/7, one in this one, and a savings bill in this one. */
    private var all = listOf(bill("2026-10-30", 6_000, 5), bill("2026-11-10", 12_000, 5), bill("2026-11-10", 500, 6))
    /** What a note search finds, whatever its words and dates. */
    private var found = emptyList<Bill>()
    private val ranges = mutableListOf<Pair<LocalDate, LocalDate>>()
    private val months = mutableListOf<YearMonth>()
    /** While set, a month's bills and the accounts come only once it completes: a query still running. */
    private var monthHeld: CompletableDeferred<Unit>? = null
    private var accountsHeld: CompletableDeferred<Unit>? = null

    private val tags = kotlinx.coroutines.flow.MutableStateFlow(listOf(1L, 2L).map { BillTag(it, "Synthetic $it", "blue", it, false, 1) })

    private val bills = object : BillRepository {
        override fun observeCategories() = flowOf(categories)
        override fun observeTags() = tags
        override fun observeBill(billId: Long) = flowOf<Bill?>(null)
        override fun observeMonth(month: YearMonth, zone: ZoneId): Flow<List<Bill>> {
            months += month
            return flow {
                monthHeld?.await()
                emit(all.filter { YearMonth.from(Instant.ofEpochMilli(it.occurredAtMs).atZone(zone)) == month })
            }
        }
        override fun observeRange(from: LocalDate, until: LocalDate, zone: ZoneId): Flow<List<Bill>> {
            ranges += from to until
            return flowOf(all.filter { it.occurredAtMs >= at(from).minusNoon() && it.occurredAtMs < at(until).minusNoon() })
        }
        override fun observeSearch(query: String, limit: Int) = flowOf(found.take(limit))
        override fun observeSearch(query: String, startMs: Long?, endMs: Long?, limit: Int) = flowOf(found.take(limit))
        override fun observeFirstBillAt() = flowOf<Long?>(all.minOf { it.occurredAtMs })
        override fun observeAccountChoices() = flow {
            accountsHeld?.await()
            emit(listOf(card, savings, otherCard))
        }
        override fun observeRecentNotes(categoryId: Long, subCategoryId: Long?, limit: Int) = flowOf(emptyList<String>())
        override suspend fun categoryUsage(categoryId: Long) = 0
    }
    private fun Long.minusNoon() = this - 12 * 3_600_000L

    private fun viewModel(saved: SavedStateHandle = SavedStateHandle()) =
        BillsViewModel(bills, flowOf(AppSettings(cny, emptyList())), flowOf(FxContext()), clock, saved)

    private fun cycle(start: String, end: String) = CreditCycle(LocalDate.parse(start), LocalDate.parse(end),
        LocalDate.parse(end), LocalDate.parse(end).plusDays(20))

    @Test fun a_card_can_be_read_by_cycle_with_its_own_totals() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val vm = viewModel(saved)
        assertNull("a month by default", vm.state.value.cycleProfile)
        vm.setAccount(5)
        val current = cycle("2026-11-08", "2026-12-07")
        assertEquals(current, vm.state.value.currentCycle)
        // From this cycle back to the one with the first bill in it.
        assertEquals(listOf(current, cycle("2026-10-08", "2026-11-07"), cycle("2026-09-08", "2026-10-07")),
            vm.state.value.cycles)
        assertNull(vm.state.value.cycle)

        vm.setCycle(YearMonth.of(2026, 11))
        assertEquals(cycle("2026-10-08", "2026-11-07"), vm.state.value.cycle)
        assertEquals(LocalDate.parse("2026-10-08") to LocalDate.parse("2026-11-08"), ranges.last())
        assertEquals(listOf(LocalDate.parse("2026-10-30")), vm.state.value.days.map { it.date })
        // The header counts the card's bills in the cycle, not the month's bills of every account.
        assertEquals(BigDecimal("60.00"), vm.state.value.monthTotals!!.expense.setScale(2))
        assertEquals("2026-11", saved.get<String>("cycle"))

        vm.setCycle(YearMonth.of(2026, 12))
        assertEquals(current, vm.state.value.cycle)
        assertEquals(BigDecimal("120.00"), vm.state.value.monthTotals!!.expense.setScale(2))

        // Another account leaves the cycle; the month is shown again, counted for that account.
        vm.setAccount(6)
        assertNull(vm.state.value.cycle)
        assertNull(vm.state.value.cycleProfile)
        assertTrue(vm.state.value.cycles.isEmpty())
        assertNull(saved.get<String>("cycle"))
        assertEquals(BigDecimal("5.00"), vm.state.value.monthTotals!!.expense.setScale(2))
        assertEquals(1, vm.state.value.filteredCount)
    }

    @Test fun a_saved_cycle_comes_back_after_the_process_is_gone() = runTest(dispatcher) {
        val vm = viewModel(SavedStateHandle(mapOf("account" to 5L, "cycle" to "2026-12")))
        assertEquals(cycle("2026-11-08", "2026-12-07"), vm.state.value.cycle)
        assertEquals(listOf(LocalDate.parse("2026-11-10")), vm.state.value.days.map { it.date })
        assertEquals(1, vm.state.value.days.single().bills.size)
    }

    @Test fun another_account_never_shows_the_cycle_of_the_card_before_while_its_month_loads() = runTest(dispatcher) {
        val vm = viewModel(SavedStateHandle(mapOf("account" to 5L, "cycle" to "2026-11")))
        val first = cycle("2026-10-08", "2026-11-07")
        assertEquals(first, vm.state.value.cycle)
        val seen = mutableListOf<BillsState>()
        backgroundScope.launch { vm.state.collect { seen += it } }

        val loading = CompletableDeferred<Unit>()
        monthHeld = loading
        vm.setAccount(7)
        vm.clearFilter()
        // Until the month comes, the screen keeps the first card's cycle as it was.
        assertEquals(BillFilter(cashAccountId = 5), vm.state.value.filter)
        assertEquals(first, vm.state.value.cycle)

        loading.complete(Unit)
        assertEquals(BillFilter(), vm.state.value.filter)
        assertNull(vm.state.value.cycle)
        assertEquals(BigDecimal("125.00"), vm.state.value.monthTotals!!.expense.setScale(2))
        // Nothing on the way paired another account with that cycle, or with its bills and totals.
        assertTrue(seen.filter { it.filter.cashAccountId != 5L }.all {
            it.cycle == null && it.monthTotals!!.expense.compareTo(BigDecimal("125")) == 0
        })
    }

    @Test fun a_month_is_asked_for_without_waiting_for_the_accounts() = runTest(dispatcher) {
        val accounts = CompletableDeferred<Unit>()
        accountsHeld = accounts
        val vm = viewModel()
        assertEquals(listOf(YearMonth.of(2026, 11)), months)
        assertFalse(vm.state.value.loaded)

        accounts.complete(Unit)
        assertTrue(vm.state.value.loaded)
        assertEquals(BigDecimal("125.00"), vm.state.value.monthTotals!!.expense.setScale(2))
    }

    /** November: lunch, dinner and plain food on the savings account, travel on the card, and pay. */
    private fun november() {
        all = listOf(bill("2026-11-03", 3_000, 6, sub = LUNCH), bill("2026-11-04", 2_000, 6, sub = DINNER),
            bill("2026-11-05", 1_000, 6), bill("2026-11-06", 700, 5, category = TRAVEL),
            bill("2026-11-07", 100_000, 6, type = BillType.INCOME, category = PAY),
            bill("2026-11-08", 400, 6, counted = false))
    }

    private fun BillsViewModel.listed() = state.value.days.flatMap { it.bills }.map { it.amountMinor }.sorted()
    private fun BillsViewModel.expense() = state.value.monthTotals!!.expense.setScale(2)

    @Test fun a_category_keeps_its_subcategories_and_a_subcategory_only_its_own() = runTest(dispatcher) {
        november()
        val vm = viewModel()
        vm.setCategory(FOOD)
        // The one left out of income and expense is still food; it is listed, not counted.
        assertEquals(listOf(400L, 1_000L, 2_000L, 3_000L), vm.listed())
        assertEquals(BigDecimal("60.00"), vm.expense())
        vm.setCategory(LUNCH)
        assertEquals(listOf(3_000L), vm.listed())
        assertEquals(BigDecimal("30.00"), vm.expense())
        assertEquals(1, vm.state.value.filteredCount)
    }

    @Test fun the_header_counts_the_filtered_bills_while_a_filter_is_set_and_the_whole_month_otherwise() = runTest(dispatcher) {
        november()
        val vm = viewModel()
        assertEquals(BigDecimal("67.00"), vm.expense())
        assertEquals(BigDecimal("1000.00"), vm.state.value.monthTotals!!.income.setScale(2))
        assertNull(vm.state.value.filteredCount)

        vm.setAccount(5)
        assertEquals(BigDecimal("7.00"), vm.expense())
        assertEquals(1, vm.state.value.filteredCount)
        vm.setAccount(null)
        vm.setType(BillType.INCOME)
        assertEquals(BigDecimal("0.00"), vm.expense())
        assertEquals(BigDecimal("1000.00"), vm.state.value.monthTotals!!.income.setScale(2))
        vm.setType(null)
        vm.setCounted(false)
        assertEquals(listOf(400L), vm.listed())
        assertEquals(BigDecimal("0.00"), vm.expense())
        assertEquals(1, vm.state.value.filteredCount)

        vm.clearFilter()
        assertEquals(BigDecimal("67.00"), vm.expense())
        assertNull(vm.state.value.filteredCount)

        // A search has no header totals, filtered or not.
        found = all
        vm.setCategory(FOOD)
        vm.setQuery("Synthetic")
        assertNull(vm.state.value.monthTotals)
        assertNull(vm.state.value.filteredCount)
        assertEquals(4, vm.state.value.days.sumOf { it.bills.size })
    }

    @Test fun the_expense_type_lists_the_refunds_and_reimbursements_its_total_nets_out() = runTest(dispatcher) {
        november()
        // 10.00 of lunch came back as a refund, 2.00 of travel as a reimbursement; both carry their expense's category.
        val lunch = all[0].copy(refundedMinor = 1_000)
        val travel = all[3].copy(reimbursedMinor = 200)
        val refund = bill("2026-11-09", 1_000, 6, type = BillType.REFUND, sub = LUNCH).copy(parentId = lunch.id)
        val repaid = bill("2026-11-10", 200, 5, type = BillType.REIMBURSEMENT, category = TRAVEL).copy(parentId = travel.id)
        all = listOf(lunch, all[1], all[2], travel, all[4], all[5], refund, repaid)
        val vm = viewModel()
        assertEquals(BigDecimal("55.00"), vm.expense())

        vm.setCategory(LUNCH)
        assertEquals(listOf(1_000L, 3_000L), vm.listed())
        assertEquals(BigDecimal("20.00"), vm.expense())
        assertEquals(2, vm.state.value.filteredCount)
        vm.setCategory(null)
        assertEquals(BillType.EXPENSE, vm.state.value.filter.type)
        assertEquals(listOf(200L, 400L, 700L, 1_000L, 1_000L, 2_000L, 3_000L), vm.listed())
        assertEquals(BigDecimal("55.00"), vm.expense())
        // Neither comes off income.
        vm.setType(BillType.INCOME)
        assertEquals(listOf(100_000L), vm.listed())
        assertFalse(BillFilter(type = BillType.INCOME).matches(refund))
    }

    @Test fun transfers_alone_are_counted_without_totals() = runTest(dispatcher) {
        november()
        all = all + bill("2026-11-09", 5_000, 6, type = BillType.TRANSFER, category = null)
        val vm = viewModel()
        vm.setType(BillType.TRANSFER)
        assertEquals(listOf(5_000L), vm.listed())
        assertNull(vm.state.value.monthTotals)
        assertEquals(1, vm.state.value.filteredCount)
        vm.setType(BillType.EXPENSE)
        assertEquals(BigDecimal("67.00"), vm.expense())
    }

    @Test fun the_filter_summary_never_names_the_type() {
        // The type alone leaves nothing to sum up.
        assertNull(FilterLabels(null, null, null, null).summary())
        assertEquals("Food · Synthetic bank · Counted", FilterLabels("Food", "Synthetic bank", null, "Counted").summary())
    }

    @Test fun type_and_category_never_contradict_each_other() = runTest(dispatcher) {
        val vm = viewModel()
        fun filter() = vm.state.value.filter
        vm.setCategory(PAY)
        assertEquals(BillFilter(type = BillType.INCOME, categoryId = PAY), filter())
        // An expense cannot have an income category.
        vm.setType(BillType.EXPENSE)
        assertEquals(BillFilter(type = BillType.EXPENSE), filter())
        vm.setCategory(DINNER)
        assertEquals(BillFilter(type = BillType.EXPENSE, categoryId = DINNER), filter())
        // Any type keeps it.
        vm.setType(null)
        assertEquals(BillFilter(categoryId = DINNER), filter())
        vm.setType(BillType.EXPENSE)
        assertEquals(BillFilter(type = BillType.EXPENSE, categoryId = DINNER), filter())
        vm.setType(BillType.INCOME)
        assertEquals(BillFilter(type = BillType.INCOME), filter())
        // A transfer has no category at all.
        vm.setCategory(FOOD)
        vm.setType(BillType.TRANSFER)
        assertEquals(BillFilter(type = BillType.TRANSFER), filter())
        // Clearing the category leaves the type.
        vm.setCategory(LUNCH)
        vm.setCategory(null)
        assertEquals(BillFilter(type = BillType.EXPENSE), filter())
    }

    @Test fun clearing_the_filter_goes_back_from_the_cycle_to_the_month() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val vm = viewModel(saved)
        vm.setAccount(5)
        vm.setCycle(YearMonth.of(2026, 12))
        // Another filter on the same card keeps its cycle.
        vm.setCategory(FOOD)
        assertEquals(cycle("2026-11-08", "2026-12-07"), vm.state.value.cycle)
        assertEquals(BigDecimal("120.00"), vm.expense())

        vm.clearFilter()
        assertEquals(BillFilter(), vm.state.value.filter)
        assertNull(vm.state.value.cycle)
        assertNull(vm.state.value.cycleProfile)
        assertNull(saved.get<String>("cycle"))
        assertEquals(YearMonth.of(2026, 11), vm.state.value.month)
        assertEquals(BigDecimal("125.00"), vm.expense())
        assertNull(vm.state.value.filteredCount)
    }

    @Test fun the_filter_stays_across_months_and_comes_back_after_the_process_is_gone() = runTest(dispatcher) {
        november()
        all = all + bill("2026-10-20", 900, 6, sub = DINNER)
        val saved = SavedStateHandle()
        val vm = viewModel(saved)
        vm.setCategory(FOOD)
        vm.setAccount(6)
        vm.setMonth(YearMonth.of(2026, 10))
        assertEquals(BillFilter(BillType.EXPENSE, FOOD, 6), vm.state.value.filter)
        assertEquals(listOf(900L), vm.listed())
        assertEquals(BigDecimal("9.00"), vm.expense())

        val again = viewModel(saved)
        assertEquals(BillFilter(BillType.EXPENSE, FOOD, 6), again.state.value.filter)
        assertEquals(YearMonth.of(2026, 10), again.state.value.month)
        assertEquals(listOf(900L), again.listed())
    }

    @Test fun a_search_that_fills_its_fetch_says_older_matches_are_left_out() = runTest(dispatcher) {
        found = List(SEARCH_LIMIT) { bill("2026-11-10", 100, 6) }
        val vm = viewModel()
        assertFalse(vm.state.value.searchCapped)
        vm.setScope(BillSearchScope.All)
        vm.setQuery("Synthetic")
        assertTrue(vm.state.value.searchCapped)
        found = found.drop(1)
        vm.setQuery("Synthetic again")
        assertFalse(vm.state.value.searchCapped)
    }

    private companion object {
        const val FOOD = 1L
        const val TRAVEL = 2L
        const val PAY = 3L
        const val LUNCH = 11L
        const val DINNER = 12L
    }

    @Test fun tags_keep_bills_with_any_of_them_and_count_each_bill_once() = runTest(dispatcher) {
        all = listOf(bill("2026-11-03", 3_000, 6, tags = listOf(1)), bill("2026-11-04", 2_000, 6, tags = listOf(1, 2)),
            bill("2026-11-05", 1_000, 6, tags = listOf(2)), bill("2026-11-06", 700, 6))
        val saved = SavedStateHandle()
        val vm = viewModel(saved)
        vm.toggleTag(1)
        assertEquals(listOf(2_000L, 3_000L), vm.listed())
        assertEquals(BigDecimal("50.00"), vm.expense())
        vm.toggleTag(2)
        // The bill with both is listed and counted once.
        assertEquals(listOf(1_000L, 2_000L, 3_000L), vm.listed())
        assertEquals(BigDecimal("60.00"), vm.expense())
        // Put back after the app was ended, the tags are still looked for.
        assertEquals(setOf(1L, 2L), viewModel(saved).state.value.filter.tagIds)

        // Without tags excludes the tags looked for, and the other way round.
        vm.setUntagged(true)
        assertEquals(listOf(700L), vm.listed())
        assertEquals(BillFilter(untagged = true), vm.state.value.filter)
        vm.toggleTag(2)
        assertEquals(BillFilter(tagIds = setOf(2L)), vm.state.value.filter)
        vm.toggleTag(1)

        // A tag deleted or merged away leaves the filter.
        tags.value = tags.value.filter { it.id == 2L }
        assertEquals(setOf(2L), vm.state.value.filter.tagIds)
        vm.clearTags()
        assertFalse(vm.state.value.filter.active)
    }
}
