package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.update.AppUpdates
import dev.valnook.app.update.AutoCheckOutcome
import dev.valnook.app.update.AutoUpdateNotice
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.ReleaseVersion
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import java.time.Clock
import java.time.LocalDate
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Checking for updates against a scripted GitHub: by hand in Settings > About (progress, up to date, failure, a new
 * version), and the daily check (off by default, once a day, after the release notes and the lock).
 */
@HiltAndroidTest
class UpdateCheckUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Inject lateinit var updates: AppUpdates
    @Inject lateinit var github: ScriptedUpdateSource
    @Inject lateinit var clock: Clock
    /** What the page asked the browser to open; nothing is opened. */
    private val opened = mutableListOf<String>()
    /** Stands for the start-up lock covering the main screen. */
    private val covered = mutableStateOf(false)
    /** Each [show] composes anew, as a new start does. */
    private var starts = 0
    private val today get() = LocalDate.now(clock).toEpochDay()

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle() }

    private fun waitFor(tag: String) =
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun show() {
        val start = ++starts
        rule.runOnUiThread {
            rule.activity.setContent {
                key(start) {
                    CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                        override fun openUri(uri: String) { opened += uri }
                    }, LocalContentCovered provides covered.value) { ValnookRoot(sessions, webAdmin, updates = updates) }
                }
            }
        }
        waitFor("nav-settings")
    }

    private fun openAbout() {
        show()
        rule.onNodeWithTag("nav-settings").performClick()
        waitFor("settings-list")
        rule.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-about"))
        rule.onNodeWithTag("settings-about").performClick()
        waitFor("about-check-updates")
    }

    private fun summary(text: String) =
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun a_check_shows_progress_takes_one_tap_and_says_up_to_date() {
        openAbout()
        summary("点按后连接 GitHub，获取最新发布的版本号")
        assertEquals(0, github.requests)
        val gate = CompletableDeferred<Unit>()
        github.gate = gate
        github.answer = BuildConfig.VERSION_NAME
        rule.onNodeWithTag("about-check-updates").performClick()
        summary("正在检查…")
        rule.onNodeWithTag("about-check-updates").assertIsNotEnabled()
        TestShots.capture(rule.onNodeWithTag("about-page"), "update-check", "checking")
        gate.complete(Unit)
        summary("已是最新版本（${BuildConfig.VERSION_NAME}）")
        assertEquals(1, github.requests)
        rule.onNodeWithTag("new-version").assertDoesNotExist()
        TestShots.capture(rule.onNodeWithTag("about-page"), "update-check", "up-to-date")
    }

    @Test fun a_failure_offers_to_try_again_or_open_the_release_page() {
        openAbout()
        rule.onNodeWithTag("about-check-updates").performClick()
        summary("无法检查更新。请检查网络后重试，或直接打开发布页面。")
        TestShots.capture(rule.onNodeWithTag("about-page"), "update-check", "failed")
        rule.onNodeWithTag("about-check-updates-releases").performClick()
        assertEquals(listOf("https://github.com/LuoIsHere/Valnook/releases"), opened)
        // Trying again finds a newer release: its dialog names both versions.
        github.answer = "0.0.99"
        rule.onNodeWithTag("about-check-updates-retry").performClick()
        waitFor("new-version")
        rule.onNodeWithText("发现新版本 0.0.99").assertExists()
        rule.onNodeWithText("当前版本为 ${BuildConfig.VERSION_NAME}。请前往发布页面下载安装包。").assertExists()
        TestShots.capture(rule.onNodeWithTag("new-version"), "update-check", "new-version")
        rule.onNodeWithTag("new-version-later").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("new-version").fetchSemanticsNodes().isEmpty() }
        assertEquals(1, opened.size)
        rule.onNodeWithTag("about-check-updates-retry").assertDoesNotExist()
        rule.onNodeWithTag("about-check-updates").performClick()
        waitFor("new-version")
        rule.onNodeWithTag("new-version-download").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("new-version").fetchSemanticsNodes().isEmpty() }
        assertEquals(ScriptedUpdateSource.PAGE + "tag/v0.0.99", opened.last())
        assertEquals(3, github.requests)
    }

    @Test fun the_daily_check_is_off_by_default_and_starts_the_day_after_it_is_turned_on() {
        github.answer = "0.0.99"
        openAbout()
        rule.onNodeWithTag("about-auto-check").performScrollTo().assertIsOff()
        TestShots.capture(rule.onNodeWithTag("about-page"), "update-check", "auto-off")
        rule.onNodeWithTag("about-auto-check").performClick()
        rule.onNodeWithTag("about-auto-check").assertIsOn()
        assertTrue(updates.preferences.autoCheck)
        assertEquals(today, updates.preferences.autoCheckedDay)
        // The main screen shown again the same day does not check.
        show()
        rule.waitForIdle()
        assertEquals(0, github.requests)
        rule.onNodeWithTag("new-version").assertDoesNotExist()
        // Off, a day that is due still does not check.
        updates.setAutoCheck(false)
        updates.preferences.markAutoChecked(today - 1)
        show()
        rule.waitForIdle()
        assertEquals(0, github.requests)
    }

    @Test fun the_daily_check_runs_once_a_day_and_asks_about_a_release_only_once() {
        updates.preferences.setAutoCheck(true, today - 1)
        github.answer = BuildConfig.VERSION_NAME
        show()
        rule.waitUntil(10_000) { github.requests == 1 }
        rule.waitForIdle()
        // Up to date tells nothing, and the day is done.
        rule.onNodeWithTag("new-version").assertDoesNotExist()
        assertEquals(today, updates.preferences.autoCheckedDay)
        show()
        rule.waitForIdle()
        assertEquals(1, github.requests)
        // The next day finds a newer release: a dialog the first time.
        updates.preferences.markAutoChecked(today - 1)
        github.answer = "0.0.99"
        show()
        waitFor("new-version")
        assertEquals("0.0.99", updates.preferences.announcedVersion)
        rule.onNodeWithTag("new-version-later").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("new-version").fetchSemanticsNodes().isEmpty() }
        // The day after, the same release is only a notice: no dialog.
        updates.preferences.markAutoChecked(today - 1)
        show()
        rule.waitUntil(10_000) { github.requests == 3 }
        rule.waitForIdle()
        rule.onNodeWithTag("new-version").assertDoesNotExist()
        assertEquals(today, updates.preferences.autoCheckedDay)
        assertTrue(opened.isEmpty())
    }

    @Test fun the_daily_check_waits_for_the_release_notes_and_the_lock() {
        updates.preferences.setAutoCheck(true, today - 1)
        github.answer = BuildConfig.VERSION_NAME
        assertTrue(rule.activity.getSharedPreferences("app-updates-fixture", 0).edit().remove("last_seen_version").commit())
        show()
        waitFor("release-notes")
        assertEquals(0, github.requests)
        rule.onNodeWithTag("release-notes-ok").performClick()
        rule.waitUntil(10_000) { github.requests == 1 }
        // Locked, it waits until the screen can be seen.
        updates.preferences.markAutoChecked(today - 1)
        covered.value = true
        show()
        rule.waitForIdle()
        assertEquals(1, github.requests)
        covered.value = false
        rule.waitUntil(10_000) { github.requests == 2 }
    }
}

/** The daily check's notice on its own, with the clock in hand: what it says, where a tap goes, and how long it stays. */
class AutoUpdateNoticeUiTest {
    @get:Rule val rule = createComposeRule()
    private val opened = mutableListOf<String>()
    private var done = 0
    private var about = 0
    private val covered = mutableStateOf(false)
    private val release = LatestRelease(ReleaseVersion(0, 0, 99), ScriptedUpdateSource.PAGE + "tag/v0.0.99")

    private fun show(outcome: AutoCheckOutcome) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            }, LocalContentCovered provides covered.value) {
                ValnookTheme { AutoUpdateNotice(outcome.takeIf { done == 0 }, { done++ }, { about++ }) }
            }
        }
        rule.mainClock.advanceTimeByFrame()
    }

    @Test fun a_release_already_asked_about_is_a_notice_that_opens_its_page() {
        show(AutoCheckOutcome.NewVersion(release, asks = false))
        rule.onNodeWithText("发现新版本 0.0.99").assertExists()
        rule.onNodeWithText("点按打开下载页面。").assertExists()
        rule.onNodeWithTag("update-notice").performClick()
        assertEquals(listOf(release.pageUrl), opened)
        assertEquals(1, done)
    }

    @Test fun a_failure_is_a_notice_that_opens_about_and_goes_after_three_seconds() {
        show(AutoCheckOutcome.Failed)
        rule.onNodeWithText("无法检查更新").assertExists()
        rule.onNodeWithText("未能从 GitHub 获取版本信息。点按可前往“关于”重试或关闭自动检查。").assertExists()
        rule.mainClock.advanceTimeBy(2_000)
        assertEquals(0, done)
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(1, done)
        assertEquals(0, about)
    }

    @Test fun a_tap_on_the_failure_opens_about_and_the_lock_holds_the_timer() {
        covered.value = true
        show(AutoCheckOutcome.Failed)
        rule.mainClock.advanceTimeBy(10_000)
        assertEquals(0, done)
        covered.value = false
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("update-notice").performClick()
        assertEquals(1, about)
        assertEquals(1, done)
        assertTrue(opened.isEmpty())
    }

    @Test fun a_release_asked_about_with_a_dialog_has_no_notice() {
        show(AutoCheckOutcome.NewVersion(release, asks = true))
        rule.onNodeWithTag("update-notice").assertDoesNotExist()
        assertFalse(opened.isNotEmpty())
    }
}
