package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.update.AppUpdates
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Settings > About > Check for updates, against a scripted GitHub: progress, up to date, failure and a new version. */
@HiltAndroidTest
class UpdateCheckUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Inject lateinit var updates: AppUpdates
    @Inject lateinit var github: ScriptedUpdateSource
    /** What the page asked the browser to open; nothing is opened. */
    private val opened = mutableListOf<String>()

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle() }

    private fun waitFor(tag: String) =
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun openAbout() {
        rule.runOnUiThread {
            rule.activity.setContent {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { opened += uri }
                }) { ValnookRoot(sessions, webAdmin, updates = updates) }
            }
        }
        waitFor("nav-settings")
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
}
