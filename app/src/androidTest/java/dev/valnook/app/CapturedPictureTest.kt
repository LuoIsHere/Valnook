package dev.valnook.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.capture.CapturedPictures
import dev.valnook.app.capture.isBlack
import dev.valnook.app.capture.pictureOf
import dev.valnook.app.capture.withoutBars
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.share.ShareActivity
import dev.valnook.domain.ai.*
import dev.valnook.domain.model.Currency
import dev.valnook.domain.repository.SaveFinancialSettings
import dev.valnook.feature.ai.AiNotices
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import javax.inject.Inject

/** A picture taken of the screen: cutting it, telling a black one, and the bill page it opens; synthetic data. */
@HiltAndroidTest
class CapturedPictureTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createEmptyComposeRule()
    @Inject lateinit var sessions: AppSessionManager
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val graph get() = sessions.session.value.graph
    private val folder = File(context.cacheDir, "capture")
    private var scenario: ActivityScenario<ShareActivity>? = null

    @Before fun seed() {
        hilt.inject()
        folder.deleteRecursively()
        ScriptedAiTransport.reset()
        AiNotices.clear(context)
        runBlocking {
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(SaveFinancialSettings(settings.revision, Currency.of("CNY"), emptyList()))
        }
    }

    @After fun clean() {
        scenario?.close()
        folder.deleteRecursively()
        ScriptedAiTransport.reset()
    }

    private fun picture(color: Int = Color.GREEN) = Bitmap.createBitmap(90, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun waitTag(tag: String) = rule.waitUntil(8_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun closed() = scenario!!.state == Lifecycle.State.DESTROYED
    private fun open(name: String, change: Intent.() -> Unit = {}) {
        scenario = ActivityScenario.launch(ShareActivity.captured(context, name).apply(change))
    }

    private fun enableAi() = runBlocking {
        val ai = graph.ai!!
        ai.saveConnection(AiConnection(null, "https://ai.example.test", "synthetic-model"), "synthetic-key")
        val fingerprint = ai.observeSettings().first().connection.fingerprint
        val passed = AiCheck(AiCheckState.PASSED)
        TestGraphs.real.aiChecks.save(AiCheckReport(fingerprint, 0,
            mapOf(AiCheckItem.CONNECT to passed, AiCheckItem.TOOLS to passed, AiCheckItem.IMAGE to passed)))
        ai.setEnabled(true)
        ai.saveFeatures(billChat = true, shareText = true, shareImage = true, thinking = false, chat = false, sendHabits = false)
    }

    @Test fun the_bars_are_cut_off_and_a_screen_they_would_fill_is_kept_whole() {
        assertEquals(Rect(0, 60, 1080, 2300), withoutBars(1080, 2400, Insets.of(0, 60, 0, 100)))
        // On its side, with the navigation bar at the edge.
        assertEquals(Rect(0, 60, 2270, 1080), withoutBars(2400, 1080, Insets.of(0, 60, 130, 0)))
        assertEquals(Rect(0, 0, 100, 100), withoutBars(100, 100, Insets.of(0, 60, 0, 60)))
    }

    @Test fun only_a_picture_with_nothing_on_it_is_black() {
        assertTrue(isBlack(picture(Color.BLACK)))
        assertFalse(isBlack(picture(Color.WHITE)))
        // One line of small grey text on a black page.
        val page = Bitmap.createBitmap(1080, 2200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        Canvas(page).drawText("合成 12.00", 60f, 900f, Paint().apply { color = Color.rgb(70, 70, 70); textSize = 33f })
        assertFalse(isBlack(page))
    }

    @Test fun padded_rows_come_out_as_the_picture_they_hold() {
        // Two by two, red and blue over green and white, with a padding pixel after each row, left out after the last.
        fun rgba(r: Int, g: Int, b: Int) = listOf(r, g, b, 255)
        val padding = listOf(9, 9, 9, 9)
        val rows = rgba(255, 0, 0) + rgba(0, 0, 255) + padding + rgba(0, 255, 0) + rgba(255, 255, 255)
        for (bytes in listOf(rows, rows + padding)) {
            val picture = pictureOf(ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() }), 2, 2, 12)
            assertEquals(2 to 2, picture.width to picture.height)
            assertEquals(listOf(Color.RED, Color.BLUE, Color.GREEN, Color.WHITE),
                listOf(picture.getPixel(0, 0), picture.getPixel(1, 0), picture.getPixel(0, 1), picture.getPixel(1, 1)))
        }
    }

    @Test fun a_picture_is_found_by_the_name_it_was_stored_under_and_nothing_else() {
        val name = CapturedPictures.store(context, picture())
        assertTrue(CapturedPictures.file(context, name)!!.exists())
        listOf(null, "", "screen-1.png", "../bill_camera/$name", "$folder/$name", "$name/../$name", "$name\n").forEach {
            assertNull(it, CapturedPictures.file(context, it))
        }
    }

    @Test fun pictures_left_behind_go_once_they_are_old() {
        val old = CapturedPictures.file(context, CapturedPictures.store(context, picture()))!!
        assertTrue(old.setLastModified(1_000))
        val new = CapturedPictures.file(context, CapturedPictures.store(context, picture()))!!
        CapturedPictures.deleteBefore(context, 2_000)
        assertFalse(old.exists())
        assertTrue(new.exists())
    }

    @Test fun without_ai_the_picture_is_on_the_bill_and_its_file_goes_when_the_page_closes() {
        val name = CapturedPictures.store(context, picture())
        open(name)
        waitTag("bill-editor-image-0")
        rule.onNodeWithTag("bill-note").performTextReplacement("合成截图账单")
        rule.waitForIdle()
        // Made again after the system cleared the cache: what was entered stays.
        CapturedPictures.file(context, name)!!.delete()
        scenario!!.recreate()
        waitTag("bill-editor-image-0")
        rule.onNodeWithTag("bill-note").assertTextContains("合成截图账单")
        listOf("D1", "D5").forEach { rule.onNodeWithTag("bill-key-$it").performClick() }
        rule.onNodeWithTag("bill-category-transport").performClick()
        rule.onNodeWithTag("bill-confirm").performClick()
        rule.waitUntil(8_000) { closed() }
        assertTrue(ScriptedAiTransport.requests.isEmpty())
        val bill = runBlocking { graph.bills!!.observeSearch("合成截图账单").first().single() }
        assertEquals(1, runBlocking { graph.bills!!.observeImages(bill.id).first().size })
    }

    @Test fun with_ai_the_picture_is_sent_in_the_chat_and_its_file_goes_when_the_page_closes() {
        enableAi()
        AiNotices.markPicturesSeen(context)
        ScriptedAiTransport.reply {
            dev.valnook.data.ai.AiHttpResponse(200, """{"choices":[{"message":{"role":"assistant","content":"合成回答"}}],
                "usage":{"prompt_tokens":300,"completion_tokens":10,"total_tokens":310}}""")
        }
        val name = CapturedPictures.store(context, picture())
        open(name)
        rule.waitUntil(8_000) { rule.onAllNodesWithText("合成回答").fetchSemanticsNodes().isNotEmpty() }
        val parts = ScriptedAiTransport.requests.single()!!["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonArray
        assertTrue("image_url" in parts.map { it.jsonObject["type"]!!.jsonPrimitive.content })
        assertTrue(CapturedPictures.file(context, name)!!.exists())
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(8_000) { closed() }
        assertFalse(CapturedPictures.file(context, name)!!.exists())
    }

    @Test fun a_made_up_name_is_not_read_and_the_share_goes_on_as_it_came() {
        val name = CapturedPictures.store(context, picture())
        open("$folder/$name") {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "合成停车费 15")
        }
        waitTag("bill-editor")
        rule.onNodeWithTag("bill-note").assertTextContains("合成停车费 15")
        rule.onNodeWithTag("bill-editor-image-0").assertDoesNotExist()
        assertTrue(CapturedPictures.file(context, name)!!.exists())
    }
}
