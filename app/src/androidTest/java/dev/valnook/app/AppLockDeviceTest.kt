package dev.valnook.app

import androidx.activity.ComponentActivity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.lock.AppLock
import dev.valnook.app.quick.RestrictedEntryActivity
import dev.valnook.domain.encryption.AppLockState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The start-up lock over the real main screen, answered on a real screen lock that this test sets and clears with
 * `locksettings`. Runs only with `-e screenLock true`, on an emulator whose screen lock may be changed: it clears the
 * test PIN before and after, and turns the lock off again. Takes a few minutes: the grace has to run out.
 */
@OptInTest
@HiltAndroidTest
class AppLockDeviceTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val lock get() = AppLock.of(context)
    private var scenario: ActivityScenario<MainActivity>? = null
    private var prepared = false
    private var stayOn = "0"

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText().trim()

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenLock") == "true")
        hilt.inject()
        prepared = true
        shell("locksettings clear --old $PIN")
        // The screen must not time out and lock meanwhile: the prompt cannot open over the keyguard.
        stayOn = shell("settings get global stay_on_while_plugged_in").takeIf { it.toIntOrNull() != null } ?: "0"
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        shell("locksettings set-pin $PIN")
        instrumentation.runOnMainSync { lock.setEnabled(true) }
        newProcess()
    }

    @After fun clean() {
        if (!prepared) return
        scenario?.close()
        instrumentation.runOnMainSync { lock.setEnabled(false) }
        shell("locksettings clear --old $PIN")
        shell("settings put global stay_on_while_plugged_in $stayOn")
    }

    /**
     * Forgets that anyone was confirmed, as a new process would: the lock is made again from its saved setting.
     * Turning it on counted as confirming the user, and this process cannot be ended and started again from here.
     */
    private fun newProcess() {
        AppLock::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun state(): AppLockState {
        lateinit var state: AppLockState
        instrumentation.runOnMainSync { state = lock.state.value }
        return state
    }

    /**
     * Lets the screen catch up. The compose rule drives the frames of every composition in this process, so a new
     * state is drawn, and the prompt it asks for is shown, only while the test waits through the rule.
     */
    private fun settle() {
        rule.waitForIdle()
        SystemClock.sleep(200)
    }

    private fun waitFor(what: String, timeout: Long = 10_000, check: (AppLockState) -> Boolean): AppLockState {
        val end = SystemClock.uptimeMillis() + timeout
        while (true) {
            val state = state()
            if (check(state)) return state
            if (SystemClock.uptimeMillis() > end) fail("$what: $state")
            settle()
        }
    }

    private fun waitForActivity(what: String, wanted: Lifecycle.State) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (scenario!!.state != wanted) {
            if (SystemClock.uptimeMillis() > end) fail("$what: ${scenario!!.state}")
            SystemClock.sleep(200)
        }
    }

    /** Opened from the launcher, as the user does; started again, it brings the running screen to the front. */
    private val launcher get() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .setClassName(context, MainActivity::class.java.name)

    private fun launch() {
        // A copy: the scenario adds its own flags to the intent it is given.
        scenario = ActivityScenario.launch(Intent(launcher))
    }

    private fun home() {
        shell("input keyevent KEYCODE_HOME")
        waitForActivity("leaves for the launcher", Lifecycle.State.CREATED)
    }

    private fun comeBack() {
        shell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
            "-n ${context.packageName}/${MainActivity::class.java.name}")
        waitForActivity("back in front", Lifecycle.State.RESUMED)
    }

    /**
     * Waits until the system prompt shows its PIN field. It opens a moment after the lock asks for it, and keys sent
     * before that go to the app instead.
     */
    private fun waitForPinField() {
        val end = SystemClock.uptimeMillis() + 10_000
        while (instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByViewId(PIN_FIELD).isNullOrEmpty()) {
            if (SystemClock.uptimeMillis() > end) fail("the prompt's PIN field did not show: ${state()}")
            settle()
        }
    }

    /** Waits for the system prompt the lock asks with and answers with the PIN. */
    private fun answerWithPin() {
        waitFor("the prompt is asked for") { it.locked && it.prompting }
        waitForPinField()
        shell("input text $PIN")
        SystemClock.sleep(300)
        shell("input keyevent KEYCODE_ENTER")
        waitFor("unlocked", timeout = 15_000) { !it.locked && !it.prompting }
    }

    private fun assertOpen(prompts: Int) {
        SystemClock.sleep(1500)
        val state = state()
        assertFalse("locked: $state", state.locked || state.covered)
        assertEquals("no prompt asked for", prompts, state.prompt)
        rule.onNodeWithTag("app-lock").assertDoesNotExist()
    }

    @Test fun a_new_start_locks_until_the_screen_lock_is_given_and_back_leaves_it_locked() {
        launch()
        waitFor("locked from the start") { it.locked && it.prompting }
        waitForPinField()
        // Closed, the prompt leaves the lock page. The first press may only close the keyboard over the PIN field.
        shell("input keyevent KEYCODE_BACK")
        SystemClock.sleep(1500)
        if (state().prompting) shell("input keyevent KEYCODE_BACK")
        val closed = waitFor("the prompt closed") { it.locked && !it.prompting }
        rule.onNodeWithTag("app-lock-unlock").assertIsDisplayed()

        // Back there leaves the app as it is; coming back finds it still locked and asks again.
        shell("input keyevent KEYCODE_BACK")
        waitForActivity("Back leaves the app", Lifecycle.State.CREATED)
        assertTrue(state().locked)
        comeBack()
        assertTrue(waitFor("asked again") { it.prompting }.prompt > closed.prompt)
        answerWithPin()
        rule.onNodeWithTag("app-lock").assertDoesNotExist()
    }

    @Test fun back_within_the_grace_it_stays_open_and_after_it_asks_again() {
        launch()
        answerWithPin()
        val prompts = state().prompt

        home()
        // Out of view, nothing of the screen is drawn until it is judged again.
        assertTrue(state().covered)
        SystemClock.sleep(10_000)
        comeBack()
        assertOpen(prompts)

        home()
        SystemClock.sleep(31_000)
        comeBack()
        answerWithPin()
        assertEquals(prompts + 1, state().prompt)
    }

    @Test fun a_page_the_app_opened_brings_no_prompt_even_after_the_grace() {
        launch()
        answerWithPin()
        val prompts = state().prompt
        scenario!!.onActivity { it.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
        waitForActivity("the settings page in front", Lifecycle.State.CREATED)
        SystemClock.sleep(31_000)
        shell("input keyevent KEYCODE_BACK")
        waitForActivity("back from the settings page", Lifecycle.State.RESUMED)
        assertOpen(prompts)
    }

    /** Uses the "New bill" shortcut as the launcher does; returns the restricted page it opens. */
    private fun newBillShortcut(): ComponentActivity {
        val monitor = instrumentation.addMonitor(RestrictedEntryActivity::class.java.name, null, false)
        try {
            shell("am start -a dev.valnook.app.action.NEW_BILL -f ${Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP} -n ${context.packageName}/${MainActivity::class.java.name}")
            return monitor.waitForActivityWithTimeout(10_000) as ComponentActivity?
                ?: throw AssertionError("the restricted page did not open: ${state()}")
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun closePage(page: ComponentActivity) {
        instrumentation.runOnMainSync { page.onBackPressedDispatcher.onBackPressed() }
        val end = SystemClock.uptimeMillis() + 10_000
        while (!page.isDestroyed) {
            if (SystemClock.uptimeMillis() > end) fail("the restricted page did not close")
            SystemClock.sleep(200)
        }
    }

    /** No system prompt is open: frames are drawn first, as a prompt the screen asked for shows only then. */
    private fun assertNoPrompt() {
        settle()
        SystemClock.sleep(1500)
        settle()
        assertTrue("a prompt is open: ${state()}", instrumentation.uiAutomation.rootInActiveWindow
            ?.findAccessibilityNodeInfosByViewId(PIN_FIELD).isNullOrEmpty())
    }

    @Test fun a_shortcut_on_a_new_start_opens_its_page_restricted_without_asking() {
        val page = newBillShortcut()
        waitTag("bill-editor")
        assertNoPrompt()
        // The main screen ended before it showed: nothing asked, still locked for when it opens.
        assertEquals(AppLockState(locked = true), state())
        closePage(page)
        launch()
        answerWithPin()
    }

    @Test fun a_shortcut_while_the_app_waits_locked_opens_its_page_and_leaves_the_app_as_it_was() {
        launch()
        answerWithPin()
        val prompts = state().prompt
        home()
        SystemClock.sleep(31_000)
        val page = newBillShortcut()
        waitTag("bill-editor")
        assertNoPrompt()
        // Brought forward and sent back unseen: covered all along. The system may start it before handing over the
        // shortcut; the prompt that start asked for was withdrawn before it showed.
        state().let { assertTrue("$it", it.covered && !it.prompting) }
        assertEquals(Lifecycle.State.CREATED, scenario!!.state)
        // Closing the page goes back to where the shortcut was used, not to the main screen.
        closePage(page)
        SystemClock.sleep(1500)
        assertEquals(Lifecycle.State.CREATED, scenario!!.state)
        // Opened again, it asks: the shortcut did not count as coming back.
        comeBack()
        answerWithPin()
        assertTrue(state().prompt > prompts)
    }

    private fun waitTag(tag: String) = rule.waitUntil(10_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun turning_the_screen_or_changing_the_theme_keeps_it_open() {
        launch()
        answerWithPin()
        val prompts = state().prompt
        try {
            scenario!!.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            SystemClock.sleep(2000)
            waitForActivity("turned", Lifecycle.State.RESUMED)
            assertOpen(prompts)
        } finally {
            scenario!!.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
        // A new theme starts the screen again the same way.
        scenario!!.recreate()
        waitForActivity("made again", Lifecycle.State.RESUMED)
        assertOpen(prompts)
    }

    private companion object {
        /** A throwaway PIN for the emulator, cleared after the test. */
        const val PIN = "1357"
        /** The PIN field of the system prompt, in the system UI's own package. */
        const val PIN_FIELD = "com.android.systemui:id/lockPassword"
    }
}
