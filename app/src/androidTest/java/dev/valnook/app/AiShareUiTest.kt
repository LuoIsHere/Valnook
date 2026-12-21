package dev.valnook.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.quick.QuickEntryPreferences
import dev.valnook.app.quick.RestrictedEntryActivity
import dev.valnook.app.share.ShareActivity
import dev.valnook.app.share.EntryRoot
import dev.valnook.app.share.EntryStart
import dev.valnook.app.share.SharedContent
import dev.valnook.app.share.SharedScreenshots
import dev.valnook.core.designsystem.R as DesignR
import dev.valnook.data.ai.AiHttpResponse
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.ai.*
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.feature.settings.QuickLaunchTarget
import dev.valnook.feature.ai.AiChatViewModel
import dev.valnook.feature.ai.AiDraftSaver
import dev.valnook.feature.ai.AiNotices
import dev.valnook.feature.ai.R as AiR
import kotlinx.coroutines.flow.first
import dev.valnook.feature.bills.BillPrefill
import dev.valnook.feature.bills.plainAmount
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlin.math.abs

/**
 * Sharing text and pictures into Valnook, with AI and without, and the same pages asked for while the app is locked;
 * synthetic data, a scripted service.
 */
@HiltAndroidTest
class AiShareUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createEmptyComposeRule()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var db: ValnookDatabase
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val graph get() = sessions.session.value.graph
    private var cashId = 0L
    private var scenario: ActivityScenario<ShareActivity>? = null
    private var host: ActivityScenario<ComponentActivity>? = null
    private val stores = mutableListOf<ViewModelStore>()
    private var keyboard: ScreenKeyboard? = null

    @Before fun seed() {
        hilt.inject()
        ScriptedAiTransport.reset()
        AiNotices.clear(context)
        runBlocking {
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成银行", "",
                listOf(CashBalanceChange("CNY", 100_000, null, name = "合成储蓄卡")))).id
            cashId = db.cash().accountIds(account).single()
            // Set up as after onboarding: a bill on no account is in the base currency.
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveFinancialSettings(settings.revision,
                dev.valnook.domain.model.Currency.of("CNY"), emptyList()))
        }
    }

    @After fun clean() {
        // The shared pictures sit in the camera folder the bill form also uses; none is left for later tests.
        shared.forEach { it.delete() }
        library.forEach { context.contentResolver.delete(it, null, null) }
        QuickEntryPreferences.of(context).setTrashOriginals(false)
        keyboard?.restore()
        scenario?.close()
        host?.close()
        stores.forEach { it.clear() }
        runBlocking { sessions.exitDemo() }
        ScriptedAiTransport.reset()
    }

    private fun enableAi(pictures: Boolean) = runBlocking {
        val ai = graph.ai!!
        ai.saveConnection(AiConnection(null, "https://ai.example.test", "synthetic-model"), "synthetic-key")
        val fingerprint = ai.observeSettings().first().connection.fingerprint
        TestGraphs.real.aiChecks.save(AiCheckReport(fingerprint, 0, buildMap {
            put(AiCheckItem.CONNECT, AiCheck(AiCheckState.PASSED)); put(AiCheckItem.TOOLS, AiCheck(AiCheckState.PASSED))
            if (pictures) put(AiCheckItem.IMAGE, AiCheck(AiCheckState.PASSED))
        }))
        ai.setEnabled(true)
        ai.saveFeatures(billChat = true, shareText = true, shareImage = pictures, thinking = false, chat = false, sendHabits = false)
    }

    private fun category(key: String) = db.openHelper.readableDatabase
        .query("SELECT id FROM bill_categories WHERE builtin_key=?", arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }

    private fun waitTag(tag: String, timeout: Long = 8_000) =
        rule.waitUntil(timeout) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun closed() = scenario!!.state == Lifecycle.State.DESTROYED

    private fun share(text: String? = null, pictures: List<android.net.Uri> = emptyList()) {
        val intent = Intent(context, ShareActivity::class.java).apply {
            when {
                pictures.size > 1 -> { action = Intent.ACTION_SEND_MULTIPLE; type = "image/png"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(pictures)) }
                pictures.size == 1 -> { action = Intent.ACTION_SEND; type = "image/png"; putExtra(Intent.EXTRA_STREAM, pictures.single()) }
                else -> { action = Intent.ACTION_SEND; type = "text/plain" }
            }
            text?.let { putExtra(Intent.EXTRA_TEXT, it) }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        scenario = ActivityScenario.launch(intent)
    }

    private val shared = mutableListOf<File>()
    private val library = mutableListOf<android.net.Uri>()

    /** A small synthetic picture, shared through the app's own file provider as another app's would be. */
    private fun picture(color: Int, name: String = "share"): android.net.Uri {
        val dir = File(context.cacheDir, "bill_camera").apply { mkdirs() }
        val file = File(dir, "$name-${UUID.randomUUID()}.png").also { shared += it }
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return FileProvider.getUriForFile(context, "${context.packageName}.billcamera", file)
    }

    private fun drafts(vararg bills: String) {
        val arguments = """{"message":"识别到一笔","bills":[${bills.joinToString(",")}]}"""
        ScriptedAiTransport.reply {
            AiHttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"s1",
                "type":"function","function":{"name":"create_bill_drafts","arguments":${JsonPrimitive(arguments)}}}]}}],
                "usage":{"prompt_tokens":800,"completion_tokens":40,"total_tokens":840}}""")
        }
    }

    private fun tagStarting(prefix: String) = SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun answer(words: String) = ScriptedAiTransport.reply {
        AiHttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":"$words"}}],
            "usage":{"prompt_tokens":300,"completion_tokens":10,"total_tokens":310}}""")
    }

    /** A conversation from just now with a draft still waiting: one a share would go on with. */
    private fun earlierConversation(): Long {
        drafts("""{"type":"EXPENSE","amount":"10","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成早餐"}""")
        return runBlocking { graph.assistant!!.send(null, "合成早餐 10 元", emptyList()) }
    }

    /**
     * The share page as it opens while the main screen would be locked. Telling that needs a screen lock on the
     * device, so here the page is given the answer.
     */
    private fun shareWhileLocked(text: String) {
        host = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { EntryRoot(sessions, EntryStart.Shared(SharedContent(text, emptyList())), restricted = true) {} }
        }
    }

    /** How the page asked for last ended: true once saved, false on back; null while open. */
    private var pageClosed: Boolean? = null

    /** A page asked for while the main screen would be locked, as a launcher shortcut opens it then. */
    private fun pageWhileLocked(target: QuickLaunchTarget) {
        host = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { EntryRoot(sessions, EntryStart.Page(target), restricted = true) { saved -> pageClosed = saved } }
        }
    }

    private fun sendTyped(text: String) {
        rule.onNode(hasSetTextAction() and hasTestTag("ai-chat-input")).performTextInput(text)
        rule.onNodeWithTag("ai-chat-send").performClick()
    }

    private fun toolNames(request: JsonObject) = request["tools"]?.jsonArray.orEmpty()
        .map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }

    /** Whether the request offers bill queries: their tools, and their rules in the system message. */
    private fun offersQueries(request: JsonObject): Boolean {
        val rules = request["messages"]!!.jsonArray.first().jsonObject["content"]!!.jsonPrimitive.content
            .contains("call query_summary or query_bills")
        assertEquals(rules, "query_summary" in toolNames(request))
        return rules
    }

    private fun conversations() = runBlocking { graph.assistant!!.observeConversations().first() }

    private val accountRow = SemanticsMatcher("a sub-account in the picker") {
        it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.matches(Regex("bill-account-\\d+")) == true
    }

    /** What the open account picker shows that looks like an amount, once it lists its sub-accounts. */
    private fun pickerAmounts(): List<String> {
        waitTag("bill-account-picker")
        rule.waitUntil(8_000) { rule.onAllNodes(accountRow).fetchSemanticsNodes().isNotEmpty() }
        return rule.onAllNodes(accountRow).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty() }
            .map { it.text }.filter { Regex("\\d\\.\\d\\d").containsMatchIn(it) }
    }

    @Test fun a_share_while_locked_shows_no_balance_on_the_bill_page() {
        shareWhileLocked("合成停车费 15")
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-account").performClick()
        assertEquals(emptyList<String>(), pickerAmounts())
        // Each sub-account still says its currency.
        rule.onNodeWithTag("bill-account-$cashId").assert(hasText("CNY"))
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        // A transfer's sides too.
        rule.onNodeWithTag("bill-tab-TRANSFER").performClick()
        rule.onNodeWithTag("bill-transfer-from").performClick()
        assertEquals(emptyList<String>(), pickerAmounts())
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        rule.onNodeWithTag("bill-transfer-from-balance", useUnmergedTree = true).assertTextEquals("CNY")
    }

    @Test fun in_demo_a_share_while_locked_shows_no_balance_either() {
        runBlocking { sessions.enterDemo() }
        shareWhileLocked("合成停车费 15")
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-account").performClick()
        assertEquals(emptyList<String>(), pickerAmounts())
    }

    @Test fun a_draft_opened_from_a_share_while_locked_shows_no_balance() {
        enableAi(pictures = false)
        drafts("""{"type":"EXPENSE","amount":"25","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成午餐"}""")
        shareWhileLocked("合成午餐 25 元")
        waitTag("ai-draft-d1-pending")
        rule.onNodeWithTag("ai-draft-d1-edit").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-account").performClick()
        assertEquals(emptyList<String>(), pickerAmounts())
    }

    @Test fun a_share_while_locked_starts_its_own_conversation_and_looks_nothing_up() {
        enableAi(pictures = false)
        runBlocking { graph.ai!!.saveQuery(true) }
        earlierConversation()
        drafts("""{"type":"EXPENSE","amount":"25","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成午餐"}""")
        shareWhileLocked("合成午餐 25 元")
        waitTag("ai-draft-d1-pending")
        // The earlier conversation, minutes old and with a draft waiting, is neither gone on with nor pointed to.
        assertEquals(2, conversations().size)
        assertFalse(ScriptedAiTransport.requests.last()!!["messages"].toString().contains("合成早餐"))
        rule.onAllNodesWithText("合成早餐", substring = true).assertCountEquals(0)
        rule.onNodeWithTag("ai-chat-pending-elsewhere").assertDoesNotExist()
        // A question typed afterwards gets no bill queries either, though the setting is on.
        answer("合成回答：这里不能查账。")
        sendTyped("这个月花了多少")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成回答：这里不能查账。").fetchSemanticsNodes().isNotEmpty() }
        val followUp = ScriptedAiTransport.requests.last()!!
        assertEquals(3, ScriptedAiTransport.requests.size)
        assertFalse(offersQueries(followUp))
        assertFalse(followUp["messages"].toString().contains("合成早餐"))
    }

    @Test fun a_new_bill_asked_for_while_locked_shows_names_and_used_notes_but_no_balance() {
        val tag = runBlocking {
            val at = java.time.LocalDate.now().atTime(9, 0).atZone(graph.clock.zone).toInstant().toEpochMilli()
            graph.commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE, at, 1_200,
                "CNY", 0, cashId, 1_200, categoryId = category("transport"), note = "合成停车费")))
            graph.commands.execute(dev.valnook.domain.repository.SaveBillTag(UUID.randomUUID().toString(), null, null,
                "合成出行", "blue")).id
        }
        pageWhileLocked(QuickLaunchTarget.MANUAL)
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-account").performClick()
        assertEquals(emptyList<String>(), pickerAmounts())
        rule.onNodeWithTag("bill-account-$cashId").assert(hasText("合成储蓄卡", substring = true))
        rule.onNodeWithTag("bill-account-$cashId").performClick()
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        // The notes used before in that category are still offered.
        waitTag("bill-recent-note")
        rule.onNode(hasTestTag("bill-recent-note") and hasText("合成停车费")).performClick()
        // Tags can be chosen here too, but neither the categories nor the tags page can be opened from this entry.
        rule.onNodeWithTag("bill-manage-categories").assertDoesNotExist()
        rule.onNodeWithTag("bill-tags-open").performClick()
        waitTag("bill-tag-sheet")
        rule.onNodeWithTag("bill-tags-manage").assertDoesNotExist()
        rule.onNodeWithTag("bill-tag-chip-$tag").performClick()
        rule.onNodeWithTag("bill-tag-sheet-done").performClick()
        waitTag("bill-selected-tag-$tag")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { pageClosed == true }
        val saved = runBlocking { graph.bills!!.observeSearch("合成停车费").first() }
        assertEquals(listOf(1_200L, 1_500L), saved.map { it.amountMinor }.sorted())
        assertEquals(listOf(emptyList(), listOf(tag)), saved.sortedBy { it.amountMinor }.map { it.tagIds })
        assertTrue(ScriptedAiTransport.requests.isEmpty())
    }

    @Test fun the_ai_chat_asked_for_while_locked_starts_its_own_conversation_and_looks_nothing_up() {
        enableAi(pictures = false)
        runBlocking { graph.ai!!.saveQuery(true) }
        earlierConversation()
        pageWhileLocked(QuickLaunchTarget.AI)
        waitTag("ai-chat-input")
        // Nothing is sent until the user writes, and the earlier conversation is not shown.
        assertEquals(1, ScriptedAiTransport.requests.size)
        rule.onAllNodesWithText("合成早餐", substring = true).assertCountEquals(0)
        answer("合成回答：这里不能查账。")
        sendTyped("这个月花了多少")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成回答：这里不能查账。").fetchSemanticsNodes().isNotEmpty() }
        val question = ScriptedAiTransport.requests.last()!!
        assertFalse(offersQueries(question))
        assertFalse(question["messages"].toString().contains("合成早餐"))
        assertEquals(2, conversations().size)
    }

    @Test fun the_ai_chat_asked_for_while_it_cannot_be_used_opens_the_bill_page_saying_why() {
        pageWhileLocked(QuickLaunchTarget.AI)
        waitTag("ai-shortcut-notice")
        rule.onNodeWithTag("ai-shortcut-notice-ok").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("ai-shortcut-notice").assertDoesNotExist()
        // Back ends the page without saving.
        host!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(8_000) { pageClosed == false }
    }

    @Test fun a_share_while_unlocked_goes_on_with_the_recent_conversation_and_may_look_up() {
        enableAi(pictures = false)
        runBlocking { graph.ai!!.saveQuery(true) }
        earlierConversation()
        drafts("""{"type":"EXPENSE","amount":"25","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成午餐"}""")
        share("合成午餐 25 元")
        rule.waitUntil(8_000) { conversations().singleOrNull()?.pending == 2 }
        assertTrue(ScriptedAiTransport.requests.last()!!["messages"].toString().contains("合成早餐"))
        rule.onNode(hasText("合成早餐 10 元") and hasAnyAncestor(tagStarting("ai-chat-user-"))).assertExists()
        answer("合成回答")
        sendTyped("这个月花了多少")
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成回答").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(offersQueries(ScriptedAiTransport.requests.last()!!))
    }

    @Test fun while_locked_the_chat_neither_lists_nor_opens_another_conversation() {
        enableAi(pictures = false)
        val earlier = earlierConversation()
        val bills = graph.bills!!
        val saver = AiDraftSaver(bills, graph.commands, graph.settings.observeSettings(), graph.overview.observeFxContext(),
            graph.clock, graph.billImages, BillPrefill)
        fun chat(restricted: Boolean) = ViewModelProvider(ViewModelStore().also { stores += it }, viewModelFactory { initializer {
            AiChatViewModel(graph.assistant!!, graph.ai!!, bills, saver, graph.billImages, SavedStateHandle(), restricted, graph.clock)
        } })[AiChatViewModel::class.java]
        fun loaded(chat: AiChatViewModel) = runBlocking { withTimeout(8_000) { chat.state.first { it.loaded } } }

        val open = loaded(chat(restricted = false))
        assertEquals(earlier, open.conversationId)
        assertEquals(listOf(1), open.conversations.map { it.pending })

        val locked = chat(restricted = true)
        loaded(locked).let { assertNull(it.conversationId); assertTrue(it.conversations.isEmpty()) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { locked.openConversation(earlier) }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertNull(locked.state.value.conversationId)
        assertTrue(locked.state.value.messages.isEmpty())
    }

    @Test fun shared_text_is_sent_in_the_chat_and_back_returns_to_the_sharing_app() {
        enableAi(pictures = false)
        drafts("""{"type":"EXPENSE","amount":"38.5","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成外卖"}""")
        share("合成外卖 实付 38.50 元")
        // The chat, with the share as the user's own message, marked as shared, and the reply under it.
        waitTag("ai-chat")
        waitTag("ai-draft-d1-pending")
        // (The same words are also the conversation's title in the bar.)
        rule.onNode(hasText("合成外卖 实付 38.50 元") and hasAnyAncestor(tagStarting("ai-chat-user-"))).assertExists()
        rule.onAllNodes(tagStarting("ai-chat-shared-")).assertCountEquals(1)
        // The currency read off the share is shown by name and code, and not flagged.
        rule.onNodeWithTag("ai-draft-details").assertTextContains("人民币 CNY", substring = true)
        rule.onNodeWithTag("ai-draft-flag-currency").assertDoesNotExist()
        val request = ScriptedAiTransport.requests.single()!!
        assertEquals("create_bill_drafts", request["tool_choice"]!!.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(request["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonPrimitive.content.endsWith("合成外卖 实付 38.50 元"))
        rule.onNodeWithTag("ai-draft-d1-confirm").performClick()
        waitTag("ai-draft-d1-confirmed")
        assertEquals(100_000L - 3_850L, runBlocking { db.cash().cashAccount(cashId)!!.balance_minor })
        // It joined a conversation, which the app's chat page shows too; its tokens count.
        runBlocking {
            assertEquals(1, graph.assistant!!.observeConversations().first().size)
            assertEquals(840L, graph.assistant!!.observeUsage().first().tokens)
        }
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(8_000) { closed() }
    }

    /** The input bar sits on the navigation bar, then on the keyboard: never under it, nor floating above it. */
    @Test fun the_chat_input_bar_sits_on_the_navigation_bar_and_then_on_the_keyboard() {
        enableAi(pictures = false)
        drafts("""{"type":"EXPENSE","amount":"12","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成午餐"}""")
        share("合成午餐 12 元")
        waitTag("ai-draft-d1-pending")
        lateinit var window: View
        scenario!!.onActivity { window = it.window.decorView }
        val screen = ScreenKeyboard { window }.also { keyboard = it; it.prepare() }
        val bar = rule.onNodeWithTag("ai-chat-input-bar")
        val navigationBar = screen.navigationBar()
        assertTrue("the navigation bar has no height", navigationBar > 0)
        val closed = bar.fetchSemanticsNode().let { it.positionOnScreen.y + it.size.height }
        assertTrue("closed bottom=$closed windowBottom=${screen.windowBottom()} navigationBar=$navigationBar",
            abs(closed - (screen.windowBottom() - navigationBar)) <= 1f)
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("ai-chat-input-bar"))).performClick()
        screen.show(rule)
        screen.assertOn(rule, "share-chat-input-bar", bar)
    }

    @Test fun with_ai_off_the_bill_page_opens_with_the_text_in_the_note() {
        share("合成停车费 15")
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-note").assertTextContains("合成停车费 15")
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { closed() }
        assertTrue(ScriptedAiTransport.requests.isEmpty())
        val bill = runBlocking { graph.bills!!.observeSearch("合成停车费").first().single() }
        assertEquals(1_500L, bill.amountMinor)
    }

    // The page is made again by a rotation, a changed language or theme, or a return after the process ended.

    /** Settled first: a field torn down before it shows text set by the test writes its earlier text back. */
    private fun remake(page: ActivityScenario<*>) {
        rule.waitForIdle()
        page.recreate()
    }

    @Test fun a_shared_bill_page_made_again_keeps_what_was_entered() {
        share("合成停车费 15")
        waitTag("bill-editor")
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        rule.onNodeWithTag("bill-note").performTextReplacement("合成停车费 改过")
        remake(scenario!!)
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-note").assertTextContains("合成停车费 改过")
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { closed() }
        val bill = runBlocking { graph.bills!!.observeSearch("合成停车费").first().single() }
        assertEquals(1_500L to "合成停车费 改过", bill.amountMinor to bill.note)
    }

    @Test fun shared_pictures_are_on_the_bill_once_after_the_page_is_made_again() {
        share(pictures = listOf(picture(Color.RED), picture(Color.BLUE)))
        waitTag("bill-editor-image-1")
        rule.onNodeWithTag("bill-note").performTextReplacement("合成小票")
        rule.onNodeWithTag("bill-editor-image-remove-1").performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithTag("bill-editor-image-1").fetchSemanticsNodes().isEmpty() }
        remake(scenario!!)
        waitTag("bill-editor-image-0")
        // The picture taken off stays off: the share is not read a second time.
        rule.onNodeWithTag("bill-note").assertTextContains("合成小票")
        rule.onNodeWithTag("bill-editor-image-1").assertDoesNotExist()
    }

    @Test fun a_draft_open_in_the_bill_page_stays_open_when_the_page_is_made_again() {
        enableAi(pictures = false)
        drafts("""{"type":"EXPENSE","amount":"25","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成午餐"}""")
        share("合成午餐 25 元")
        waitTag("ai-draft-d1-pending")
        rule.onNodeWithTag("ai-draft-d1-edit").performClick()
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-note").performTextReplacement("合成午餐 改过")
        remake(scenario!!)
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-note").assertTextContains("合成午餐 改过")
        rule.onNodeWithTag("bill-confirm").performClick()
        // Saved under the draft's own operation, so its card knows; the share was not sent again.
        waitTag("ai-draft-d1-confirmed")
        assertEquals(1, ScriptedAiTransport.requests.size)
        val bill = runBlocking { graph.bills!!.observeSearch("合成午餐").first().single() }
        assertEquals(2_500L to "合成午餐 改过", bill.amountMinor to bill.note)
    }

    @Test fun a_bill_page_asked_for_while_locked_keeps_what_was_entered_when_made_again() {
        ActivityScenario.launch<RestrictedEntryActivity>(RestrictedEntryActivity.intent(context, QuickLaunchTarget.MANUAL)).use { page ->
            waitTag("bill-editor")
            rule.onNodeWithTag("bill-note").performTextReplacement("合成停车费")
            remake(page)
            waitTag("bill-editor")
            rule.onNodeWithTag("bill-note").assertTextContains("合成停车费")
        }
    }

    // The screenshot a share came with, once its bill is saved.

    /** A synthetic picture in the phone's media library, as a screenshot in [folder]; the test app put it there itself. */
    private fun libraryPicture(folder: String, color: Int = Color.RED): android.net.Uri {
        val uri = context.contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "valnook-test-${UUID.randomUUID()}.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            })!!.also { library += it }
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        context.contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return uri
    }

    private fun trashed(uri: android.net.Uri): Boolean = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_TRASHED),
        Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }, null)!!
        .use { assertTrue(it.moveToFirst()); it.getInt(0) == 1 }

    private fun saveSharedBill() {
        waitTag("bill-editor-image-0")
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { closed() }
    }

    @Test fun a_shared_screenshot_goes_to_the_trash_once_its_bill_is_saved() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        val shot = libraryPicture("Pictures/Screenshots/")
        share(pictures = listOf(shot))
        waitTag("bill-editor-image-0")
        assertFalse(trashed(shot))
        // Made again, the page still knows what it read.
        remake(scenario!!)
        saveSharedBill()
        assertTrue(trashed(shot))
    }

    @Test fun a_shared_screenshot_stays_when_no_bill_is_saved() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        val shot = libraryPicture("Pictures/Screenshots/")
        share(pictures = listOf(shot))
        waitTag("bill-editor-image-0")
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(8_000) { closed() }
        assertFalse(trashed(shot))
    }

    @Test fun with_the_switch_off_a_shared_screenshot_stays() {
        val shot = libraryPicture("Pictures/Screenshots/")
        share(pictures = listOf(shot))
        saveSharedBill()
        assertFalse(trashed(shot))
    }

    @Test fun only_pictures_from_the_screenshots_folder_go_to_the_trash() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        val photo = libraryPicture("Pictures/ValnookTest/")
        val shot = libraryPicture("DCIM/screenshots/", Color.BLUE)
        share(pictures = listOf(photo, shot, picture(Color.GREEN)))
        waitTag("bill-editor-image-2")
        saveSharedBill()
        assertTrue(trashed(shot))
        assertFalse(trashed(photo))
    }

    @Test fun a_copy_of_a_screenshot_is_told_from_other_pictures() {
        val screenshots = SharedScreenshots(context.contentResolver)
        val copy = picture(Color.RED, "Screenshot_20260101_120000")
        assertEquals(SharedScreenshots.Outcome(SharedScreenshots.Result.COPY, null), screenshots.trash(listOf(copy, picture(Color.BLUE))))
        assertEquals(SharedScreenshots.Outcome(SharedScreenshots.Result.NOTHING, null), screenshots.trash(listOf(picture(Color.BLUE))))
        val shot = libraryPicture("Pictures/Screenshots/")
        assertEquals(SharedScreenshots.Outcome(SharedScreenshots.Result.MOVED, null), screenshots.trash(listOf(copy, shot)))
        assertTrue(trashed(shot))
    }

    @Test fun a_screenshot_gone_before_the_bill_is_saved_changes_nothing_else() {
        val screenshots = SharedScreenshots(context.contentResolver)
        val nothing = SharedScreenshots.Outcome(SharedScreenshots.Result.NOTHING, null)
        val (binned, deleted, other) = List(3) { libraryPicture("Pictures/Screenshots/") }
        context.contentResolver.update(binned, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null)
        context.contentResolver.delete(deleted, null, null)
        library -= deleted
        assertEquals(nothing, screenshots.trash(listOf(binned, deleted)))
        assertTrue(trashed(binned))
        assertFalse(trashed(other))
    }

    @Test fun in_demo_a_shared_screenshot_stays() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        runBlocking { sessions.enterDemo() }
        val shot = libraryPicture("Pictures/Screenshots/")
        share(pictures = listOf(shot))
        saveSharedBill()
        assertFalse(trashed(shot))
    }

    @Test fun a_screenshot_read_by_the_ai_goes_once_its_first_card_is_saved() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        enableAi(pictures = true)
        AiNotices.markPicturesSeen(context)
        val shot = libraryPicture("Pictures/Screenshots/")
        // A picture with two bills: whichever card is saved first counts, also the one the picture is not kept with.
        drafts("""{"type":"EXPENSE","amount":"20","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成小票一"}""",
            """{"type":"EXPENSE","amount":"30","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成小票二"}""")
        share(pictures = listOf(shot))
        waitTag("ai-draft-d2-pending")
        assertFalse(trashed(shot))
        rule.onNodeWithTag("ai-draft-d2-confirm").performScrollTo().performClick()
        waitTag("ai-draft-d2-confirmed")
        rule.waitUntil(8_000) { trashed(shot) }
        // Only once: put back by the user, it stays there when the other card is saved.
        context.contentResolver.update(shot, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }, null, null)
        rule.onNodeWithTag("ai-draft-d1-confirm").performScrollTo().performClick()
        waitTag("ai-draft-d1-confirmed")
        rule.waitForIdle()
        assertFalse(trashed(shot))
    }

    @Test fun a_screenshot_goes_when_its_bill_is_written_by_hand_after_the_ai_found_none() {
        QuickEntryPreferences.of(context).setTrashOriginals(true)
        enableAi(pictures = true)
        AiNotices.markPicturesSeen(context)
        val shot = libraryPicture("Pictures/Screenshots/")
        answer("合成回答：没有找到账单。")
        share(pictures = listOf(shot))
        rule.waitUntil(8_000) { rule.onAllNodes(tagStarting("ai-chat-manual-")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(tagStarting("ai-chat-manual-")).performClick()
        waitTag("bill-editor-image-0")
        assertFalse(trashed(shot))
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        waitTag("ai-chat")
        rule.waitUntil(8_000) { trashed(shot) }
    }

    /** The bill page's currency picker names the base currency set up before, not that none is set. */
    private fun assertPickerNamesTheBase() {
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-currency").performClick()
        waitTag("currency-list")
        rule.onNodeWithText(context.getString(DesignR.string.currency_rate_to, "CNY")).assertExists()
        rule.onNodeWithText(context.getString(DesignR.string.currency_rate_no_base)).assertDoesNotExist()
    }

    @Test fun a_shared_bill_page_names_the_base_currency_in_its_currency_picker() {
        share("合成停车费 15")
        assertPickerNamesTheBase()
    }

    @Test fun a_bill_page_asked_for_while_locked_names_the_base_currency_in_its_currency_picker() {
        pageWhileLocked(QuickLaunchTarget.MANUAL)
        assertPickerNamesTheBase()
    }

    @Test fun pictures_the_model_cannot_read_go_onto_the_bill() {
        enableAi(pictures = false)
        share(pictures = listOf(picture(Color.RED), picture(Color.BLUE)))
        waitTag("bill-editor")
        waitTag("bill-editor-image-1")
        assertTrue(ScriptedAiTransport.requests.isEmpty())
    }

    @Test fun shared_pictures_are_read_and_kept_with_the_bill() {
        enableAi(pictures = true)
        drafts("""{"type":"EXPENSE","amount":"20","category_id":${category("food")},"note":"合成小票"}""")
        share(pictures = listOf(picture(Color.GREEN)))
        // The first pictures to go to the model ask first, as in the chat.
        waitTag("ai-picture-notice")
        assertTrue(ScriptedAiTransport.requests.isEmpty())
        rule.onNodeWithTag("ai-picture-notice-ok").performClick()
        waitTag("ai-draft-d1-pending")
        assertTrue(AiNotices.picturesSeen(context))
        // Sent as a picture in the chat: the user's message carries it.
        rule.onAllNodes(tagStarting("ai-chat-shared-")).assertCountEquals(1)
        val parts = ScriptedAiTransport.requests.single()!!["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonArray
        assertEquals(listOf("text", "image_url"), parts.map { it.jsonObject["type"]!!.jsonPrimitive.content })
        rule.onNodeWithTag("ai-draft-d1-keep-images").assertIsOn()
        rule.onNodeWithTag("ai-draft-d1-keep-images-hint")
            .assertTextEquals(context.getString(AiR.string.ai_draft_keep_images_hint))
        // No currency read off the picture: the account's is used and the card says so.
        rule.onNodeWithTag("ai-draft-flag-currency").assertExists()
        rule.onNodeWithTag("ai-draft-d1-confirm").performClick()
        waitTag("ai-draft-d1-confirmed")
        val bill = runBlocking { graph.bills!!.observeSearch("合成小票").first().single() }
        assertEquals(1, runBlocking { graph.bills!!.observeImages(bill.id).first().size })
    }

    @Test fun declining_the_picture_notice_puts_the_pictures_on_a_bill() {
        enableAi(pictures = true)
        share(pictures = listOf(picture(Color.RED), picture(Color.BLUE)))
        waitTag("ai-picture-notice")
        rule.onNodeWithTag("ai-picture-notice-cancel").performClick()
        waitTag("bill-editor")
        waitTag("bill-editor-image-1")
        assertTrue(ScriptedAiTransport.requests.isEmpty())
        // It asks again next time.
        assertTrue(!AiNotices.picturesSeen(context))
    }

    @Test fun a_saved_card_is_changed_again_in_the_share_page() {
        val other = runBlocking {
            val account = graph.commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "合成钱包", "",
                listOf(CashBalanceChange("CNY", 50_000, null, name = "合成零钱")))).id
            db.cash().accountIds(account).single()
        }
        enableAi(pictures = false)
        drafts("""{"type":"EXPENSE","amount":"20","currency":"CNY","category_id":${category("food")},"account_id":$cashId,"note":"合成奶茶"}""")
        share("合成奶茶 20 元")
        waitTag("ai-draft-d1-pending")
        rule.onNodeWithTag("ai-draft-d1-confirm").performClick()
        waitTag("ai-draft-d1-confirmed")
        // The bill opens here to be changed, not in the app.
        rule.onNodeWithTag("ai-draft-d1-edit-bill").performClick()
        waitTag("bill-editor")
        rule.onNodeWithText(context.getString(R.string.title_edit_bill)).assertExists()
        rule.onNodeWithTag("bill-account").performClick()
        waitTag("bill-account-picker")
        // Not locked: the balances show as in the app.
        assertTrue(pickerAmounts().any { plainAmount(50_000, 2) in it })
        rule.onNodeWithTag("bill-account-$other").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        // Saved, the share goes back to the chat, and the card follows the bill.
        waitTag("ai-chat")
        rule.waitUntil(8_000) {
            rule.onAllNodes(hasTestTag("ai-draft-details") and hasText("合成钱包 · 合成零钱", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(100_000L, runBlocking { db.cash().cashAccount(cashId)!!.balance_minor })
        assertEquals(50_000L - 2_000, runBlocking { db.cash().cashAccount(other)!!.balance_minor })
        assertTrue(!closed())
    }

    @Test fun pictures_not_kept_show_the_conversation_copy_marked_as_not_saved() {
        enableAi(pictures = true)
        AiNotices.markPicturesSeen(context)
        drafts("""{"type":"EXPENSE","amount":"16","category_id":${category("food")},"note":"合成收据"}""")
        share(pictures = listOf(picture(Color.MAGENTA)))
        waitTag("ai-draft-d1-pending")
        rule.onNodeWithTag("ai-draft-d1-keep-images").assertIsOn().performClick()
        rule.waitUntil(8_000) {
            runCatching { rule.onNodeWithTag("ai-draft-d1-keep-images").assertIsOff() }.isSuccess
        }
        rule.onNodeWithTag("ai-draft-d1-confirm").performClick()
        waitTag("ai-draft-d1-confirmed")
        // Saved without it, the picture is gone from the device: the card shows the conversation's small copy instead.
        waitTag("ai-draft-d1-images-dropped")
        rule.onNodeWithTag("ai-draft-d1-images-dropped")
            .assertTextEquals(context.getString(AiR.string.ai_draft_images_dropped))
        rule.onAllNodesWithTag("ai-draft-picture-dropped", useUnmergedTree = true).assertCountEquals(1)
        rule.onAllNodesWithTag("bill-image-missing", useUnmergedTree = true).assertCountEquals(0)
        val bill = runBlocking { graph.bills!!.observeSearch("合成收据").first().single() }
        assertEquals(0, runBlocking { graph.bills!!.observeImages(bill.id).first().size })
        // Taken back, the card waits again but can no longer keep a picture that is gone.
        rule.onNodeWithTag("ai-draft-d1-undo").performClick()
        waitTag("ai-draft-d1-pending")
        waitTag("ai-draft-d1-images-dropped")
        rule.onAllNodesWithTag("ai-draft-picture-dropped", useUnmergedTree = true).assertCountEquals(1)
        rule.onNodeWithTag("ai-draft-d1-keep-images").assertIsNotEnabled().assertIsOff()
        // Nothing left to keep: no hint about keeping pictures either.
        rule.onAllNodesWithTag("ai-draft-d1-keep-images-hint").assertCountEquals(0)
        rule.onAllNodesWithTag("bill-image-missing", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun with_pictures_not_kept_by_default_a_new_card_starts_unticked() {
        enableAi(pictures = true)
        runBlocking { graph.ai!!.saveKeepImages(false) }
        AiNotices.markPicturesSeen(context)
        drafts("""{"type":"EXPENSE","amount":"9","category_id":${category("food")},"note":"合成小票"}""")
        share(pictures = listOf(picture(Color.CYAN)))
        waitTag("ai-draft-d1-pending")
        // Off by the setting, the card can still be ticked by hand.
        rule.onNodeWithTag("ai-draft-d1-keep-images").assertIsEnabled().assertIsOff()
        rule.onNodeWithTag("ai-draft-d1-confirm").performClick()
        waitTag("ai-draft-d1-confirmed")
        val bill = runBlocking { graph.bills!!.observeSearch("合成小票").first().single() }
        assertEquals(0, runBlocking { graph.bills!!.observeImages(bill.id).first().size })
    }
}
