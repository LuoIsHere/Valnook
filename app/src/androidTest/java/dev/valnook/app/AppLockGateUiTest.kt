package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.lock.ActivityWindows
import dev.valnook.app.lock.AppLockGate
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.encryption.AppLockRules
import dev.valnook.domain.encryption.AppLockRules.Companion.GRACE_MS
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The start-up lock over a stand-in main screen, with a prompt the test answers: nothing behind the lock is shown,
 * found or focused until the user is confirmed, and what was there is kept. The rules run on a test clock; the real
 * prompt and the activity's own parts (Back, recents, leaving) are covered with a screen lock set on the device.
 */
@HiltAndroidTest
class AppLockGateUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Before fun prepare() { rule.useAppWindow() }

    private var time = 1_000_000L
    private val rules = AppLockRules({ true }, { true }, { time })
    private var state by mutableStateOf(rules.state)
    private val prompt = ScriptedPrompt()

    /** Answers each prompt with what the test sends, in order, and counts the prompts shown. */
    private class ScriptedPrompt : WalletAuthenticator {
        val shown = AtomicInteger()
        private val answers = Channel<WalletAuthentication>(Channel.UNLIMITED)
        override suspend fun authenticate(): WalletAuthentication {
            shown.incrementAndGet()
            return answers.receive()
        }
        fun answer(result: WalletAuthentication) { answers.trySend(result) }
    }

    private fun show(content: @Composable () -> Unit) {
        rule.runOnUiThread {
            rule.activity.setContent {
                AppLockGate(state, prompt, { rules.ask(); state = rules.state },
                    { rules.answered(it); state = rules.state }) { ValnookTheme { content() } }
            }
        }
        rule.waitForIdle()
    }

    /** Feeds the rules on the main thread, as the activity does, and shows the result. */
    private fun lifecycle(events: AppLockRules.() -> Unit) {
        rule.runOnUiThread { rules.events(); state = rules.state }
        rule.waitForIdle()
    }

    private fun answer(result: WalletAuthentication) {
        prompt.answer(result)
        rule.waitForIdle()
    }

    // The tree screen readers get, as the merged one here. The unmerged tree of tests still lists nodes whose
    // semantics an ancestor cleared, so it is not asked.
    private fun assertNotFound(text: String) {
        rule.onNodeWithText(text, substring = true).assertDoesNotExist()
    }

    @Test fun locked_nothing_behind_is_shown_or_found_and_confirming_shows_what_is_there_now() {
        var page by mutableStateOf("合成余额 8,888.00")
        show { Text(page) }
        // Locked before the first start: covered from the first frame, the prompt waits for the start.
        rule.onNodeWithTag("app-lock").assertIsDisplayed()
        assertNotFound("合成余额")
        assertEquals(0, prompt.shown.get())

        lifecycle { started() }
        assertEquals(1, prompt.shown.get())
        rule.onNodeWithTag("app-lock-unlock").assertIsDisplayed()
        assertNotFound("合成余额")
        // A page opened behind the lock (a shortcut, say) opens as usual and is seen once unlocked.
        rule.runOnUiThread { page = "合成记账页" }
        rule.waitForIdle()
        assertNotFound("合成记账页")

        answer(WalletAuthentication.CONFIRMED)
        rule.onNodeWithText("合成记账页").assertIsDisplayed()
        rule.onNodeWithTag("app-lock").assertDoesNotExist()
        assertEquals(1, prompt.shown.get())
    }

    @Test fun closed_or_failed_the_lock_stays_and_unlock_asks_again() {
        show { Text("合成内容") }
        lifecycle { started() }
        answer(WalletAuthentication.CANCELLED)
        rule.onNodeWithTag("app-lock").assertIsDisplayed()
        rule.onNodeWithTag("app-lock-failed").assertDoesNotExist()
        assertNotFound("合成内容")

        rule.onNodeWithTag("app-lock-unlock").performClick()
        rule.waitForIdle()
        assertEquals(2, prompt.shown.get())
        answer(WalletAuthentication.FAILED)
        rule.onNodeWithTag("app-lock-failed").assertIsDisplayed()
        assertNotFound("合成内容")

        rule.onNodeWithTag("app-lock-unlock").performClick()
        rule.waitForIdle()
        assertEquals(3, prompt.shown.get())
        rule.onNodeWithTag("app-lock-failed").assertDoesNotExist()
        answer(WalletAuthentication.CONFIRMED)
        rule.onNodeWithText("合成内容").assertIsDisplayed()
    }

    @Test fun out_of_view_it_is_covered_without_asking_and_back_soon_it_opens() {
        show { Text("合成内容") }
        lifecycle { started() }
        answer(WalletAuthentication.CONFIRMED)

        lifecycle { stopped() }
        rule.onNodeWithTag("app-lock-cover").assertIsDisplayed()
        rule.onNodeWithTag("app-lock-unlock").assertDoesNotExist()
        assertNotFound("合成内容")

        time += GRACE_MS
        lifecycle { started(); resumed() }
        rule.onNodeWithText("合成内容").assertIsDisplayed()
        rule.onNodeWithTag("app-lock-cover").assertDoesNotExist()
        assertEquals("no prompt within the grace", 1, prompt.shown.get())
    }

    @Test fun focus_is_let_go_when_it_locks_and_cannot_come_back_until_unlocked() {
        val field = FocusRequester()
        var focused = false
        show {
            var text by remember { mutableStateOf("") }
            TextField(text, { text = it }, Modifier.focusRequester(field).onFocusChanged { focused = it.isFocused })
        }
        lifecycle { started() }
        answer(WalletAuthentication.CONFIRMED)
        rule.runOnUiThread { field.requestFocus() }
        rule.waitForIdle()
        assertTrue(focused)

        lifecycle { stopped() }
        time += GRACE_MS + 1
        lifecycle { started(); resumed() }
        rule.onNodeWithTag("app-lock").assertIsDisplayed()
        assertFalse("the field lets go, and the keyboard with it", focused)
        // A page opened behind the lock asking for focus on open does not get it.
        rule.runOnUiThread { field.requestFocus() }
        rule.waitForIdle()
        assertFalse(focused)

        answer(WalletAuthentication.CONFIRMED)
        rule.runOnUiThread { field.requestFocus() }
        rule.waitForIdle()
        assertTrue(focused)
    }

    @Test fun windows_above_the_screen_are_hidden_and_come_back_as_they_were() {
        rule.runOnUiThread {
            rule.activity.setContent {
                ValnookTheme {
                    Column {
                        Text("合成页面")
                        DropdownMenu(true, {}) { DropdownMenuItem({ Text("合成菜单项") }, {}) }
                    }
                    Dialog({}) { Text("合成对话框") }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("合成对话框").assertIsDisplayed()
        rule.onNodeWithText("合成菜单项").assertIsDisplayed()

        val windows = ActivityWindows(rule.activity)
        rule.runOnUiThread { windows.hide() }
        rule.waitForIdle()
        rule.onNodeWithText("合成对话框").assertIsNotDisplayed()
        rule.onNodeWithText("合成菜单项").assertIsNotDisplayed()

        rule.runOnUiThread { windows.restore() }
        rule.waitForIdle()
        rule.onNodeWithText("合成对话框").assertIsDisplayed()
        rule.onNodeWithText("合成菜单项").assertIsDisplayed()
    }
}
