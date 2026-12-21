package dev.valnook.feature.cash

import androidx.lifecycle.SavedStateHandle
import dev.valnook.domain.repository.*
import dev.valnook.domain.model.*
import dev.valnook.domain.command.SubmissionPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import java.time.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class CashViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val clock = Clock.fixed(Instant.parse("2026-09-30T12:00:00Z"), ZoneId.of("Asia/Hong_Kong"))
    private val account = CashAccount(1, Currency.of("KWD"), 5000, 2, id = 1, name = "KWD cash")
    private val entry = CashEntry(1, 1, Currency.of("KWD"), -1234, clock.millis(), CashSource.CASH_SET,
        null, null, "old", 2, cashAccountId = 1, cashAccountName = account.name)
    private val reads = object : CashRepository {
        override fun observe_cash(account_id: Long) = flowOf(listOf(account))
        override fun observeCashAccount(cashAccountId: Long) = flowOf<CashAccount?>(account.takeIf { it.id == cashAccountId })
        override fun observeCashEntries(cashAccountId: Long, limit: Int) = flowOf(listOf(entry))
        override fun observeCashEntry(cashAccountId: Long, entryId: Long) =
            flowOf<CashEntry?>(entry.takeIf { it.cashAccountId == cashAccountId && it.id == entryId })
        override fun observe_entries(account_id: Long, currency_code: String, limit: Int) = flowOf(listOf(entry))
        override fun observe_entry(account_id: Long, entry_id: Long) = flowOf<CashEntry?>(entry)
    }
    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { Dispatchers.resetMain() }
    @Test fun signed_entry_date_note_and_draft_restore_without_automatic_write() = runTest(dispatcher) {
        val requests = mutableListOf<FinancialCommand>()
        val commands = object : FinancialCommands { override suspend fun execute(command: FinancialCommand): OperationResult {
            requests += command
            return OperationResult("CASH_ENTRY", 1)
        } }
        val saved = SavedStateHandle()
        val vm = CashEntryEditViewModel(1, 1, reads, commands, clock, saved)
        runCurrent()
        vm.update { it.copy(amountInput = "1.000", note = "new", occurredAt = LocalDateTime.parse("2026-09-01T20:00")) }
        assertEquals("+0.234 KWD", vm.changePreview())
        val restored = CashEntryEditViewModel(1, 1, reads, commands, clock, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        runCurrent()
        assertTrue(requests.isEmpty())
        restored.submit()
        restored.submit()
        runCurrent()
        val request = requests.single() as EditCashEntry
        assertEquals(-1000L, request.delta_minor)
        assertEquals(2L, request.expected_revision)
        assertEquals("new", request.note)
        assertEquals(LocalDateTime.parse("2026-09-01T20:00").atZone(clock.zone).toInstant().toEpochMilli(), request.occurred_at_ms)
        assertTrue(restored.consumeSuccess())
        assertFalse(restored.consumeSuccess())
    }
    @Test fun unknown_write_freezes_input_and_retries_exact_command() = runTest(dispatcher) {
        val requests = mutableListOf<FinancialCommand>()
        val commands = object : FinancialCommands { override suspend fun execute(command: FinancialCommand): OperationResult {
            requests += command
            if (requests.size == 1) throw java.io.IOException()
            return OperationResult("CASH_ENTRY", 1)
        } }
        val vm = CashEntryEditViewModel(1, 1, reads, commands, clock, SavedStateHandle())
        runCurrent()
        vm.submit()
        runCurrent()
        assertEquals(SubmissionPhase.UNKNOWN, vm.submission.value.phase)
        vm.update { it.copy(amountInput = "9") }
        vm.submit()
        runCurrent()
        assertEquals(2, requests.size)
        assertEquals(requests.first(), requests.last())
    }
    @Test fun source_linked_entry_cannot_be_edited_as_manual_balance() = runTest(dispatcher) {
        val repository = object : CashRepository by reads {
            override fun observeCashEntry(cashAccountId: Long, entryId: Long) = flowOf(entry.copy(source = CashSource.TRADE))
        }
        val commands = object : FinancialCommands { override suspend fun execute(command: FinancialCommand): OperationResult = error("must not write") }
        val vm = CashEntryEditViewModel(1, 1, repository, commands, clock, SavedStateHandle())
        runCurrent()
        assertFalse(vm.state.value.loaded)
        assertTrue(vm.state.value.failed)
    }
    @Test fun history_appends_next_page_and_subscription_cancels() = runTest(dispatcher) {
        var active = 0
        val cursors = mutableListOf<LedgerCursor?>()
        val pages = object : PagedCashRepository {
            override fun observeRevision(accountId: Long, currencyCode: String) = flow {
                active++
                try { emit(1L)
                    awaitCancellation() } finally { active-- }
            }
            override suspend fun page(accountId: Long, currencyCode: String, cursor: LedgerCursor?, size: Int): List<CashEntry> {
                cursors += cursor
                return if (cursor == null) (100L downTo 51L).map { entry.copy(id = it, occurred_at_ms = it) }
                    else listOf(entry.copy(id = 50, occurred_at_ms = 50))
            }
            override fun observeCashAccountRevision(cashAccountId: Long) = flow {
                active++
                try { emit(1L)
                    awaitCancellation() } finally { active-- }
            }
            override suspend fun cashAccountPage(cashAccountId: Long, cursor: LedgerCursor?, size: Int): List<CashEntry> {
                cursors += cursor
                return if (cursor == null) (100L downTo 51L).map { entry.copy(id = it, occurred_at_ms = it) }
                    else listOf(entry.copy(id = 50, occurred_at_ms = 50))
            }
        }
        val vm = CashViewModel(1, reads, pages, SavedStateHandle(mapOf("ledgerMonth" to "1970-01")),
            clock = Clock.systemUTC())
        vm.watchCashAccount(1)
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.entries.collect() }
        runCurrent()
        vm.load_more_entries()
        runCurrent()
        assertEquals(51, (vm.entries.value as CashLedgerState.Ready).rows.size)
        assertFalse((vm.entries.value as CashLedgerState.Ready).hasMore)
        assertEquals(LedgerCursor(51, 51), cursors.last())
        collector.cancel()
        runCurrent()
        assertEquals(0, active)
    }
    @Test fun shared_credit_source_label_includes_its_parent_account() = runTest(dispatcher) {
        val root = CashAccount(1, Currency.of("KWD"), -1000, 1, 20, "Primary card", creditProfile =
            CreditAccountProfile(10_000, 5, CreditDueRule.AfterStatementDays(20), null))
        val child = CashAccount(1, Currency.of("KWD"), -500, 1, 10, "Supplementary", creditProfile =
            CreditAccountProfile(null, 5, CreditDueRule.AfterStatementDays(20), root.id))
        val repository = object : CashRepository by reads {
            override fun observe_cash(account_id: Long) = flowOf(listOf(child))
        }
        val overview = object : OverviewRepository {
            private val value = AssetSnapshot(
                listOf(SavingsAccount(1, "Daily", "")),
                listOf(child, root), emptyList(), emptyList(), emptyList(), AppSettings())
            override fun observeSnapshot() = flowOf(value)
            override suspend fun snapshot() = value
        }
        val pages = object : PagedCashRepository {
            override fun observeRevision(accountId: Long, currencyCode: String) = flowOf(1L)
            override suspend fun page(accountId: Long, currencyCode: String, cursor: LedgerCursor?, size: Int) = emptyList<CashEntry>()
            override fun observeCashAccountRevision(cashAccountId: Long) = flowOf(1L)
            override suspend fun cashAccountPage(cashAccountId: Long, cursor: LedgerCursor?, size: Int) = emptyList<CashEntry>()
        }
        val vm = CashViewModel(1, repository, pages, SavedStateHandle(), overview, clock = Clock.systemUTC())
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.balances.collect() }
        runCurrent()
        val state = vm.balances.value as CashBalancesState.Ready
        assertEquals("Daily · Primary card", state.creditSourceLabels[root.id])
        assertEquals(listOf(child, root), state.allAccounts)
        collector.cancel()
    }
    @Test fun balance_editor_accepts_negative_target_and_reports_signed_delta() = runTest(dispatcher) {
        var request: SetCashBalance? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SetCashBalance
                return OperationResult("CASH_ENTRY", 2)
            }
        }
        val vm = CashBalanceEditViewModel(1, 1, reads, commands, SavedStateHandle(), clock = Clock.systemUTC())
        runCurrent()
        vm.changeNote("Balance reconciliation")
        vm.changeBalance("-2.500")
        assertEquals("-7.500 KWD", vm.changePreview())
        vm.submit(); runCurrent()
        assertEquals(-2500L, request!!.balance_minor)
        assertEquals("Balance reconciliation", request!!.entryNote)
    }
    @Test fun a_credit_card_reads_its_changes_by_billing_cycle_and_follows_bill_edits() = runTest(dispatcher) {
        val card = CashAccount(1, Currency.of("KWD"), -80_000, 1, 1, "Card", creditProfile =
            CreditAccountProfile(500_000, 12, CreditDueRule.AfterStatementDays(20), null))
        val other = card.copy(id = 2, name = "Second card")
        val repository = object : CashRepository by reads {
            override fun observeCashAccount(cashAccountId: Long) = flowOf<CashAccount?>(listOf(card, other).firstOrNull { it.id == cashAccountId })
        }
        val periods = mutableListOf<LedgerPeriod>()
        val totals = MutableStateFlow(CreditCycleTotals(30_000, 2_000, 10_000))
        val pages = object : PagedCashRepository {
            override fun observeRevision(accountId: Long, currencyCode: String) = flowOf(1L)
            override suspend fun page(accountId: Long, currencyCode: String, cursor: LedgerCursor?, size: Int) = emptyList<CashEntry>()
            override fun observeCashAccountRevision(cashAccountId: Long) = flowOf(1L)
            override suspend fun cashAccountPage(cashAccountId: Long, cursor: LedgerCursor?, size: Int) = emptyList<CashEntry>()
            override suspend fun cashAccountPeriodPage(cashAccountId: Long, period: LedgerPeriod, cursor: LedgerCursor?, size: Int): List<CashEntry> {
                periods += period
                return emptyList()
            }
            override fun observeCycleTotals(cashAccountId: Long, period: LedgerPeriod) = totals
            override fun observeBalanceBefore(cashAccountId: Long, timeMs: Long) = flowOf<Long?>(-50_000)
        }
        val zone = clock.zone
        fun cycle(statement: String) = dev.valnook.domain.calculation.CreditBillingCalendar.cycle(YearMonth.parse(statement), 12,
            CreditDueRule.AfterStatementDays(20))
        val vm = CashViewModel(1, repository, pages, SavedStateHandle(), clock = clock)
        vm.watchCashAccount(1)
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            launch { vm.entries.collect() }; launch { vm.shownCycleTotals.collect() }; launch { vm.cycleSummary.collect() }
        }
        runCurrent()
        // 30 September with a statement on the 12th: this cycle is 13 September to 12 October.
        var ready = vm.entries.value as CashLedgerState.Ready
        assertEquals(cycle("2026-10"), ready.cycle)
        assertEquals(cycle("2026-10"), ready.currentCycle)
        assertEquals(cycle("2026-10").period(zone), periods.last())
        assertEquals(28_000L, vm.cycleSummary.value!!.currentTotals.netSpentMinor)
        assertEquals(50_000L, vm.cycleSummary.value!!.previousOwedMinor)
        assertEquals(40_000L, vm.cycleSummary.value!!.previousRemainingMinor)
        assertEquals(30_000L, vm.shownCycleTotals.value!!.spentMinor)

        // An older bill edited: the totals follow without paging again.
        totals.value = CreditCycleTotals(45_000, 2_000, 10_000)
        runCurrent()
        assertEquals(45_000L, vm.shownCycleTotals.value!!.spentMinor)
        assertEquals(43_000L, vm.cycleSummary.value!!.currentTotals.netSpentMinor)

        vm.selectView(CashLedgerView.MONTH)
        runCurrent()
        ready = vm.entries.value as CashLedgerState.Ready
        assertNull(ready.cycle)
        assertEquals(LedgerMonth(YearMonth.parse("2026-09"), zone).period, periods.last())
        assertNull(vm.shownCycleTotals.value)

        // Opening the previous cycle from the card returns to cycles.
        vm.selectCycle(YearMonth.parse("2026-09"))
        runCurrent()
        assertEquals(cycle("2026-09"), (vm.entries.value as CashLedgerState.Ready).cycle)
        assertEquals(cycle("2026-09").period(zone), periods.last())

        // Another card starts from its own current cycle.
        vm.watchCashAccount(2)
        runCurrent()
        assertEquals(cycle("2026-10"), (vm.entries.value as CashLedgerState.Ready).cycle)
        collector.cancel()
    }
    /** Only the preset "other" categories, for a counted adjustment. */
    private val bills = object : BillRepository {
        private fun category(id: Long, kind: BillCategoryKind, parent: Long?, key: String) =
            BillCategory(id, kind, parent, key, null, "shapes", "grey", 0, false, null, 1)
        override fun observeCategories() = flowOf(listOf(category(10, BillCategoryKind.EXPENSE, null, "other"),
            category(11, BillCategoryKind.EXPENSE, 10, "other.uncategorized"),
            category(20, BillCategoryKind.INCOME, null, "income.other"),
            category(21, BillCategoryKind.INCOME, 20, "income.other.uncategorized")))
        override fun observeBill(billId: Long) = flowOf<Bill?>(null)
        override fun observeMonth(month: java.time.YearMonth, zone: java.time.ZoneId) = flowOf(emptyList<Bill>())
        override fun observeSearch(query: String, limit: Int) = flowOf(emptyList<Bill>())
        override fun observeFirstBillAt() = flowOf<Long?>(null)
        override fun observeAccountChoices() = flowOf(emptyList<BillAccountChoice>())
        override fun observeRecentNotes(categoryId: Long, subCategoryId: Long?, limit: Int) = flowOf(emptyList<String>())
        override suspend fun categoryUsage(categoryId: Long) = 0
    }

    @Test fun a_counted_adjustment_is_saved_as_an_expense_or_income_bill() = runTest(dispatcher) {
        val requests = mutableListOf<FinancialCommand>()
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                requests += command
                return OperationResult("BILL", 3)
            }
        }
        val clock = java.time.Clock.fixed(java.time.Instant.parse("2026-11-12T04:00:00Z"), java.time.ZoneOffset.UTC)
        val vm = CashBalanceEditViewModel(1, 1, reads, commands, SavedStateHandle(), bills, clock)
        runCurrent()
        assertTrue(vm.state.value.billsAvailable)
        val before = vm.state.value.account!!.balance_minor
        vm.changeCountInStats(true)
        vm.changeNote("Synthetic snack")
        vm.changeBalance(dev.valnook.domain.money.DecimalRules.format_units(before - 1_250, 3))
        vm.submit(); runCurrent()
        val bill = (requests.single() as SaveBill).draft
        assertEquals(listOf(BillType.EXPENSE, 1_250L, 1_250L, 1L, 10L, 11L), listOf(bill.type, bill.amountMinor,
            bill.accountAmountMinor, bill.cashAccountId, bill.categoryId, bill.subCategoryId))
        assertEquals("KWD", bill.currencyCode)
        assertEquals("Synthetic snack", bill.note)
        assertEquals(clock.millis(), bill.occurredAtMs)
    }

    @Test fun a_counted_adjustment_without_a_note_says_it_was_edited_by_hand() = runTest(dispatcher) {
        val requests = mutableListOf<FinancialCommand>()
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                requests += command
                return OperationResult("BILL", 3)
            }
        }
        val vm = CashBalanceEditViewModel(1, 1, reads, commands, SavedStateHandle(), bills, clock = Clock.systemUTC(), billNote = "Synthetic default")
        runCurrent()
        val before = vm.state.value.account!!.balance_minor
        vm.changeCountInStats(true)
        vm.changeNote("  ")
        vm.changeBalance(dev.valnook.domain.money.DecimalRules.format_units(before + 500, 3))
        vm.submit(); runCurrent()
        val bill = (requests.single() as SaveBill).draft
        assertEquals(BillType.INCOME, bill.type)
        assertEquals("Synthetic default", bill.note)
    }

    @Test fun restored_editor_waits_for_account_before_displaying_saved_draft() = runTest(dispatcher) {
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand) = OperationResult("CASH_ENTRY", 2)
        }
        val vm=CashBalanceEditViewModel(1,1,reads,commands,SavedStateHandle(mapOf("loaded" to true,"balance" to "7.500","entryNote" to "Kept draft")),clock=Clock.systemUTC())
        assertEquals(false,vm.state.value.loaded)
        runCurrent()
        assertEquals(true,vm.state.value.loaded)
        assertEquals("7.500",vm.state.value.balanceInput)
        assertEquals("Kept draft",vm.state.value.entryNote)
    }

}
