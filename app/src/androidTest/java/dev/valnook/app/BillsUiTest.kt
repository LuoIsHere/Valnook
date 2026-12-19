package dev.valnook.app

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.NavigationConfiguration
import dev.valnook.domain.model.NavigationItemId
import dev.valnook.domain.model.SettlementDraft
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.SaveBill
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveNavigationConfiguration
import dev.valnook.domain.repository.SettleBill
import dev.valnook.feature.bills.BillEditorViewModel
import dev.valnook.feature.bills.BillSavePhase
import dev.valnook.feature.bills.BillTab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import javax.inject.Inject

/** Recording, editing and deleting bills from the bills page, with synthetic accounts only. */
@HiltAndroidTest
class BillsUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var db: ValnookDatabase
    private val graph get() = sessions.session.value.graph
    private var cashId = 0L

    @Before fun seed() {
        hilt.inject()
        runBlocking {
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成银行", "",
                listOf(CashBalanceChange("CNY", 100_000, null, name = "合成储蓄卡")))).id
            cashId = db.cash().accountIds(account).single()
            // Bills on the bar, as a new install has them.
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(SaveNavigationConfiguration(settings.revision, NavigationConfiguration(
                NavigationItemId.entries, setOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS, NavigationItemId.SETTINGS))))
        }
        waitTag("nav-bills")
        rule.onNodeWithTag("nav-bills").performClick()
        waitTag("bills-list")
    }

    private fun waitTag(tag: String, timeout: Long = 8_000) =
        rule.waitUntil(timeout) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun keys(text: String) = text.forEach { c ->
        val name = when (c) { '+' -> "PLUS"; '-' -> "MINUS"; '*' -> "TIMES"; '/' -> "DIVIDE"; '.' -> "POINT"; else -> "D$c" }
        rule.onNodeWithTag("bill-key-$name").performClick()
    }

    /** The tag is on the field's frame; the text goes into the editable node inside it. */
    private fun input(tag: String, text: String) =
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag))).performTextInput(text)

    private fun balance() = runBlocking { db.cash().cashAccount(cashId)!!.balance_minor }

    /** A business trip expense of [amount] paid from the account, to be paid back by [payer]. */
    private fun owed(amount: Long, payer: String) = runBlocking {
        val categories = graph.bills!!.observeCategories().first()
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
            graph.clock.millis() - 60_000, amount, "CNY", 0, cashId, amount, categoryId = key("business"),
            subCategoryId = key("business.travel"), countInStats = false, reimbursable = true, counterparty = payer))).id
    }

    @Test fun an_expense_typed_as_a_sum_is_listed_edited_and_deleted() {
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        keys("35+12.5*2")
        rule.onNodeWithTag("bill-amount").assertTextContains("60.00", substring = true)
        rule.onNodeWithTag("bill-category-food").performClick()
        rule.onNodeWithTag("bill-sub-food.lunch").performClick()
        // A new bill starts on no account; the account pill opens the picker.
        rule.onNodeWithTag("bill-account").assertTextEquals("不计入账户").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        rule.onNodeWithTag("bill-account").assertTextEquals("合成银行 · 合成储蓄卡")
        rule.onNodeWithTag("bill-confirm").assertTextEquals("=").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("−60.00 CNY").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(100_000L - 6_000, balance())

        // The category remembers the account it was last used with.
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-category-food").performClick()
        rule.onNodeWithTag("bill-account").assertTextEquals("合成银行 · 合成储蓄卡")
        androidx.test.espresso.Espresso.pressBack()
        waitTag("bills-list")

        // Edit: the amount goes from 60 to 45, and the balance follows. With no note the row shows "category-subcategory".
        rule.onNodeWithText("餐饮-午餐").performClick()
        waitTag("bill-edit")
        rule.onNodeWithTag("bill-edit").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-amount").performClick()
        repeat(5) { rule.onNodeWithTag("bill-key-BACKSPACE").performClick() }
        keys("45")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 4_500 }

        // Delete from the detail: the balance is back where it started.
        waitTag("bill-delete")
        rule.onNodeWithTag("bill-delete").performScrollTo().performClick()
        rule.onNodeWithTag("bill-delete-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L }
        waitTag("bills-list")
        rule.onNodeWithText("这个月没有账单。").assertExists()
    }

    /**
     * In a low landscape window the keypad sits beside the form, keeps its keys big enough to hit, the account picker
     * shows the accounts at once, and the form still records.
     */
    @Test fun in_landscape_the_keypad_sits_beside_the_form_and_still_records() {
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        keys("12")
        rule.onNodeWithTag("bill-account").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        try {
            rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            // The page is made again; once turned, the keypad no longer starts at the left edge.
            rule.waitUntil(8_000) { runCatching {
                rule.onAllNodesWithTag("bill-keypad").fetchSemanticsNodes().single().boundsInRoot.left > 0f
            }.getOrDefault(false) }
            assertTrue(rule.onNodeWithTag("bill-keypad").getBoundsInRoot().left >= rule.onNodeWithTag("bill-amount").getBoundsInRoot().right)
            rule.onNodeWithTag("bill-key-D1").assertHeightIsAtLeast(48.dp)
            rule.onNodeWithTag("bill-amount").assertTextContains("12.00", substring = true)
            // The account picker opens at nearly the window's full height, so an account shows without scrolling.
            rule.onNodeWithTag("bill-account").performScrollTo().performClick()
            waitTag("bill-account-picker")
            val row = rule.onNodeWithTag("bill-account-$cashId").assertIsDisplayed().getBoundsInRoot()
            assertTrue(row.bottom <= rule.onNodeWithTag("bill-account-picker").getBoundsInRoot().bottom)
            rule.onNodeWithTag("bill-account-$cashId").performClick()
            keys("3")
            rule.onNodeWithTag("bill-category-food").performScrollTo().performClick()
            rule.onNodeWithTag("bill-sub-food.lunch").performScrollTo().performClick()
            rule.onNodeWithTag("bill-account").assertTextEquals("合成银行 · 合成储蓄卡")
            rule.onNodeWithTag("bill-confirm").performClick()
            rule.waitUntil(8_000) { balance() == 100_000L - 12_300 }
            waitTag("bills-list")
        } finally {
            rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
    }

    @Test fun money_sent_to_an_outside_account_names_the_other_side() {
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-tab-TRANSFER").performClick()
        rule.onNodeWithTag("bill-transfer-from").performClick()
        waitTag("bill-account-picker")
        rule.assertReachesScreenBottom("bill-account-picker",
            hasScrollAction() and hasAnyAncestor(hasTestTag("bill-account-picker")))
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        // The account's balance shows under its name; an outside account has none.
        rule.onNodeWithTag("bill-transfer-from-balance", useUnmergedTree = true)
            .assertTextEquals("CNY · " + dev.valnook.feature.bills.plainAmount(100_000, 2))
        rule.onNodeWithTag("bill-transfer-to").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-external").performClick()
        rule.onAllNodesWithTag("bill-transfer-to-balance", useUnmergedTree = true).assertCountEquals(0)
        input("bill-counterparty", "合成房东")
        rule.letKeyboardOpen()
        // Back to a figure: the system keyboard goes away and the bill keypad returns.
        rule.onNodeWithTag("bill-amount").performClick()
        waitTag("bill-keypad")
        keys("200")
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成银行 · 合成储蓄卡 → 合成房东").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(100_000L - 20_000, balance())
    }

    @Test fun a_transfer_fee_may_be_negative_while_the_amount_outweighs_it() {
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-tab-TRANSFER").performClick()
        rule.onNodeWithTag("bill-transfer-from").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        rule.onNodeWithTag("bill-transfer-to").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-external").performClick()
        input("bill-counterparty", "合成收款方")
        rule.letKeyboardOpen()
        rule.onNodeWithTag("bill-amount").performClick()
        waitTag("bill-keypad")
        keys("200")
        // The fee starts with a minus; one that takes the whole amount cannot be saved.
        rule.onNodeWithTag("bill-fee").performClick()
        keys("-250")
        rule.onNodeWithTag("bill-fee").assertTextContains("−250.00", substring = true)
        // A leading minus is a sign, not a sum to work out: the key saves rather than reading "=".
        rule.onNodeWithTag("bill-confirm").assertTextEquals(rule.activity.getString(dev.valnook.feature.bills.R.string.bill_confirm)).performClick()
        rule.onNodeWithTag("bill-problem").assertTextEquals(rule.activity.getString(dev.valnook.feature.bills.R.string.bill_problem_fee))
        repeat(3) { rule.onNodeWithTag("bill-key-BACKSPACE").performClick() }
        keys("5")
        rule.onNodeWithTag("bill-fee").assertTextContains("−5.00", substring = true)
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { balance() == 100_000L - 19_500 }

        // The detail reads the fee with a minus, and an edit starts from it.
        rule.onNodeWithText("合成银行 · 合成储蓄卡 → 合成收款方").performClick()
        waitTag("bill-edit")
        rule.onNodeWithText("−5.00 CNY").assertExists()
        rule.onNodeWithTag("bill-edit").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-fee").assertTextContains("−5.00", substring = true)
    }

    @Test fun a_transfer_to_a_credit_card_is_noted_as_a_repayment_until_it_is_not_one() {
        val card = runBlocking {
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成信用卡", "",
                listOf(CashBalanceChange("CNY", -50_000, null, name = "合成信用卡",
                    type = dev.valnook.domain.model.BalanceAccountType.CREDIT,
                    credit = dev.valnook.domain.model.CreditAccountInput(5_000_000, 7,
                        dev.valnook.domain.model.CreditDueRule.AfterStatementDays(20), null))))).id
            db.cash().accountIds(account).single()
        }
        fun note() = rule.onNodeWithTag("bill-note").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
        fun pickTarget(tag: String) {
            rule.onNodeWithTag("bill-transfer-to").performClick()
            waitTag("bill-account-picker")
            rule.onNodeWithTag(tag).performClick()
            rule.waitForIdle()
        }
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-tab-TRANSFER").performClick()
        rule.onNodeWithTag("bill-transfer-from").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        // In the app's language (Chinese here, while the device reads English).
        pickTarget("bill-account-$card")
        assertEquals("信用卡还款", note())
        pickTarget("bill-external")
        assertEquals("", note())
        pickTarget("bill-account-$card")
        assertEquals("信用卡还款", note())
        // Changed by hand, it stays when the transfer goes elsewhere.
        rule.onNodeWithTag("bill-note").performTextReplacement("信用卡还款，提前")
        pickTarget("bill-external")
        assertEquals("信用卡还款，提前", note())
    }

    @Test fun the_two_sides_of_a_transfer_swap_with_what_left_and_what_arrived() {
        val (change, dollars) = runBlocking {
            graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成钱包", "", listOf(
                CashBalanceChange("CNY", 10_000, null, name = "合成零钱"), CashBalanceChange("USD", 10_000, null, name = "合成美元"))))
            val cash = graph.overview.snapshot().cash
            cash.single { it.name == "合成零钱" }.id to cash.single { it.name == "合成美元" }.id
        }
        fun pick(side: String, id: Long) {
            rule.onNodeWithTag(side).performClick()
            waitTag("bill-account-picker")
            rule.onNodeWithTag("bill-account-$id").performScrollTo().performClick()
            rule.waitForIdle()
        }
        fun bounds(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-tab-TRANSFER").performClick()
        pick("bill-transfer-from", cashId)
        pick("bill-transfer-to", change)
        // The button sits right of the two sides, between them.
        val swap = bounds("bill-transfer-swap")
        assertTrue(swap.left >= bounds("bill-transfer-from").right && swap.left >= bounds("bill-transfer-to").right)
        assertTrue(swap.center.y > bounds("bill-transfer-from").center.y && swap.center.y < bounds("bill-transfer-to").center.y)
        rule.onNodeWithTag("bill-transfer-swap").performClick()
        rule.onNodeWithTag("bill-transfer-from").assertTextContains("合成零钱", substring = true)
        rule.onNodeWithTag("bill-transfer-to").assertTextContains("合成储蓄卡", substring = true)

        // Across currencies what left and what arrived swap too, and the bill saves with them.
        pick("bill-transfer-to", dollars)
        rule.onNodeWithTag("bill-amount").performClick()
        waitTag("bill-keypad")
        keys("710")
        rule.onNodeWithTag("bill-to-amount").performClick()
        repeat(12) { rule.onNodeWithTag("bill-key-BACKSPACE").performClick() }
        keys("100")
        rule.onNodeWithTag("bill-transfer-swap").performClick()
        rule.onNodeWithTag("bill-transfer-from").assertTextContains("合成美元", substring = true)
        rule.onNodeWithTag("bill-amount").assertTextContains("100.00", substring = true)
        rule.onNodeWithTag("bill-to-amount").assertTextContains("710.00", substring = true)
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { runBlocking { db.cash().cashAccount(dollars)!!.balance_minor } == 0L }
        assertEquals(10_000L + 71_000, runBlocking { db.cash().cashAccount(change)!!.balance_minor })
    }

    @Test fun a_new_category_with_its_own_icon_appears_on_the_form() {
        rule.onNodeWithTag("bills-categories").performClick()
        waitTag("bill-categories")
        rule.onNodeWithTag("bill-add-category").performClick()
        waitTag("bill-category-editor")
        input("bill-category-name", "合成宠物")
        rule.onNodeWithTag("bill-color-brown").performClick()
        rule.onNodeWithTag("bill-category-editor").performScrollToNode(hasTestTag("bill-icon-paw"))
        rule.onNodeWithTag("bill-icon-paw").performClick()
        rule.onNodeWithTag("bill-category-save").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-category-editor").fetchSemanticsNodes().isEmpty() }
        val created = runBlocking { graph.bills!!.observeCategories().first().single { it.customName == "合成宠物" } }
        assertEquals("paw" to "brown", created.iconKey to created.colorKey)
        assertTrue(created.parentId == null)
    }

    /** Deleting a category asks what happens to its bills: moved to another category, or deleted with the balance back. */
    @Test fun a_category_with_bills_is_deleted_by_moving_or_deleting_them() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        fun record(sub: String, amount: Long) = runBlocking {
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                graph.clock.millis(), amount, "CNY", 0, cashId, amount, categoryId = key("food"), subCategoryId = key(sub))))
        }
        record("food.lunch", 1_000); record("food.lunch", 500); record("food.breakfast", 300)
        assertEquals(100_000L - 1_800, balance())
        rule.onNodeWithTag("bills-categories").performClick()
        waitTag("bill-categories")
        fun open(tag: String) {
            rule.onNodeWithTag("bill-categories").performScrollToNode(hasTestTag("bill-category-line-$tag"))
            rule.onNodeWithTag("bill-category-line-$tag").performClick()
            waitTag("bill-category-editor")
        }

        // A top-level category with subcategories cannot go yet, and says why.
        open("food")
        rule.onNodeWithTag("bill-category-delete").assertIsNotEnabled()
        rule.onNodeWithTag("bill-category-delete-blocked").assertTextEquals("请先删除它的子分类，隐藏的也要删除。")
        androidx.test.espresso.Espresso.pressBack()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-category-editor").fetchSemanticsNodes().isEmpty() }

        // Lunch's two bills are deleted; the balance keeps their money, as only deleting a bill on its own moves it back.
        open("food.lunch")
        rule.onNodeWithTag("bill-category-delete").performClick()
        waitTag("bill-category-delete-dialog")
        rule.onNodeWithText("这个分类下有 2 笔账单。").assertExists()
        rule.onNodeWithTag("bill-category-delete-confirm").assertIsNotEnabled()
        rule.onNodeWithTag("bill-category-delete-bills").performClick()
        rule.onNodeWithTag("bill-category-delete-confirm").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-category-line-food.lunch").fetchSemanticsNodes().isEmpty() }
        assertEquals(100_000L - 1_800, balance())
        assertEquals(listOf("餐饮-午餐", "餐饮-午餐"), db.openHelper.readableDatabase.query("SELECT note FROM cash_entries WHERE source_kind='BILL_REMOVED' AND cash_account_id=?",
            arrayOf(cashId)).use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() })

        // Breakfast's bill moves to dinner and keeps its money.
        open("food.breakfast")
        rule.onNodeWithTag("bill-category-delete").performClick()
        waitTag("bill-category-delete-dialog")
        rule.onNodeWithTag("bill-category-delete-move").performClick()
        rule.onNodeWithTag("bill-category-delete-dialog").performScrollToNode(hasTestTag("bill-move-to-food.dinner"))
        rule.onNodeWithTag("bill-move-to-food.dinner").performClick()
        rule.onNodeWithTag("bill-category-delete-confirm").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-category-line-food.breakfast").fetchSemanticsNodes().isEmpty() }
        val moved = runBlocking { db.bills().billsOnCategory(key("food.dinner")) }
        assertEquals(listOf(300L), moved.map { it.amount_minor })
        assertEquals(100_000L - 1_800, balance())
    }

    private fun recordLunch(amount: Long): Long = runBlocking {
        val categories = graph.bills!!.observeCategories().first()
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
            graph.clock.millis() - 60_000, amount, "CNY", 0, cashId, amount, categoryId = key("food"),
            subCategoryId = key("food.lunch")))).id
    }

    /** Part of an expense comes back as its own row, shows on the expense, and can be undone. */
    @Test fun a_partial_refund_comes_back_and_can_be_undone() {
        val lunch = recordLunch(10_000)
        rule.waitUntil(8_000) { rule.onAllNodesWithText("餐饮-午餐").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("餐饮-午餐").performClick()
        waitTag("bill-refund")
        rule.onNodeWithTag("bill-refund").performScrollTo().performClick()
        waitTag("bill-settle")
        // It starts from everything that is left, back to the account it was paid from.
        rule.onNodeWithTag("bill-settle-amount").assertTextContains("100.00", substring = true)
        rule.onNodeWithTag("bill-settle-account").assertTextEquals("合成银行 · 合成储蓄卡")
        rule.onNodeWithTag("bill-key-BACKSPACE").performTouchInput { longClick() }
        keys("30")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 10_000 + 3_000 }
        waitTag("bill-settlements")
        val refund = runBlocking { db.bills().children(lunch).single() }
        androidx.test.espresso.Espresso.pressBack()
        waitTag("bills-list")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("退款 · 餐饮-午餐").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("已退 30.00", substring = true).assertExists()

        rule.onNodeWithText("餐饮-午餐").performClick()
        waitTag("bill-undo-${refund.id}")
        rule.onNodeWithTag("bill-undo-${refund.id}").performScrollTo().performClick()
        rule.onNodeWithTag("bill-undo-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 10_000 }
    }

    /** An expense to be paid back starts out of income and expense, names who pays, and is paid back in full. */
    @Test fun an_expense_to_be_paid_back_is_paid_back_and_goes_with_its_bill() {
        rule.onNodeWithTag("add-bill").performClick()
        waitTag("bill-editor")
        keys("80")
        rule.onNodeWithTag("bill-category-food").performClick()
        rule.onNodeWithTag("bill-sub-food.dinner").performClick()
        rule.onNodeWithTag("bill-account").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        rule.onNodeWithTag("bill-reimbursable").performScrollTo().performClick()
        rule.onNodeWithTag("bill-count-in-stats").assertTextEquals("不计入收支")
        // Unmarked in the same form, it counts again as it did before.
        rule.onNodeWithTag("bill-reimbursable").performClick()
        rule.onNodeWithTag("bill-count-in-stats").assertTextEquals("计入收支")
        rule.onNodeWithTag("bill-reimbursable").performClick()
        rule.onNodeWithTag("bill-count-in-stats").assertTextEquals("不计入收支")
        rule.onNodeWithTag("bill-payer").performTextInput("合成公司")
        rule.onNodeWithTag("bill-amount").performClick()
        waitTag("bill-keypad")
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("待回款 80.00", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(100_000L - 8_000, balance())

        rule.onNodeWithText("餐饮-晚餐").performClick()
        waitTag("bill-reimburse")
        rule.onNodeWithText("合成公司").assertExists()
        rule.onNodeWithTag("bill-reimburse").performScrollTo().performClick()
        waitTag("bill-settle")
        rule.onNodeWithTag("bill-settle-amount").assertTextContains("80.00", substring = true)
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L }
        rule.waitUntil(8_000) { rule.onAllNodesWithText("已回款").fetchSemanticsNodes().isNotEmpty() }

        // Deleting the bill takes its reimbursement along; the account ends where it started.
        rule.onNodeWithTag("bill-delete").performScrollTo().performClick()
        rule.onNodeWithText("将同时删除 1 笔退款和报销回款，所有账户的余额一起回退。").assertExists()
        rule.onNodeWithTag("bill-delete-confirm").performClick()
        waitTag("bills-list")
        rule.waitUntil(8_000) { runBlocking { db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM bill_entries WHERE is_deleted=0").use { it.moveToFirst(); it.getInt(0) } } == 0 }
        assertEquals(100_000L, balance())
    }

    /** Settings sums up what is owed; several expenses are paid back at once, one of them in part. */
    @Test fun several_expenses_are_paid_back_at_once_from_settings() {
        val trip = owed(5_000, "合成公司")
        val dinner = owed(3_000, "合成朋友")
        recordLunch(1_000)
        assertEquals(100_000L - 9_000, balance())
        rule.onNodeWithTag("nav-settings").performClick()
        waitTag("settings-reimbursements")
        rule.onNodeWithTag("settings-reimbursements").assertTextContains("2 笔", substring = true)
        rule.onNodeWithTag("settings-reimbursements").performClick()
        waitTag("reimbursements")
        waitTag("reimbursement-$trip")
        rule.onNodeWithTag("reimbursement-$dinner").assertExists()
        // Only one payer's.
        rule.onNodeWithTag("reimbursements-payer-合成朋友").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("reimbursement-$trip").fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("reimbursements-payer-合成朋友").performClick()
        waitTag("reimbursement-$trip")

        rule.onNodeWithTag("reimbursements-select").performClick()
        rule.onNodeWithTag("reimbursement-$trip").performClick()
        rule.onNodeWithTag("reimbursement-$dinner").performClick()
        rule.onNodeWithTag("reimbursements-batch-next").performClick()
        waitTag("reimbursements-batch")
        rule.onNodeWithTag("reimbursements-batch-account").assertTextEquals("合成银行 · 合成储蓄卡")
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("reimbursements-batch-amount-$dinner"))).performTextReplacement("10")
        rule.onNodeWithTag("reimbursements-batch-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 9_000 + 5_000 + 1_000 }
        val states = runBlocking { listOf(trip, dinner).map { db.bills().bill(it)!!.reimburse_state } }
        assertEquals(listOf("DONE", "PARTIAL"), states)
        // Back on the list, only what is still owed is left.
        waitTag("reimbursements")
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("reimbursement-$trip").fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("reimbursement-$dinner").assertExists()
    }

    /** Paid with a coupon the bill does not record, the full price comes back: the extra is said, not refused. */
    @Test fun more_than_was_paid_can_come_back_for_a_bill_paid_with_a_coupon() {
        val lunch = owed(8_000, "合成公司")
        waitTag("bill-row-$lunch")
        rule.onNodeWithTag("bill-row-$lunch").performClick()
        waitTag("bill-reimburse")
        rule.onNodeWithTag("bill-reimburse").performScrollTo().performClick()
        waitTag("bill-settle")
        rule.onNodeWithTag("bill-settle-amount").assertTextContains("80.00", substring = true)
        rule.onNodeWithTag("bill-settle-beyond").assertDoesNotExist()
        rule.onNodeWithTag("bill-key-BACKSPACE").performTouchInput { longClick() }
        keys("100")
        rule.onNodeWithTag("bill-settle-beyond").assertTextEquals("超出剩余待回款 20.00 CNY，超出部分不计入收入。")
        rule.onNodeWithTag("bill-settle-problem").assertDoesNotExist()
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 8_000 + 10_000 }
        waitTag("bill-settlements")
        // Nothing is left to pay back; the detail says how much more came back.
        rule.onNodeWithText("多报销").assertExists()
        rule.onNodeWithText("还剩").assertDoesNotExist()
        assertTrue(rule.onAllNodesWithTag("bill-reimburse").fetchSemanticsNodes().isEmpty())
        assertEquals("DONE", runBlocking { db.bills().bill(lunch)!!.reimburse_state })
    }

    /** In a batch too, one may come back beyond what is left of it. */
    @Test fun a_batch_may_pay_one_back_beyond_what_is_left() {
        val taxi = owed(3_000, "合成公司")
        rule.onNodeWithTag("nav-settings").performClick()
        waitTag("settings-reimbursements")
        rule.onNodeWithTag("settings-reimbursements").performClick()
        waitTag("reimbursement-$taxi")
        rule.onNodeWithTag("reimbursements-select").performClick()
        rule.onNodeWithTag("reimbursement-$taxi").performClick()
        rule.onNodeWithTag("reimbursements-batch-next").performClick()
        waitTag("reimbursements-batch")
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("reimbursements-batch-amount-$taxi"))).performTextReplacement("35")
        rule.onNodeWithTag("reimbursements-batch-beyond-$taxi").assertTextEquals("超出剩余待回款 5.00 CNY，超出部分不计入收入。")
        rule.onNodeWithTag("reimbursements-batch-confirm").performClick()
        rule.waitUntil(8_000) { balance() == 100_000L - 3_000 + 3_500 }
        assertEquals("DONE", runBlocking { db.bills().bill(taxi)!!.reimburse_state })
    }

    /** What is left of an expense to be paid back can be given up, and waited for again. */
    @Test fun what_is_left_can_be_given_up_and_waited_for_again() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        val gift = runBlocking {
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                graph.clock.millis() - 60_000, 2_000, "CNY", 0, cashId, 2_000, categoryId = key("social"),
                subCategoryId = key("social.gifts"), countInStats = false, reimbursable = true))).id
        }
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-row-$gift").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("bill-row-$gift").performClick()
        waitTag("bill-waive")
        rule.onNodeWithTag("bill-waive").performScrollTo().performClick()
        rule.waitUntil(8_000) { runBlocking { db.bills().bill(gift)!!.reimburse_state } == "WAIVED" }
        waitTag("bill-unwaive")
        // What was given up is the user's own spending, so it counts.
        rule.onNodeWithText("未回款部分").assertExists()
        // Given up, nothing more can be paid back until it is waited for again.
        assertTrue(rule.onAllNodesWithTag("bill-reimburse").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("bill-unwaive").performScrollTo().performClick()
        rule.waitUntil(8_000) { runBlocking { db.bills().bill(gift)!!.reimburse_state } == "PENDING" }
        waitTag("bill-reimburse")
    }

    /** A discount shows under the amount, with its currency when the bill was paid in another one. */
    @Test fun a_discount_shows_under_the_amount() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        val (local, abroad, plain) = runBlocking {
            fun save(draft: BillDraft) = runBlocking { graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, draft)).id }
            val at = graph.clock.millis() - 60_000
            Triple(
                save(BillDraft(BillType.EXPENSE, at, 10_000, "CNY", 1_570, cashId, 8_430, categoryId = key("food"))),
                // 10.00 USD less 2.00 off, at 7 to the yuan: the account paid 56.00 CNY.
                save(BillDraft(BillType.EXPENSE, at, 1_000, "USD", 200, cashId, 5_600, java.math.BigDecimal("7"),
                    dev.valnook.domain.model.BillRateSource.ONE_TIME, categoryId = key("food"))),
                save(BillDraft(BillType.EXPENSE, at, 3_000, "CNY", 0, cashId, 3_000, categoryId = key("food"))))
        }
        waitTag("bill-row-$plain")
        rule.onNodeWithTag("bill-row-discount-$local", useUnmergedTree = true).assertTextEquals("优惠 15.70")
        rule.onNodeWithTag("bill-row-discount-$abroad", useUnmergedTree = true).assertTextEquals("优惠 2.00 USD")
        rule.onNodeWithTag("bill-row-discount-$plain", useUnmergedTree = true).assertDoesNotExist()
    }

    /** Totals count a bill at the rate stored for its own day, ahead of today's rate. */
    @Test fun totals_use_the_rate_of_the_bills_own_day() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        val dollars = runBlocking {
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveFinancialSettings(settings.revision,
                dev.valnook.domain.model.Currency.of("CNY"), listOf(dev.valnook.domain.model.FxRate(
                    dev.valnook.domain.model.Currency.of("USD"), dev.valnook.domain.model.Currency.of("CNY"), java.math.BigDecimal("7")))))
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成外币卡", "",
                listOf(CashBalanceChange("USD", 50_000, null, name = "合成美元")))).id
            db.cash().accountIds(account).single()
        }
        val at = graph.clock.millis() - 60_000
        runBlocking {
            // That day's stored rate: 1 CNY = 0.125 USD, so 8 yuan to the dollar where today's rate says 7.
            val day = java.time.Instant.ofEpochMilli(at).atZone(graph.clock.zone).toLocalDate().toEpochDay()
            db.fx().insertHistory(listOf(dev.valnook.data.database.FxRateHistoryEntity("CNY", "USD", day, day, "0.125", 1)))
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE, at, 1_000,
                "USD", 0, dollars, 1_000, categoryId = categories.single { it.builtinKey == "food" }.id)))
        }
        rule.waitUntil(8_000) {
            rule.onAllNodes(hasTestTag("bills-month-expense") and hasText("≈ 80.00 CNY")).fetchSemanticsNodes().isNotEmpty()
        }
        // Nowhere at today's rate: neither the month nor the day.
        rule.onAllNodesWithText("70.00 CNY", substring = true).assertCountEquals(0)
    }

    /**
     * A bill paid from an account in neither currency shows what it came to in the base currency, at its day's
     * stored rate or else today's; nothing shows when either currency is the base, for a transfer, or without a rate.
     */
    @Test fun the_detail_shows_the_base_currency_only_when_both_currencies_are_foreign() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        val food = categories.single { it.builtinKey == "food" }.id
        fun currency(code: String) = dev.valnook.domain.model.Currency.of(code)
        val at = graph.clock.millis() - 60_000
        val day = java.time.Instant.ofEpochMilli(at).atZone(graph.clock.zone).toLocalDate()
        val ids = runBlocking {
            val settings = graph.settings.observeSettings().first()
            // USD and HKD have today's rates; JPY has none. Only USD has a rate stored for the bills' day.
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveFinancialSettings(settings.revision,
                currency("CNY"), listOf(dev.valnook.domain.model.FxRate(currency("USD"), currency("CNY"), java.math.BigDecimal("7")),
                    dev.valnook.domain.model.FxRate(currency("HKD"), currency("CNY"), java.math.BigDecimal("0.9")))))
            db.fx().insertHistory(listOf(dev.valnook.data.database.FxRateHistoryEntity("CNY", "USD", day.toEpochDay(),
                day.toEpochDay(), "0.125", 1)))
            fun account(code: String) = runBlocking {
                val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成$code", "",
                    listOf(CashBalanceChange(code, 500_000, null, name = "合成$code")))).id
                db.cash().accountIds(account).single()
            }
            val usd = account("USD"); val hkd = account("HKD"); val jpy = account("JPY")
            fun save(draft: BillDraft) = runBlocking { graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, draft)).id }
            mapOf(
                // 10.00 EUR paid as 11.00 USD: at the day's 8, 88.00 CNY.
                "day" to save(BillDraft(BillType.EXPENSE, at, 1_000, "EUR", 0, usd, 1_100, java.math.BigDecimal("1.1"),
                    dev.valnook.domain.model.BillRateSource.ONE_TIME, categoryId = food, note = "合成甲")),
                // 100.00 HKD from the HKD account, no stored day: today's 0.9, 90.00 CNY.
                "today" to save(BillDraft(BillType.EXPENSE, at, 10_000, "HKD", 0, hkd, 10_000, categoryId = food, note = "合成乙")),
                "base-bill" to save(BillDraft(BillType.EXPENSE, at, 7_000, "CNY", 0, usd, 1_000, java.math.BigDecimal("0.142857"),
                    dev.valnook.domain.model.BillRateSource.ONE_TIME, categoryId = food, note = "合成丙")),
                "base-account" to save(BillDraft(BillType.EXPENSE, at, 1_000, "USD", 0, cashId, 7_000, java.math.BigDecimal("7"),
                    dev.valnook.domain.model.BillRateSource.ONE_TIME, categoryId = food, note = "合成丁")),
                "transfer" to save(BillDraft(BillType.TRANSFER, at, 1_000, "USD", 0, usd, 1_000,
                    transferKind = dev.valnook.domain.model.TransferKind.TO_EXTERNAL, counterparty = "合成收款人")),
                "no-rate" to save(BillDraft(BillType.EXPENSE, at, 1_000, "JPY", 0, jpy, 1_000, categoryId = food, note = "合成戊")))
        }
        val dayText = day.format(java.time.format.DateTimeFormatter.ofPattern("MM-dd"))
        fun open(key: String) {
            // Rows further down are only composed once scrolled to.
            rule.waitUntil(8_000) { runCatching {
                rule.onNodeWithTag("bills-list").performScrollToNode(hasTestTag("bill-row-${ids.getValue(key)}")) }.isSuccess }
            rule.onNodeWithTag("bill-row-${ids.getValue(key)}").performClick()
            waitTag("bill-edit")
        }
        fun back() { androidx.test.espresso.Espresso.pressBack(); waitTag("bills-list") }
        open("day")
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("detail-折合 CNY").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("detail-折合 CNY").assertTextContains("88.00 CNY · 按 $dayText 汇率", substring = true)
        back()
        open("today")
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("detail-折合 CNY").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("detail-折合 CNY").assertTextContains("90.00 CNY · 按今天汇率", substring = true)
        back()
        listOf("base-bill", "base-account", "transfer", "no-rate").forEach { key ->
            open(key)
            rule.waitForIdle()
            rule.onNodeWithTag("detail-折合 CNY").assertDoesNotExist()
            back()
        }
    }

    /** A note search looks in the month on screen unless told to look in another month, a year or everywhere. */
    @Test fun a_search_looks_in_the_month_on_screen_unless_told_otherwise() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        val now = java.time.Instant.ofEpochMilli(graph.clock.millis()).atZone(graph.clock.zone)
        fun coffee(at: java.time.ZonedDateTime, note: String) = runBlocking {
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                at.toInstant().toEpochMilli(), 1_000, "CNY", 0, cashId, 1_000, categoryId = key("food"),
                subCategoryId = key("food.drinks"), note = note))).id
        }
        val lastMonth = now.minusMonths(1)
        coffee(now.minusHours(1), "合成咖啡 本月")
        coffee(lastMonth, "合成咖啡 上月")
        coffee(now.minusYears(1), "合成咖啡 去年")
        fun shown(note: String) = rule.onAllNodesWithText(note).fetchSemanticsNodes().isNotEmpty()
        rule.onNodeWithTag("bills-search-toggle").performClick()
        waitTag("bills-search")
        input("bills-search", "合成咖啡")
        rule.waitUntil(8_000) { shown("合成咖啡 本月") }
        assertTrue(!shown("合成咖啡 上月") && !shown("合成咖啡 去年"))

        rule.onNodeWithTag("bills-scope-all").performClick()
        rule.waitUntil(8_000) { shown("合成咖啡 上月") && shown("合成咖啡 去年") }

        rule.onNodeWithTag("bills-scope-year").performClick()
        rule.onNodeWithTag("bills-scope-year-${now.year}").performClick()
        rule.waitUntil(8_000) { !shown("合成咖啡 去年") }
        // Last month may still be this year or, in January, the year before.
        assertEquals(lastMonth.year == now.year, shown("合成咖啡 上月"))

        rule.onNodeWithTag("bills-scope-month").performClick()
        rule.onNodeWithTag("bills-scope-month-${java.time.YearMonth.from(lastMonth)}").performClick()
        rule.waitUntil(8_000) { shown("合成咖啡 上月") && !shown("合成咖啡 本月") }

        // Closing the search forgets its scope.
        rule.onNodeWithTag("bills-search-toggle").performClick()
        rule.onNodeWithTag("bills-search-toggle").performClick()
        waitTag("bills-search")
        input("bills-search", "合成咖啡")
        rule.waitUntil(8_000) { shown("合成咖啡 本月") }
        assertTrue(!shown("合成咖啡 上月"))
    }

    /** A credit card in the account filter can be read by billing cycle, paged by cycle, until another account is picked. */
    @Test fun a_credit_card_can_be_listed_by_billing_cycle() {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        val food = categories.single { it.builtinKey == "food" }.id
        runBlocking {
            // Totals need a base currency.
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveFinancialSettings(settings.revision,
                dev.valnook.domain.model.Currency.of("CNY"), emptyList()))
        }
        val profile = dev.valnook.domain.model.CreditAccountProfile(5_000_000, 7,
            dev.valnook.domain.model.CreditDueRule.AfterStatementDays(20), null)
        val card = runBlocking {
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成信用银行", "",
                listOf(CashBalanceChange("CNY", -50_000, null, name = "合成信用卡",
                    type = dev.valnook.domain.model.BalanceAccountType.CREDIT,
                    credit = dev.valnook.domain.model.CreditAccountInput(5_000_000, 7,
                        dev.valnook.domain.model.CreditDueRule.AfterStatementDays(20), null))))).id
            db.cash().accountIds(account).single()
        }
        val now = java.time.Instant.ofEpochMilli(graph.clock.millis()).atZone(graph.clock.zone)
        val current = dev.valnook.domain.calculation.CreditBillingCalendar.currentCycle(now.toLocalDate(), profile)
        fun spend(account: Long, at: java.time.ZonedDateTime, amount: Long, note: String) = runBlocking {
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                at.toInstant().toEpochMilli(), amount, "CNY", 0, account, amount, categoryId = food, note = note)))
        }
        spend(card, now, 8_800, "合成本期消费")
        spend(card, current.start.minusDays(1).atTime(12, 0).atZone(graph.clock.zone), 4_400, "合成上期消费")
        spend(cashId, now, 500, "合成储蓄消费")
        rule.waitUntil(8_000) { shown("合成储蓄消费") }
        // Only a credit card offers cycles.
        rule.onAllNodesWithTag("bills-filter-cycle").assertCountEquals(0)

        pickAccount(card)
        waitTag("bills-filter-cycle")
        rule.onNodeWithTag("bills-filter-cycle").performClick()
        rule.onNode(hasText("（本期）", substring = true)).performClick()
        rule.waitUntil(8_000) { shown("合成本期消费") && !shown("合成上期消费") && !shown("合成储蓄消费") }
        rule.onNodeWithTag("ledger-month").assertTextContains("（本期）", substring = true)
        // The header counts the card's bills in the cycle.
        expense("88.00 CNY")

        rule.onNodeWithTag("month-previous").performClick()
        rule.waitUntil(8_000) { shown("合成上期消费") && !shown("合成本期消费") }
        expense("44.00 CNY")

        // Another account goes back to the month, counted for that account.
        pickAccount(cashId)
        rule.waitUntil(8_000) { shown("合成储蓄消费") && rule.onAllNodesWithTag("bills-filter-cycle").fetchSemanticsNodes().isEmpty() }
        assertTrue(!shown("合成本期消费"))
        expense("5.00 CNY")
        rule.onNodeWithTag("bills-filter-summary-text").assertTextEquals("已筛选：合成银行 · 合成储蓄卡")

        // Clearing counts the whole month again.
        rule.onNodeWithTag("bills-filter-clear").performClick()
        rule.waitUntil(8_000) { shown("合成本期消费") && shown("合成储蓄消费") }
        expense("93.00 CNY")
        rule.onAllNodesWithTag("bills-filter-summary").assertCountEquals(0)
    }

    /** Picks the account filter in its sheet; the sheet closes. */
    private fun pickAccount(cashAccountId: Long) {
        rule.onNodeWithTag("bills-filter-account").performClick()
        waitTag("bills-account-sheet")
        rule.onNodeWithTag("bills-account-options").performScrollToNode(hasTestTag("bills-account-$cashAccountId"))
        rule.onNodeWithTag("bills-account-$cashAccountId").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bills-account-sheet").fetchSemanticsNodes().isEmpty() }
    }

    /** Lunch and a taxi ride as expenses, and pay as income, all today; totals in yuan. Returns the lunch. */
    private fun recordForFilters(): Long {
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        return runBlocking {
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveFinancialSettings(settings.revision,
                dev.valnook.domain.model.Currency.of("CNY"), emptyList()))
            fun save(type: BillType, amount: Long, top: String, sub: String, note: String) = runBlocking {
                graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(type,
                    graph.clock.millis() - 60_000, amount, "CNY", 0, cashId, amount, categoryId = key(top),
                    subCategoryId = key(sub), note = note))).id
            }
            val lunch = save(BillType.EXPENSE, 3_000, "food", "food.lunch", "合成午餐")
            save(BillType.EXPENSE, 2_000, "transport", "transport.taxi", "合成打车")
            save(BillType.INCOME, 100_000, "income.pay", "income.pay.salary", "合成工资")
            lunch
        }
    }

    /** With `-e shots true`, the screen as it is now, for looking at by hand. */
    private fun capture(name: String) {
        if (!TestShots.enabled) return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(context.getExternalFilesDir(null), "bills-test/$name.png")
        output.parentFile!!.mkdirs()
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun shown(note: String) = rule.onAllNodesWithText(note).fetchSemanticsNodes().isNotEmpty()

    private fun expense(text: String) = rule.waitUntil(8_000) {
        rule.onAllNodes(hasTestTag("bills-month-expense") and hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    /**
     * A category picked in its sheet narrows the list, and the header counts only what is left. The type follows the
     * category, and expense keeps the refund its total nets out.
     */
    @Test fun a_category_picked_in_its_sheet_narrows_the_list_and_the_totals() {
        val lunch = recordForFilters()
        runBlocking {
            graph.commands.execute(SettleBill(UUID.randomUUID().toString(), lunch,
                graph.bills!!.observeBill(lunch).first()!!.revision, BillType.REFUND,
                SettlementDraft(graph.clock.millis() - 30_000, 1_000, cashId, 1_000)))
        }
        val categories = runBlocking { graph.bills!!.observeCategories().first() }
        fun key(value: String) = categories.single { it.builtinKey == value }.id
        rule.waitUntil(8_000) { shown("合成午餐") && shown("退款 · 合成午餐") && shown("合成打车") && shown("合成工资") }
        expense("40.00 CNY")
        rule.onAllNodesWithTag("bills-filter-summary").assertCountEquals(0)

        rule.onNodeWithTag("bills-filter-category").performClick()
        waitTag("bills-category-sheet")
        // With any type it opens on expense categories.
        rule.onNodeWithTag("bills-category-kind-EXPENSE").assertIsSelected()
        rule.onNodeWithTag("bills-category-expand-${key("food")}").performClick()
        rule.onNodeWithTag("bills-category-${key("food.lunch")}").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bills-category-sheet").fetchSemanticsNodes().isEmpty() }
        rule.waitUntil(8_000) { shown("合成午餐") && shown("退款 · 合成午餐") && !shown("合成打车") && !shown("合成工资") }
        expense("20.00 CNY")
        rule.onAllNodesWithTag("bills-month-income-balance").assertCountEquals(0)
        rule.onNodeWithText("已筛选 · 2 笔").assertExists()
        rule.onNodeWithTag("bills-filter-category").assertTextContains("餐饮 › 午餐")
        rule.onNodeWithTag("bills-filter-summary-text").assertTextEquals("已筛选：餐饮 › 午餐")
        // The type follows the category.
        rule.onNodeWithTag("bills-type-EXPENSE").assertIsSelected()
        capture("bills-filter-category-refund")

        // Its parent takes in every food subcategory; the sheet now opens on the chosen one.
        rule.onNodeWithTag("bills-filter-category").performClick()
        waitTag("bills-category-sheet")
        rule.onNodeWithTag("bills-category-${key("food.lunch")}").assertIsSelected()
        rule.onNodeWithTag("bills-category-${key("food")}").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bills-category-sheet").fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("bills-filter-category").assertTextContains("餐饮")
        rule.waitUntil(8_000) { shown("合成午餐") && !shown("合成打车") }

        // Income cannot have a food category, so it goes. The type control already shows the type: no summary line.
        rule.onNodeWithTag("bills-type-INCOME").performClick()
        rule.waitUntil(8_000) { shown("合成工资") && !shown("合成午餐") && !shown("退款 · 合成午餐") }
        rule.waitUntil(8_000) {
            rule.onAllNodes(hasTestTag("bills-month-income") and hasText("1 000.00 CNY")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onAllNodesWithTag("bills-month-expense").assertCountEquals(0)
        rule.onAllNodesWithTag("bills-month-income-balance").assertCountEquals(0)
        rule.onNodeWithTag("bills-filter-category").assertTextContains("分类")
        rule.onAllNodesWithTag("bills-filter-summary").assertCountEquals(0)
    }

    /** Transfers are neither expense nor income: listing only them counts them and shows no totals. */
    @Test fun transfers_alone_are_counted_without_totals() {
        recordForFilters()
        runBlocking {
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.TRANSFER,
                graph.clock.millis() - 30_000, 2_000, "CNY", 0, cashId, 2_000,
                transferKind = dev.valnook.domain.model.TransferKind.TO_EXTERNAL, counterparty = "合成家人",
                note = "合成转账")))
        }
        rule.waitUntil(8_000) { shown("合成转账") && shown("合成午餐") }
        rule.onNodeWithTag("bills-type-TRANSFER").performClick()
        rule.waitUntil(8_000) { shown("合成转账") && !shown("合成午餐") && !shown("合成工资") }
        rule.onNodeWithText("已筛选 · 1 笔").assertExists()
        rule.onAllNodesWithTag("bills-month-expense").assertCountEquals(0)
        rule.onAllNodesWithTag("bills-month-income-balance").assertCountEquals(0)
        rule.onAllNodesWithTag("bills-filter-summary").assertCountEquals(0)
        capture("bills-filter-transfer")

        rule.onNodeWithTag("bills-type-ALL").performClick()
        rule.waitUntil(8_000) { shown("合成转账") && shown("合成午餐") }
        expense("50.00 CNY")
        rule.onNodeWithTag("bills-month-income-balance").assertExists()
    }

    /** With nothing left after filtering, the empty list offers to clear the filters. */
    @Test fun an_empty_filtered_list_clears_its_filters() {
        recordForFilters()
        rule.waitUntil(8_000) { shown("合成午餐") }
        // A transfer has no category to pick, and there are none this month.
        rule.onNodeWithTag("bills-type-TRANSFER").performClick()
        rule.onNodeWithTag("bills-filter-category").assertIsNotEnabled()
        waitTag("bills-empty-clear")
        rule.onNodeWithText("没有符合条件的账单。").assertExists()
        rule.onNodeWithTag("bills-empty-clear").assertTextEquals("清除筛选").performClick()
        rule.waitUntil(8_000) { shown("合成午餐") && shown("合成打车") && shown("合成工资") }
        rule.onNodeWithTag("bills-type-ALL").assertIsSelected()
        expense("50.00 CNY")
    }

    /**
     * The editor tells its page once that the bill is saved. The page asks from an effect keyed on the phase it last
     * drew, so it may ask again after the save; a second yes would close the page underneath too, or the app.
     */
    @Test fun a_finished_save_is_reported_once() {
        val id = recordLunch(10_000)
        val saved = SavedStateHandle()
        fun editor() = rule.runOnUiThread {
            BillEditorViewModel(id, null, BillTab.EXPENSE, graph.bills!!, graph.commands, graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, saved)
        }
        val vm = editor()
        rule.waitUntil(8_000) { vm.state.value.loaded }
        rule.runOnUiThread { vm.save() }
        rule.waitUntil(8_000) { vm.state.value.phase == BillSavePhase.SAVED }
        assertTrue(vm.consumeSaved())
        assertFalse(vm.consumeSaved())
        // Put back after the app was ended, the page has nothing left to report.
        assertFalse(editor().consumeSaved())
    }
}
