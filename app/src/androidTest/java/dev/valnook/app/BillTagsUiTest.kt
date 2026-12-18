package dev.valnook.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.NavigationConfiguration
import dev.valnook.domain.model.NavigationItemId
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import dev.valnook.domain.repository.SaveBillTag
import dev.valnook.domain.repository.SaveNavigationConfiguration
import dev.valnook.feature.bills.BillEditorViewModel
import dev.valnook.feature.bills.BillTab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import javax.inject.Inject

/** Choosing, making and managing bill tags from the bill page and from Settings, with synthetic data only. */
@HiltAndroidTest
class BillTagsUiTest {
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

    private fun gone(tag: String) = rule.waitUntil(8_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    /** The note box is the editable node itself; other fields hold it inside their frame. */
    private fun input(tag: String, text: String) =
        rule.onNode(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))).performTextInput(text)

    private fun newTag(name: String, color: String = "blue") = runBlocking {
        graph.commands.execute(SaveBillTag(UUID.randomUUID().toString(), null, null, name, color)).id
    }

    /** Tapping the amount puts the note's keyboard away and brings the keypad back. */
    private fun keypad() = rule.onNodeWithTag("bill-amount").performClick()

    private fun tagsOf(note: String) = runBlocking { graph.bills!!.observeSearch(note).first().map { it.tagIds } }

    private fun lunchForm(amount: String) {
        waitTag("bill-editor")
        amount.forEach { rule.onNodeWithTag("bill-key-D$it").performClick() }
        rule.onNodeWithTag("bill-category-food").performClick()
        rule.onNodeWithTag("bill-account").performClick()
        waitTag("bill-account-picker")
        rule.onNodeWithTag("bill-account-$cashId").performClick()
    }

    /**
     * A tag chosen in the sheet and one made from "#..." in the note are both saved; "record another" keeps them, as it
     * keeps the category, and a "#" not picked from stays in the note.
     */
    @Test fun tags_from_the_sheet_and_the_note_are_saved_and_kept_for_the_next_bill() {
        val trip = newTag("合成出差")
        rule.onNodeWithTag("add-bill").performClick()
        lunchForm("12")
        rule.onNodeWithTag("bill-tags-open").performClick()
        waitTag("bill-tag-sheet")
        rule.onNodeWithTag("bill-tag-chip-$trip").performClick()
        rule.onNodeWithTag("bill-tag-sheet-done").performClick()
        waitTag("bill-selected-tag-$trip")
        input("bill-note", "合成午饭 #合成客户")
        waitTag("bill-note-tag-create")
        rule.onNodeWithTag("bill-note-tag-create").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成午饭").fetchSemanticsNodes().isNotEmpty() }
        val client = runBlocking { graph.bills!!.observeTags().first().single { it.name == "合成客户" }.id }
        keypad()
        waitTag("bill-again")
        rule.onNodeWithTag("bill-again").performClick()
        rule.waitUntil(8_000) { tagsOf("合成午饭").size == 1 }
        assertEquals(listOf(listOf(trip, client).sorted()), tagsOf("合成午饭"))

        // The next bill starts with the same tags; an unpicked "#" is just text.
        waitTag("bill-selected-tag-$client")
        "8".forEach { rule.onNodeWithTag("bill-key-D$it").performClick() }
        input("bill-note", "合成晚饭 #合成")
        waitTag("bill-note-suggestions")
        keypad()
        waitTag("bill-confirm")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { tagsOf("合成晚饭").size == 1 }
        assertEquals(listOf(listOf(trip, client).sorted()), tagsOf("合成晚饭"))
        assertEquals("合成晚饭 #合成", runBlocking { graph.bills!!.observeSearch("合成晚饭").first().single().note })
    }

    /** Deleting a chosen tag on the tags page and coming back leaves the rest of the form as it was. */
    @Test fun a_chosen_tag_deleted_on_its_page_leaves_the_form_as_it_was() {
        val trip = newTag("合成出差")
        rule.onNodeWithTag("add-bill").performClick()
        lunchForm("30")
        input("bill-note", "合成备注")
        rule.onNodeWithTag("bill-tags-open").performClick()
        waitTag("bill-tag-sheet")
        rule.onNodeWithTag("bill-tag-chip-$trip").performClick()
        rule.onNodeWithTag("bill-tags-manage").performClick()
        waitTag("bill-tag-line-$trip")
        rule.onNodeWithTag("bill-tag-line-$trip").performClick()
        waitTag("bill-tag-editor")
        rule.onNodeWithTag("bill-tag-delete").performClick()
        // No bill has it yet, so the dialog says nothing is lost.
        rule.onNodeWithText("没有账单使用此标签。").assertExists()
        rule.onNodeWithTag("bill-tag-delete-confirm").performClick()
        gone("bill-tag-line-$trip")
        androidx.test.espresso.Espresso.pressBack()
        waitTag("bill-editor")
        rule.onNodeWithText("合成备注").assertExists()
        rule.onNodeWithTag("bill-selected-tag-$trip").assertDoesNotExist()
        keypad()
        waitTag("bill-confirm")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { tagsOf("合成备注").size == 1 }
        assertEquals(listOf(emptyList<Long>()), tagsOf("合成备注"))
    }

    /** Settings counts the tags; a tag made there can be merged into another, moving its bills along. */
    @Test fun tags_are_made_and_merged_from_settings() {
        val trip = newTag("合成出差")
        val travel = newTag("合成旅行", "green")
        runBlocking {
            val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                graph.clock.millis() - 60_000, 900, "CNY", 0, cashId, 900, categoryId = food, note = "合成车票",
                tagIds = listOf(trip))))
        }
        rule.onNodeWithTag("nav-settings").performClick()
        waitTag("settings-bill-tags")
        rule.onNodeWithTag("settings-bill-tags").assert(hasText("2 个标签", substring = true)).performScrollTo().performClick()
        waitTag("bill-tags-list")
        rule.onNodeWithTag("bill-add-tag").performClick()
        waitTag("bill-tag-editor")
        input("bill-tag-name", "合成,无效")
        rule.onNodeWithTag("bill-tag-save").performClick()
        rule.onNodeWithText("不能包含", substring = true).assertExists()
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("bill-tag-name"))).performTextReplacement("合成会议")
        rule.onNodeWithTag("bill-tag-save").performClick()
        gone("bill-tag-editor")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("#合成会议").fetchSemanticsNodes().isNotEmpty() }

        // A tag with bills opens its page from here.
        rule.onNodeWithTag("bill-tag-line-$trip").performClick()
        waitTag("bill-tag-editor")
        rule.onNodeWithTag("bill-tag-view").performClick()
        waitTag("bill-tag-stats")
        rule.waitUntil(8_000) { shown("合成车票") }
        androidx.test.espresso.Espresso.pressBack()
        waitTag("bill-tags-list")

        rule.onNodeWithTag("bill-tag-line-$trip").performClick()
        waitTag("bill-tag-editor")
        rule.onNodeWithTag("bill-tag-merge").performClick()
        waitTag("bill-tag-merge-dialog")
        rule.onNodeWithTag("bill-tag-merge-into-$travel").performClick()
        rule.onNodeWithTag("bill-tag-merge-summary").assert(hasText("合成旅行", substring = true))
        rule.onNodeWithTag("bill-tag-merge-confirm").performClick()
        gone("bill-tag-line-$trip")
        assertEquals(listOf(listOf(travel)), tagsOf("合成车票"))
    }

    /** The chosen tags come back with the rest of the form after the app was ended in the background. */
    @Test fun chosen_tags_come_back_after_the_app_was_ended() {
        val trip = newTag("合成出差")
        val saved = SavedStateHandle()
        fun editor() = rule.runOnUiThread {
            BillEditorViewModel(null, null, BillTab.EXPENSE, graph.bills!!, graph.commands, graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, saved)
        }
        val vm = editor()
        rule.waitUntil(8_000) { vm.state.value.loaded && vm.state.value.tags.isNotEmpty() }
        rule.runOnUiThread { vm.toggleTag(trip) }
        rule.waitUntil(8_000) { vm.state.value.form.tagIds == listOf(trip) }
        val again = editor()
        rule.waitUntil(8_000) { again.state.value.loaded && again.state.value.tags.isNotEmpty() }
        assertEquals(listOf(trip), again.state.value.selectedTags.map { it.id })
    }

    private fun record(note: String, tags: List<Long>) = runBlocking {
        val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
        graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
            graph.clock.millis() - 60_000, 1_500, "CNY", 0, cashId, 1_500, categoryId = food, note = note, tagIds = tags))).id
    }

    private fun shown(note: String) = rule.onAllNodesWithText(note).fetchSemanticsNodes().isNotEmpty()

    /**
     * A row shows its tags after the note and reads them out after the rest; a row without tags is as before. The tag
     * filter keeps bills with any tag picked, or those without; a search finds a tag's name; the detail lists them.
     */
    @Test fun tags_show_on_rows_and_the_detail_and_narrow_the_list() {
        val trip = newTag("合成出差")
        val client = newTag("合成客户", "green")
        val tagged = record("合成高铁", listOf(client, trip))
        val plain = record("合成早餐", emptyList())
        // A long note gives way to the tags until they have half the line; what does not fit is counted.
        val long = newTag("合成一个名字很长的标签")
        record("合成一段很长很长的备注，用来查看截断", listOf(trip, client, long))
        waitTag("bill-row-$tagged")
        TestShots.capture(rule.onRoot(), "bill-tags", "rows")
        rule.onNodeWithTag("bill-row-$tagged").assert(hasText("标签：合成出差、合成客户"))
        rule.onNodeWithTag("bill-row-$plain").assert(!hasText("标签：", substring = true))
        // The pill may be laid out twice on a narrow screen, whole and cut short, so at least one is enough.
        assertTrue(rule.onAllNodes(hasText("#合成出差") and hasAnyAncestor(hasTestTag("bill-row-title-$tagged")),
            useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag("bills-filter-tags").performClick()
        waitTag("bills-tag-sheet")
        rule.onNodeWithTag("bills-tag-$client").performClick()
        androidx.test.espresso.Espresso.pressBack()
        gone("bills-tag-sheet")
        rule.waitUntil(8_000) { shown("合成高铁") && !shown("合成早餐") }
        rule.onNodeWithTag("bills-filter-tags").assertTextContains("#合成客户", substring = true)
        rule.onNodeWithTag("bills-filter-tags").performClick()
        waitTag("bills-tag-sheet")
        rule.onNodeWithTag("bills-tag-untagged").performClick()
        androidx.test.espresso.Espresso.pressBack()
        gone("bills-tag-sheet")
        rule.waitUntil(8_000) { !shown("合成高铁") && shown("合成早餐") }
        rule.onNodeWithTag("bills-filter-clear").performClick()
        rule.waitUntil(8_000) { shown("合成高铁") && shown("合成早餐") }

        rule.onNodeWithTag("bills-search-toggle").performClick()
        waitTag("bills-search")
        input("bills-search", "合成客")
        rule.waitUntil(8_000) { shown("合成高铁") && !shown("合成早餐") }
        rule.onNodeWithTag("bills-search-toggle").performClick()

        rule.onNodeWithTag("bill-row-$tagged").performClick()
        waitTag("bill-detail-tags")
        rule.onNodeWithTag("bill-detail-tag-$trip").assertExists()
        rule.onNodeWithTag("bill-detail-tag-$client").assertExists()
        TestShots.capture(rule.onRoot(), "bill-tags", "detail")
        // A tag here opens its page, over everything.
        rule.onNodeWithTag("bill-detail-tag-$trip").performClick()
        waitTag("bill-tag-stats")
        rule.onNodeWithTag("bill-tag-stats-name").assertTextEquals("#合成出差")
        rule.onNodeWithTag("ledger-month").assertDoesNotExist()
        TestShots.capture(rule.onRoot(), "bill-tags", "tag-page")
    }
}
