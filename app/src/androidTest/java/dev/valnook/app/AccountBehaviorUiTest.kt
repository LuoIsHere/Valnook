package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.*
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SetCashBalance
import dev.valnook.feature.accounts.*
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.util.UUID

@HiltAndroidTest
class AccountBehaviorUiTest {
    @get:Rule(order=0) val hilt=HiltAndroidRule(this)
    @get:Rule(order=1) val rule=createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Before fun prepare() { hilt.inject(); rule.useAppWindow() }
    private fun scene(content: @Composable () -> Unit) {
        rule.runOnUiThread { rule.activity.setContent(content=content) };rule.waitForIdle()
    }
    private fun image(name:String) {
        if (!TestShots.enabled) { rule.waitForIdle(); return }
        // The topmost window: a subaccount panel opens over the form when its fields need fixing.
        val bitmap=rule.onAllNodes(isRoot()).onLast().captureToImage().asAndroidBitmap()
        PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
        }
        bitmap.recycle()
    }
    @Test fun first_and_middle_rows_move_one_slot_and_remain_stable_after_release() {
        var order=(1..8).map { ReorderItem(it.toString(),"Account $it") }
        scene { ValnookTheme {
            var items by remember { mutableStateOf(order) }
            ReorderList(items, { items=it.map { key -> items.single { row -> row.key==key } };order=items }, "Reorder", "Move up", "Move down", Modifier.fillMaxWidth().height(580.dp))
        } }
        fun move(key:String,next:String) {
            val from=rule.onNodeWithTag("sort-row-$key").fetchSemanticsNode().boundsInRoot.center.y
            val to=rule.onNodeWithTag("sort-row-$next").fetchSemanticsNode().boundsInRoot.center.y
            rule.onNodeWithTag("sort-handle-$key").performTouchInput { swipe(center,center+Offset(0f,(to-from)*1.15f),500) }
            rule.waitForIdle()
        }
        move("1","2")
        assertEquals(listOf("2","1","3","4","5","6","7","8"),order.map { it.key })
        move("3","4")
        assertEquals(listOf("2","1","4","3","5","6","7","8"),order.map { it.key })
        image("v0012-account-sort")
    }
    @Test fun toolbar_save_marks_invalid_fields_and_accepts_zero_credit_without_currency_name() {
        val graph=sessions.session.value.graph
        val vm=rule.runOnUiThread { AccountEditViewModel(null,graph.overview,graph.commands,SavedStateHandle()) }
        rule.waitUntil(10000) { vm.state.value.loaded }
        rule.runOnUiThread {
            vm.changeName("Test bank");vm.addRow()
            vm.changeRow(vm.state.value.rows.single().key,type=BalanceAccountType.CREDIT,creditLimit="-1")
        }
        assertEquals("",vm.state.value.rows.single().nameInput)
        scene {
            val density=LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density,1.3f)) {
                ValnookTheme(dark_theme=true) {
                    var toolbar by remember { mutableStateOf<AccountEditToolbarState?>(null) }
                    Column(Modifier.width(360.dp).fillMaxHeight()) {
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) { AccountEditSaveAction(toolbar) }
                        AccountEditScreen(vm,{},onSaveActionChanged={toolbar=it})
                    }
                }
            }
        }
        rule.onNodeWithTag("account-edit-save").performClick()
        rule.waitUntil { vm.state.value.fieldErrors.size>=2 }
        assertTrue(rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).fetchSemanticsNodes().isNotEmpty())
        image("v0012-account-invalid-dark")
        rule.runOnUiThread {
            val key=vm.state.value.rows.single().key
            vm.changeRow(key,name="Credit card",creditLimit="0",balance="-12.34",showOnAccountsPage=false)
            vm.changeVisibility(deposits=false)
        }
        rule.onNodeWithTag("account-edit-save").performClick()
        rule.waitUntil(10000) { vm.submission.value.phase==dev.valnook.domain.command.SubmissionPhase.SUCCEEDED }
        val snapshot=runBlocking { graph.overview.snapshot() }
        assertEquals(0L,snapshot.cash.single().creditProfile!!.creditLimitMinor)
        assertFalse(snapshot.cash.single().showOnAccountsPage)
        assertFalse(snapshot.accounts.single().showDepositSummary)
    }
    @Test fun instrument_search_selects_from_catalogue_without_creating_a_position() {
        val graph=sessions.session.value.graph
        runBlocking {
            val type=graph.commands.execute(dev.valnook.domain.repository.SaveAssetType(java.util.UUID.randomUUID().toString(),null,"Stocks")).id
            graph.commands.execute(dev.valnook.domain.repository.SaveInstrument(java.util.UUID.randomUUID().toString(),null,null,"Apple","AAPL",type,"USD",12345000))
            graph.commands.execute(dev.valnook.domain.repository.SaveInstrument(java.util.UUID.randomUUID().toString(),null,null,"Tencent","00700",type,"HKD",45000000))
        }
        val vm=rule.runOnUiThread { dev.valnook.feature.investments.PositionCreateViewModel(graph.instruments,SavedStateHandle()) }
        var selected:Long?=null
        scene { ValnookTheme { dev.valnook.feature.investments.PositionCreateForm(vm,{selected=it},{}) } }
        rule.waitUntil { rule.onAllNodesWithText("Apple").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(rule.activity.getString(dev.valnook.feature.investments.R.string.investment_search)).performTextInput("aapl")
        rule.onNodeWithText("Tencent").assertDoesNotExist()
        rule.onNodeWithText("Apple").performClick()
        assertNotNull(selected)
        assertTrue(runBlocking { graph.overview.snapshot().positions.isEmpty() })
        image("v0012-instrument-search")
    }
    @Test fun subaccounts_and_the_deposit_and_investment_entries_keep_one_rhythm() {
        val cny=Currency.of("CNY")
        val snapshot=AssetSnapshot(listOf(SavingsAccount(1,"Bank","")),
            listOf(CashAccount(1,cny,10000,1,id=1,name="Saving A"),CashAccount(1,cny,20000,1,id=2,name="Saving B")),
            emptyList(),emptyList(),emptyList(),AppSettings(baseCurrency=cny))
        scene { ValnookTheme(dark_theme=true) { AccountsContent(AssetValuation.calculate(snapshot),{},snapshot) } }
        rule.onNodeWithText("Bank").performClick()
        rule.mainClock.advanceTimeBy(500);rule.waitForIdle()
        val labels=listOf("Saving A","Saving B",
            rule.activity.getString(dev.valnook.feature.accounts.R.string.accounts_deposit_count,0),
            rule.activity.getString(dev.valnook.feature.accounts.R.string.accounts_investment_count,0))
        val centres=labels.map { rule.onNodeWithText(it,useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.center.y }
        val steps=centres.zipWithNext { a,b -> b-a }
        image("accounts-row-rhythm")
        // Each row is a 48dp target; a sub-account is no further from the entries below it than from its neighbour.
        steps.forEach { assertEquals("Row steps $steps",steps.first(),it,1.5f) }
    }
    @Test fun hidden_subaccounts_do_not_hide_detail_data_or_change_total() {
        val cny=Currency.of("CNY")
        val snapshot=AssetSnapshot(listOf(SavingsAccount(1,"Bank","",showDepositSummary=false,showInvestmentSummary=false)),
            listOf(CashAccount(1,cny,10000,1,id=1,name="Visible cash"),CashAccount(1,cny,20000,1,id=2,name="Reserve",includeInAvailableCash=false,showOnAccountsPage=false)),
            emptyList(),emptyList(),emptyList(),AppSettings(baseCurrency=cny))
        scene { ValnookTheme(dark_theme=false) { AccountsContent(AssetValuation.calculate(snapshot),{},snapshot) } }
        rule.onNodeWithText("Bank").performClick()
        rule.onNodeWithTag("account-cash-1").assertExists()
        rule.onNodeWithTag("account-cash-2").assertDoesNotExist()
        // The hidden reserve still counts towards the account total, but not towards available cash.
        rule.onNodeWithTag("account-total-1").assertTextEquals("300.00 CNY")
        rule.onAllNodesWithText("100.00 CNY",substring=true).assertCountEquals(2)
        rule.mainClock.advanceTimeBy(500)
        image("v0012-accounts-light")
    }
    @Test fun root_balance_editor_saves_note_and_returns_to_live_chart() {
        val graph=sessions.session.value.graph
        fun waitTag(tag:String)=rule.waitUntil(15000){rule.onAllNodesWithTag(tag,useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        val edit=rule.activity.getString(dev.valnook.feature.cash.R.string.cash_edit_balance)
        scene { ValnookRoot(sessions,webAdmin) }
        val parent=runBlocking {graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"Design account","",emptyList())).id}
        val cash=runBlocking {
            graph.commands.execute(SetCashBalance(UUID.randomUUID().toString(),parent,"CNY",438898,null,name="Everyday balance"))
            graph.cash.observe_cash(parent).first().single()
        }
        waitTag("account-total-$parent")
        rule.onNodeWithTag("account-total-$parent").performClick()
        waitTag("account-section-ACCOUNTS")
        rule.onNodeWithText("Everyday balance").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithContentDescription(edit).fetchSemanticsNodes().isNotEmpty()}
        image("root-cash-detail")
        rule.onNodeWithContentDescription(edit).performClick()
        waitTag("cash-balance-input")
        rule.onNodeWithTag("cash-balance-input").performTextReplacement("4500.00")
        rule.onNodeWithTag("cash-balance-note").performTextInput("Reconciled balance")
        image("root-balance-editor")
        rule.onNodeWithTag("cash-balance-save").assertIsEnabled().performClick()
        rule.waitUntil(15000){rule.onAllNodesWithTag("cash-balance-input").fetchSemanticsNodes().isEmpty()}
        runBlocking {
            assertEquals(450000L,graph.cash.observeCashAccount(cash.id).first()!!.balance_minor)
            assertTrue(graph.cash.observeCashEntries(cash.id,10).first().any{it.note=="Reconciled balance"&&it.delta_minor==11102L})
        }
        rule.onAllNodesWithTag("root-toolbar").assertCountEquals(1)
        image("root-cash-saved")
    }
}
