package dev.valnook.feature.accounts

import androidx.lifecycle.SavedStateHandle
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.repository.*
import dev.valnook.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class AccountsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val snapshot = AssetSnapshot(listOf(SavingsAccount(7, "旧名称", "旧备注", 3)),
        listOf(CashAccount(7, Currency.of("CNY"), 100, 8, id = 11, name = "人民币现金")),
        emptyList(), emptyList(), emptyList(), AppSettings())
    private val repository = object : OverviewRepository {
        override fun observeSnapshot() = flowOf(snapshot)
        override suspend fun snapshot() = snapshot
    }
    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { Dispatchers.resetMain() }
    @Test fun zero_limit_and_preferences_survive_draft_restore_and_invalid_fields_keep_row_identity() = runTest(dispatcher) {
        var request:SaveAccount?=null
        val commands=object:FinancialCommands { override suspend fun execute(command:FinancialCommand):OperationResult {
            request=command as SaveAccount;return OperationResult("ACCOUNT",8)
        }}
        val saved=SavedStateHandle()
        val vm=AccountEditViewModel(null,repository,commands,saved)
        runCurrent();vm.changeName("Bank");vm.addRow()
        val key=vm.state.value.rows.single().key
        vm.changeRow(key,type=BalanceAccountType.CREDIT,creditLimit="-1",statementDay="32")
        vm.submit();runCurrent()
        assertNull(request)
        assertTrue(vm.state.value.fieldErrors.keys.containsAll(listOf("$key:name","$key:limit","$key:statement")))
        vm.changeRow(key,name="Card",creditLimit="0",statementDay="12",showOnAccountsPage=false,includeInAvailableCash=false,
            statementDayIncluded=false)
        vm.changeVisibility(deposits=false,investments=false)
        val restored=AccountEditViewModel(null,repository,commands,SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        runCurrent();restored.submit();runCurrent()
        assertEquals(0L,request!!.cashChanges.single().credit!!.creditLimitMinor)
        assertEquals(false,request!!.cashChanges.single().showOnAccountsPage)
        assertEquals(false,request!!.cashChanges.single().includeInAvailableCash)
        assertEquals(false,request!!.cashChanges.single().credit!!.statementDayIncluded)
        assertEquals(false,request!!.showDepositSummary)
        assertEquals(false,request!!.showInvestmentSummary)
    }
    @Test fun atomic_account_command_keeps_stable_cash_identity() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount
                return OperationResult("ACCOUNT", 7)
            }
        }
        val vm = AccountEditViewModel(7, repository, commands, SavedStateHandle())
        runCurrent()
        vm.changeName("新名称")
        vm.submit()
        runCurrent()
        assertEquals(7L, request!!.accountId)
        assertEquals(3L, request!!.expectedRevision)
        assertEquals("旧备注", request!!.note)
        assertEquals(listOf(CashBalanceChange("CNY", 100, 8, 11, "人民币现金", "", displayOrder = 0, includeInAvailableCash = true, showOnAccountsPage = true)), request!!.cashChanges)
        assertTrue(vm.consumeSuccess())
        assertFalse(vm.consumeSuccess())
    }
    @Test fun restored_multicurrency_draft_does_not_submit_and_locked_row_cannot_change_currency() = runTest(dispatcher) {
        val requests = mutableListOf<SaveAccount>()
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                requests += command as SaveAccount
                return OperationResult("ACCOUNT", 7)
            }
        }
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(7, repository, commands, saved)
        runCurrent()
        vm.changeRow("11", currency = Currency.of("USD"), balance = "2.00")
        assertEquals("CNY", vm.state.value.rows.first().currency.code)
        vm.addRow()
        val new = vm.state.value.rows.last()
        assertEquals("", new.nameInput)
        vm.changeRow(new.key, currency = Currency.of("USD"))
        assertEquals("", vm.state.value.rows.last().nameInput)
        vm.changeRow(new.key, name = "美元现金", balance = "0")
        val restored = AccountEditViewModel(7, repository, commands, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        runCurrent()
        assertTrue(requests.isEmpty())
        restored.submit()
        restored.submit()
        runCurrent()
        assertEquals(1, requests.size)
        assertEquals(listOf(
            CashBalanceChange("CNY", 200, 8, 11, "人民币现金", ""),
            CashBalanceChange("USD", 0, null, null, "美元现金", "")
        ).mapIndexed { index, row -> row.copy(displayOrder = index.toLong(), includeInAvailableCash = true, showOnAccountsPage = true) }, requests.single().cashChanges)
    }
    @Test fun unknown_receipt_reconciles_original_operation_without_second_write() = runTest(dispatcher) {
        var writes = 0
        var operation: String? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                writes++
                operation = command.operation_id
                throw java.io.IOException()
            }
            override suspend fun operationResult(operationId: String): OperationResult? {
                assertEquals(operation, operationId)
                return OperationResult("ACCOUNT", 7)
            }
        }
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(7, repository, commands, saved)
        runCurrent()
        vm.changeName("原请求")
        vm.submit()
        runCurrent()
        assertEquals(SubmissionPhase.UNKNOWN, vm.submission.value.phase)
        vm.changeName("不得覆盖")
        assertEquals("原请求", vm.state.value.name)
        val restored = AccountEditViewModel(7, repository, commands, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        restored.submit()
        runCurrent()
        assertEquals(1, writes)
        assertEquals(SubmissionPhase.SUCCEEDED, restored.submission.value.phase)
    }
    @Test fun stale_balance_keeps_original_revision_and_input() = runTest(dispatcher) {
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                assertEquals(8L, (command as SaveAccount).cashChanges.single().expectedRevision)
                throw DomainException(ErrorCode.STALE_BALANCE)
            }
        }
        val vm = AccountEditViewModel(7, repository, commands, SavedStateHandle())
        runCurrent()
        vm.changeRow("11", balance = "2.00")
        vm.submit()
        runCurrent()
        assertEquals(ErrorCode.STALE_BALANCE, vm.submission.value.error)
        assertEquals("2.00", vm.state.value.rows.single().balanceInput)
    }
    @Test fun invalid_row_is_rejected_before_any_command() = runTest(dispatcher) {
        val commands = object : FinancialCommands { override suspend fun execute(command: FinancialCommand): OperationResult = error("must not write") }
        val vm = AccountEditViewModel(7, repository, commands, SavedStateHandle())
        runCurrent()
        vm.addRow()
        vm.changeRow(vm.state.value.rows.last().key, balance = "invalid")
        vm.submit()
        runCurrent()
        assertEquals(SubmissionPhase.INVALID, vm.submission.value.phase)
    }
    @Test fun account_editor_submits_negative_cash_balance() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount
                return OperationResult("ACCOUNT", 7)
            }
        }
        val vm = AccountEditViewModel(7, repository, commands, SavedStateHandle())
        runCurrent()
        vm.changeRow("11", balance = "-12.34")
        vm.submit(); runCurrent()
        assertEquals(-1234L, request!!.cashChanges.single().balanceMinor)
    }

    @Test fun restored_draft_refreshes_credit_limit_sources_without_overwriting_input() = runTest(dispatcher) {
        val creditSnapshot = snapshot.copy(
            accounts = snapshot.accounts + SavingsAccount(8, "其他主账户", "", 1),
            cash = snapshot.cash + listOf(CashAccount(
                account_id = 7,
                currency = Currency.of("CNY"),
                balance_minor = -2_000,
                revision = 2,
                id = 12,
                name = "共享额度主账户",
                creditProfile = CreditAccountProfile(
                    creditLimitMinor = 100_000,
                    statementDay = 12,
                    dueRule = CreditDueRule.AfterStatementDays(20),
                    limitSourceAccountId = null
                )
            ), CashAccount(
                account_id = 8,
                currency = Currency.of("CNY"),
                balance_minor = -1_000,
                revision = 1,
                id = 13,
                name = "其他主账户信用卡",
                creditProfile = CreditAccountProfile(100_000, 12,
                    CreditDueRule.AfterStatementDays(20), null)
            ))
        )
        val creditRepository = object : OverviewRepository {
            override fun observeSnapshot() = flowOf(creditSnapshot)
            override suspend fun snapshot() = creditSnapshot
        }
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand) = OperationResult("ACCOUNT", 7)
        }
        val saved = SavedStateHandle()
        val original = AccountEditViewModel(7, creditRepository, commands, saved)
        runCurrent()
        original.changeName("未保存草稿")

        val restored = AccountEditViewModel(
            7,
            creditRepository,
            commands,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        )
        runCurrent()

        assertEquals("未保存草稿", restored.state.value.name)
        // Cards of every main account, this one's first.
        assertEquals(listOf(12L, 13L), restored.state.value.creditSources.map { it.id })
        assertEquals(listOf("旧名称 · 共享额度主账户", "其他主账户 · 其他主账户信用卡"),
            restored.state.value.creditSources.map { it.label })
        assertEquals(listOf(true, false), restored.state.value.creditSources.map { it.sameAccount })
    }

    /** Synthetic cards: a CNY card with its own limit in another main account, and a USD one sharing it. */
    private val sharedSnapshot = snapshot.copy(
        accounts = listOf(SavingsAccount(8, "Synthetic bank", "", 1)) + snapshot.accounts,
        cash = listOf(
            CashAccount(8, Currency.of("CNY"), -1_000, 1, id = 21, name = "Synthetic card",
                creditProfile = CreditAccountProfile(1_000_000, 12, CreditDueRule.AfterStatementDays(20), null)),
            CashAccount(8, Currency.of("USD"), -500, 1, id = 22, name = "Synthetic dollar card",
                creditProfile = CreditAccountProfile(null, 12, CreditDueRule.AfterStatementDays(20), 21,
                    limitRatioE8 = 700_000_000))) + snapshot.cash)
    private val sharedRepository = object : OverviewRepository {
        override fun observeSnapshot() = flowOf(sharedSnapshot)
        override suspend fun snapshot() = sharedSnapshot
    }

    @Test fun a_new_account_lists_cards_of_other_main_accounts_and_shares_one_in_its_currency() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount; return OperationResult("ACCOUNT", 9)
            }
        }
        val vm = AccountEditViewModel(null, sharedRepository, commands, SavedStateHandle())
        runCurrent()
        assertEquals(listOf(21L), vm.state.value.creditSources.map { it.id })
        assertEquals("Synthetic bank · Synthetic card", vm.state.value.creditSources.single().label)
        vm.changeName("New bank"); vm.addRow()
        val key = vm.state.value.rows.single().key
        vm.changeRow(key, name = "Card", currency = Currency.of("CNY"), type = BalanceAccountType.CREDIT,
            limitSourceAccountId = 21)
        vm.submit(); runCurrent()
        val credit = request!!.cashChanges.single().credit!!
        assertEquals(21L, credit.limitSourceAccountId)
        assertNull(credit.creditLimitMinor)
        assertNull(credit.limitRatioE8)
    }

    @Test fun another_currency_needs_a_ratio_typed_as_this_cards_limit_or_as_the_ratio() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount; return OperationResult("ACCOUNT", 7)
            }
        }
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(7, sharedRepository, commands, saved)
        runCurrent(); vm.addRow()
        val key = vm.state.value.rows.last().key
        vm.changeRow(key, name = "Dollar", currency = Currency.of("USD"), type = BalanceAccountType.CREDIT)
        // Off by default: a CNY source does not survive a change to USD.
        vm.changeRow(key, limitSourceAccountId = 21)
        vm.changeRow(key, currency = Currency.of("HKD"))
        assertNull(vm.state.value.rows.last().limitSourceAccountId)
        vm.showOtherCurrencies(true)
        vm.changeRow(key, currency = Currency.of("USD"))
        vm.changeRow(key, limitSourceAccountId = 21)
        vm.submit(); runCurrent()
        assertNull(request)
        assertEquals(ErrorCode.FORMAT, vm.state.value.fieldErrors["$key:ratio"])

        // 10,000.00 CNY over 2,000.00 USD: 1 USD uses 5 CNY.
        vm.changeRow(key, ratioLimit = "2000")
        assertEquals(500_000_000L, vm.state.value.rows.last().limitRatioE8)
        assertEquals("5", vm.state.value.rows.last().ratioInput)
        vm.changeRow(key, ratioMode = RATIO_BY_RATIO)
        vm.changeRow(key, ratio = "8")
        assertEquals("1250.00", vm.state.value.rows.last().ratioLimitInput)
        val restored = AccountEditViewModel(7, sharedRepository, commands,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        runCurrent()
        assertTrue(restored.state.value.showOtherCurrencies)
        assertEquals(800_000_000L, restored.state.value.rows.last().limitRatioE8)
        assertEquals(RATIO_BY_RATIO, restored.state.value.rows.last().ratioMode)
        restored.submit(); runCurrent()
        val credit = request!!.cashChanges.last().credit!!
        assertEquals(21L, credit.limitSourceAccountId)
        assertEquals(800_000_000L, credit.limitRatioE8)

        // Another source drops the ratio typed for the old one.
        vm.changeRow(key, clearLimitSource = true)
        assertNull(vm.state.value.rows.last().limitRatioE8)
    }

    @Test fun a_saved_card_in_another_currency_keeps_its_stored_ratio() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount; return OperationResult("ACCOUNT", 8)
            }
        }
        val vm = AccountEditViewModel(8, sharedRepository, commands, SavedStateHandle())
        runCurrent()
        val row = vm.state.value.rows.single { it.cashAccountId == 22L }
        assertEquals("7", row.ratioInput)
        assertEquals("1428.57", row.ratioLimitInput)
        vm.submit(); runCurrent()
        assertEquals(700_000_000L, request!!.cashChanges.single { it.cashAccountId == 22L }.credit!!.limitRatioE8)
        assertNull(request!!.cashChanges.single { it.cashAccountId == 21L }.credit!!.limitRatioE8)
    }

    private val groups = listOf(AccountGroup(2, "日常", 0), AccountGroup(3, "储蓄", 1, collapsed = true),
        AccountGroup(AccountGroup.DEFAULT_ID, "Default", 2))

    /** Account 7 sits in [accountGroup]; group 3 is folded on the accounts page. */
    private fun grouped(accountGroup: Long = 2) = object : OverviewRepository {
        val value = snapshot.copy(accounts = listOf(snapshot.accounts.single().copy(groupId = accountGroup)), groups = groups)
        override fun observeSnapshot() = flowOf(value)
        override suspend fun snapshot() = value
    }

    private class RecordingGroupWriter(private val failing: Boolean = false) : AccountGroupWriter {
        val collapsed = mutableListOf<Pair<Long, Boolean>>()
        override suspend fun create(name: String): Long = error("not used")
        override suspend fun rename(groupId: Long, name: String) = error("not used")
        override suspend fun delete(groupId: Long) = error("not used")
        override suspend fun reorderGroups(orderedIds: List<Long>) = error("not used")
        override suspend fun moveAccounts(groupId: Long, accountIds: List<Long>) = error("not used")
        override suspend fun reorderAccounts(groupId: Long, orderedIds: List<Long>) = error("not used")
        override suspend fun setCollapsed(groupId: Long, collapsed: Boolean) {
            if (failing) throw IllegalStateException()
            this.collapsed += groupId to collapsed
        }
    }

    private fun copyOf(saved: SavedStateHandle) = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })

    @Test fun new_account_starts_in_the_default_group_and_keeps_a_chosen_one_through_restore() = runTest(dispatcher) {
        var request: SaveAccount? = null
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                request = command as SaveAccount
                return OperationResult("ACCOUNT", 8)
            }
        }
        val writer = RecordingGroupWriter()
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(null, grouped(), commands, saved, writer)
        runCurrent()
        assertEquals(AccountGroup.DEFAULT_ID, vm.state.value.groupId)
        assertEquals(listOf(2L, 3L, 1L), vm.state.value.groups.map { it.id })
        vm.changeGroup(99)
        assertEquals(AccountGroup.DEFAULT_ID, vm.state.value.groupId)
        vm.changeName("Bank")
        vm.addRow()
        vm.changeRow(vm.state.value.rows.single().key, name = "现金")
        vm.changeGroup(3)

        val restored = AccountEditViewModel(null, grouped(), commands, copyOf(saved), writer)
        runCurrent()
        assertEquals(3L, restored.state.value.groupId)
        assertEquals(listOf(2L, 3L, 1L), restored.state.value.groups.map { it.id })
        restored.submit()
        runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, restored.submission.value.phase)
        assertEquals(3L, request!!.groupId)
        assertEquals(listOf(3L to false), writer.collapsed)
    }

    @Test fun edit_names_the_group_only_when_the_account_moves() = runTest(dispatcher) {
        val requests = mutableListOf<SaveAccount>()
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult {
                requests += command as SaveAccount
                return OperationResult("ACCOUNT", 7)
            }
        }
        val writer = RecordingGroupWriter()
        val stays = AccountEditViewModel(7, grouped(), commands, SavedStateHandle(), writer)
        runCurrent()
        assertEquals(2L, stays.state.value.groupId)
        stays.changeGroup(3)
        stays.changeGroup(2)
        stays.submit()
        runCurrent()
        assertNull(requests.single().groupId)
        assertTrue(writer.collapsed.isEmpty())

        // A group that is gone reads as the default one and is not sent unless another is picked.
        val orphan = AccountEditViewModel(7, grouped(accountGroup = 9), commands, SavedStateHandle(), writer)
        runCurrent()
        assertEquals(AccountGroup.DEFAULT_ID, orphan.state.value.groupId)
        orphan.submit()
        runCurrent()
        assertNull(requests.last().groupId)

        // Unfolding failing leaves the save done.
        val moves = AccountEditViewModel(7, grouped(), commands, SavedStateHandle(), RecordingGroupWriter(failing = true))
        runCurrent()
        moves.changeGroup(3)
        moves.submit()
        runCurrent()
        assertEquals(3L, requests.last().groupId)
        assertEquals(SubmissionPhase.SUCCEEDED, moves.submission.value.phase)
    }

    @Test fun reconciled_save_unfolds_the_group_it_moved_to() = runTest(dispatcher) {
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult = throw java.io.IOException()
            override suspend fun operationResult(operationId: String) = OperationResult("ACCOUNT", 7)
        }
        val writer = RecordingGroupWriter()
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(7, grouped(), commands, saved, writer)
        runCurrent()
        vm.changeGroup(3)
        vm.submit()
        runCurrent()
        assertEquals(SubmissionPhase.UNKNOWN, vm.submission.value.phase)
        assertTrue(writer.collapsed.isEmpty())

        val restored = AccountEditViewModel(7, grouped(), commands, copyOf(saved), writer)
        restored.submit()
        runCurrent()
        assertEquals(SubmissionPhase.SUCCEEDED, restored.submission.value.phase)
        assertEquals(listOf(3L to false), writer.collapsed)
    }

    @Test fun removing_a_new_row_drops_every_saved_key_of_it() = runTest(dispatcher) {
        val commands = object : FinancialCommands {
            override suspend fun execute(command: FinancialCommand): OperationResult = error("must not write")
        }
        val saved = SavedStateHandle()
        val vm = AccountEditViewModel(null, repository, commands, saved)
        runCurrent()
        vm.addRow()
        val key = vm.state.value.rows.single().key
        vm.changeRow(key, type = BalanceAccountType.CREDIT, statementDayIncluded = false)
        assertTrue("included-$key" in saved.keys())
        assertTrue("savedStatement-$key" in saved.keys())
        vm.removeRow(key)
        assertEquals(emptyList<String>(), saved.keys().filter { it.endsWith("-$key") })
    }
}
