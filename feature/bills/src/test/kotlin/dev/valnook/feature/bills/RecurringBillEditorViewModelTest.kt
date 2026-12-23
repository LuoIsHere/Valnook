package dev.valnook.feature.bills

import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.repository.AccountDeletionPreview
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillRepository
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.InstrumentDeletionPreview
import dev.valnook.domain.repository.RecurringBillRepository
import dev.valnook.domain.repository.SaveRecurringBill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class RecurringBillEditorViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val zone = ZoneId.of("UTC")
    private val clock = Clock.fixed(Instant.parse("2026-12-24T00:00:00Z"), zone)
    private val today = LocalDate.of(2026, 12, 24).toEpochDay()

    private val expTop = BillCategory(1, BillCategoryKind.EXPENSE, null, null, "Food", "utensils", "orange", 1, false, null, 1)
    private val expSub = BillCategory(2, BillCategoryKind.EXPENSE, 1, null, "Lunch", "utensils", "orange", 2, false, null, 1)
    private val incTop = BillCategory(10, BillCategoryKind.INCOME, null, null, "Salary", "wallet", "green", 1, false, null, 1)
    private val incHidden = BillCategory(9, BillCategoryKind.INCOME, null, null, "Hidden", "wallet", "grey", 0, true, null, 1)

    private val cnyAccount = BillAccountChoice(
        101, 1, "Bank", "CNY", Currency.of("CNY"), 0, false, null, false, 0, true, 1, 1, "bank", null,
    )
    private val usdAccount = BillAccountChoice(
        102, 1, "Bank", "USD", Currency.of("USD"), 0, false, null, false, 0, true, 1, 2, "bank", null,
    )

    private val executed = mutableListOf<FinancialCommand>()

    private val fakeCommands = object : FinancialCommands {
        override suspend fun execute(command: FinancialCommand): OperationResult {
            executed += command
            return OperationResult("RECURRING_BILL", 1L)
        }
        override suspend fun previewAccountDeletion(accountId: Long, balanceAccountId: Long?): AccountDeletionPreview =
            error("unused")
        override suspend fun cancelAccountDeletion(ticket: String) = Unit
        override suspend fun previewInstrumentDeletion(instrumentId: Long): InstrumentDeletionPreview = error("unused")
        override suspend fun cancelInstrumentDeletion(ticket: String) = Unit
    }

    private val fakeBills = object : BillRepository {
        override fun observeCategories() = flowOf(listOf(expTop, expSub, incHidden, incTop))
        override fun observeBill(billId: Long): Flow<Bill?> = flowOf(null)
        override fun observeMonth(month: YearMonth, zone: ZoneId): Flow<List<Bill>> = flowOf(emptyList())
        override fun observeSearch(query: String, limit: Int): Flow<List<Bill>> = flowOf(emptyList())
        override fun observeFirstBillAt(): Flow<Long?> = flowOf(null)
        override fun observeAccountChoices() = flowOf(listOf(cnyAccount, usdAccount))
        override fun observeRecentNotes(categoryId: Long, subCategoryId: Long?, limit: Int) = flowOf(emptyList<String>())
        override suspend fun categoryUsage(categoryId: Long): Int = 0
    }

    private fun fakeRecurring(item: RecurringBill? = null) = object : RecurringBillRepository {
        override fun observeAll() = flowOf(listOfNotNull(item))
        override fun observe(id: Long) = flowOf(item)
        override fun observeForAccount(cashAccountId: Long) = flowOf(emptyList<RecurringBill>())
        override fun observeBills(recurringId: Long, limit: Int) = flowOf(emptyList<Bill>())
        override suspend fun all() = listOfNotNull(item)
        override suspend fun activeCount() = 0
        override suspend fun categoryUsage(categoryId: Long) = 0
        override suspend fun activeCategoryUsage(categoryId: Long) = 0
        override suspend fun activeCategoryNames(categoryId: Long, limit: Int) = emptyList<String>()
        override suspend fun due(todayEpochDay: Long) = emptyList<RecurringBill>()
        override suspend fun nextDue(): RecurringBill? = null
    }

    @Before fun setUp() {
        executed.clear()
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun switching_type_resets_category_and_syncs_transfer_currency() = runTest {
        val vm = RecurringBillEditorViewModel(
            recurringId = null,
            fromBillId = null,
            recurringRepo = fakeRecurring(),
            billsRepo = fakeBills,
            commands = fakeCommands,
            clock = clock,
            ledgerZone = MutableStateFlow(zone),
        )
        assertTrue(vm.state.value.loaded)
        vm.updateForm { copy(categoryId = expTop.id, subCategoryId = expSub.id) }

        vm.setType(BillType.INCOME)
        assertEquals(incTop.id, vm.state.value.form.categoryId)
        assertNull(vm.state.value.form.subCategoryId)

        vm.setType(BillType.TRANSFER)
        vm.pickAccount("from", usdAccount.cashAccountId)
        assertEquals("USD", vm.state.value.form.currencyCode)

        vm.pickAccount("to", cnyAccount.cashAccountId)
        assertEquals("USD", vm.state.value.form.currencyCode)
        assertEquals(TransferKind.INTERNAL, vm.state.value.form.transferKind)

        vm.swapTransferSides()
        assertEquals(cnyAccount.cashAccountId, vm.state.value.form.cashAccountId)
        assertEquals(usdAccount.cashAccountId, vm.state.value.form.toCashAccountId)
        assertEquals("CNY", vm.state.value.form.currencyCode)
    }

    @Test fun abnormal_pause_defaults_resume_after_save_true_and_sends_flag() = runTest {
        val paused = RecurringBill(
            id = 7,
            uid = "u-7",
            name = "Rent",
            type = BillType.EXPENSE,
            amountMinor = 50000,
            currency = Currency.of("CNY"),
            cashAccountId = null,
            toCashAccountId = null,
            transferKind = null,
            counterparty = "",
            categoryId = expTop.id,
            subCategoryId = null,
            note = "",
            countInStats = true,
            reimbursable = false,
            rule = RepeatRule(RepeatUnit.MONTH, 1, today + 3),
            nextIndex = 0,
            nextDueEpochDay = today + 3,
            state = RecurringState.PAUSED,
            pauseReason = RecurringPauseReason.ACCOUNT_DELETED,
            lastError = null,
            revision = 4,
            createdAtMs = 0,
            updatedAtMs = 0,
        )
        val vm = RecurringBillEditorViewModel(
            recurringId = 7,
            fromBillId = null,
            recurringRepo = fakeRecurring(paused),
            billsRepo = fakeBills,
            commands = fakeCommands,
            clock = clock,
            ledgerZone = MutableStateFlow(zone),
        )
        assertTrue(vm.state.value.form.resumeAfterSave)
        vm.pickAccount("own", cnyAccount.cashAccountId)
        vm.save()
        val cmd = executed.single() as SaveRecurringBill
        assertTrue(cmd.resumeAfterSave)
        assertEquals(cnyAccount.cashAccountId, cmd.draft.cashAccountId)
    }

    @Test fun user_pause_defaults_resume_after_save_false() = runTest {
        val paused = RecurringBill(
            id = 8,
            uid = "u-8",
            name = "Gym",
            type = BillType.EXPENSE,
            amountMinor = 10000,
            currency = Currency.of("CNY"),
            cashAccountId = cnyAccount.cashAccountId,
            toCashAccountId = null,
            transferKind = null,
            counterparty = "",
            categoryId = expTop.id,
            subCategoryId = null,
            note = "",
            countInStats = true,
            reimbursable = false,
            rule = RepeatRule(RepeatUnit.MONTH, 1, today + 3),
            nextIndex = 0,
            nextDueEpochDay = today + 3,
            state = RecurringState.PAUSED,
            pauseReason = RecurringPauseReason.USER,
            lastError = null,
            revision = 2,
            createdAtMs = 0,
            updatedAtMs = 0,
        )
        val vm = RecurringBillEditorViewModel(
            recurringId = 8,
            fromBillId = null,
            recurringRepo = fakeRecurring(paused),
            billsRepo = fakeBills,
            commands = fakeCommands,
            clock = clock,
            ledgerZone = MutableStateFlow(zone),
        )
        assertFalse(vm.state.value.form.resumeAfterSave)
    }
}
