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

/** The bill list read by a credit card's billing cycle instead of by month. Synthetic data only. */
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
    private fun bill(on: String, amount: Long, account: Long) = Bill(
        id = nextId++, type = BillType.EXPENSE, occurredAtMs = at(LocalDate.parse(on)), amountMinor = amount, currency = cny,
        discountMinor = 0, cashAccountId = account, accountCurrency = cny, accountAmountMinor = amount, rate = BigDecimal.ONE,
        rateSource = BillRateSource.SAME, transferKind = null, toCashAccountId = null, toCurrency = null, toAmountMinor = null,
        feeMinor = 0, counterparty = "", categoryId = 1, subCategoryId = null, countInStats = true, reimbursable = false,
        reimburseState = ReimburseState.NONE, parentId = null, note = "", revision = 1, createdAtMs = 0, updatedAtMs = 0)
    private fun at(day: LocalDate) = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    /** One card bill in the cycle that ended on 11/7, one in this one, and a savings bill in this one. */
    private val all = listOf(bill("2026-10-30", 6_000, 5), bill("2026-11-10", 12_000, 5), bill("2026-11-10", 500, 6))
    private val ranges = mutableListOf<Pair<LocalDate, LocalDate>>()
    private val months = mutableListOf<YearMonth>()
    /** While set, a month's bills and the accounts come only once it completes: a query still running. */
    private var monthHeld: CompletableDeferred<Unit>? = null
    private var accountsHeld: CompletableDeferred<Unit>? = null

    private val bills = object : BillRepository {
        override fun observeCategories() = flowOf(emptyList<BillCategory>())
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
        override fun observeSearch(query: String, limit: Int) = flowOf(emptyList<Bill>())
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
        vm.setFilter(BillFilter(cashAccountId = 5))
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

        // Another account leaves the cycle; the month is shown again, counted in full.
        vm.setFilter(BillFilter(cashAccountId = 6))
        assertNull(vm.state.value.cycle)
        assertNull(vm.state.value.cycleProfile)
        assertTrue(vm.state.value.cycles.isEmpty())
        assertNull(saved.get<String>("cycle"))
        assertEquals(BigDecimal("125.00"), vm.state.value.monthTotals!!.expense.setScale(2))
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
        vm.setFilter(BillFilter(cashAccountId = 7))
        vm.setFilter(BillFilter())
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
}
