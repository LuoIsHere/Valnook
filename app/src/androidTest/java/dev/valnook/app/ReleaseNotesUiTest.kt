package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.update.AppUpdates
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.data.database.ValnookDatabase
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The release notes after an update: once, on the main screen and after the lock; again from About. */
@HiltAndroidTest
class ReleaseNotesUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Inject lateinit var appUpdates: AppUpdates
    private val updates get() = appUpdates.preferences
    @Inject lateinit var db: ValnookDatabase
    /** Stands for the start-up lock covering the main screen. */
    private val covered = mutableStateOf(false)

    @Before fun prepare() { hilt.inject(); rule.useAppWindow(); rule.waitForIdle() }

    /** As after updating from a version that kept no record (the fixture counts this version as seen). */
    private fun updated() {
        assertTrue(rule.activity.getSharedPreferences("app-updates-fixture", 0).edit().clear().commit())
        assertNull(updates.lastSeenVersion)
    }

    /** Before the screen first reads it: a direct write is not seen by the settings already observed. */
    private fun aiOn() = db.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO ai_settings(id, enabled) VALUES(1, 1)")

    /** Each [show] composes anew, as a new start does: setting the content again would keep what it remembered. */
    private var starts = 0

    private fun show() {
        val start = ++starts
        rule.runOnUiThread {
            rule.activity.setContent {
                key(start) {
                    CompositionLocalProvider(LocalContentCovered provides covered.value) {
                        ValnookRoot(sessions, webAdmin, updates = appUpdates)
                    }
                }
            }
        }
        waitFor("nav-settings")
    }

    private fun waitFor(tag: String) =
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun waitGone(tag: String) =
        rule.waitUntil(10_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun shot(name: String) = TestShots.capture(rule.onNodeWithTag("release-notes"), "release-notes", name)

    @Test fun an_update_shows_the_notes_once_and_only_after_the_lock() {
        updated()
        covered.value = true
        show()
        rule.waitForIdle()
        rule.onNodeWithTag("release-notes").assertDoesNotExist()
        covered.value = false
        waitFor("release-notes")
        rule.onNodeWithText("Valnook ${BuildConfig.VERSION_NAME} 更新内容").assertExists()
        rule.onNodeWithText("新功能和变化").assertExists()
        rule.onNodeWithText("账单可添加标签", substring = true).assertExists()
        rule.onNodeWithTag("release-notes-changelog").assertExists()
        rule.onNodeWithTag("release-notes-text").performScrollToNode(hasText("隐私政策的变化"))
        rule.onNodeWithText("检查更新：", substring = true).assertExists()
        // AI is off, so there is nothing to read again about it.
        rule.onNodeWithTag("release-notes-ai").assertDoesNotExist()
        shot("update")
        rule.onNodeWithTag("release-notes-ok").performClick()
        waitGone("release-notes")
        assertEquals(BuildConfig.VERSION_NAME, updates.lastSeenVersion)
        // The next start of the same version shows nothing.
        show()
        rule.waitForIdle()
        rule.onNodeWithTag("release-notes").assertDoesNotExist()
    }

    @Test fun back_closes_the_notes_and_the_policy_button_opens_the_policy() {
        updated()
        show()
        waitFor("release-notes")
        Espresso.pressBack()
        waitGone("release-notes")
        assertEquals(BuildConfig.VERSION_NAME, updates.lastSeenVersion)
        // Back closed only the notes.
        rule.onNodeWithTag("nav-settings").assertExists()
        updated()
        show()
        waitFor("release-notes")
        rule.onNodeWithTag("release-notes-privacy").performClick()
        waitFor("privacy-policy-page")
        rule.onNodeWithTag("release-notes").assertDoesNotExist()
        assertEquals(BuildConfig.VERSION_NAME, updates.lastSeenVersion)
    }

    @Test fun with_ai_on_the_ai_notice_opens_to_read_and_changes_nothing() {
        aiOn()
        updated()
        show()
        waitFor("release-notes")
        rule.onNodeWithTag("release-notes-text").performScrollToNode(hasTestTag("release-notes-ai"))
        rule.onNodeWithText("您已开启 AI 功能", substring = true).assertExists()
        shot("ai")
        rule.onNodeWithTag("release-notes-ai").performClick()
        waitFor("ai-notice-view")
        // Only to read: no Cancel, no "Don't show again", no turning on.
        rule.onNodeWithTag("ai-enable-notice-skip").assertDoesNotExist()
        rule.onNodeWithTag("ai-notice-view-text").performScrollToNode(hasText("免责声明", substring = true))
        TestShots.capture(rule.onNodeWithTag("ai-notice-view"), "release-notes", "ai-notice")
        rule.onNodeWithTag("ai-notice-view-ok").performClick()
        waitGone("ai-notice-view")
        // The notes stay until closed, and AI is as it was.
        rule.onNodeWithTag("release-notes").assertExists()
        assertNull(updates.lastSeenVersion)
        assertTrue(runBlocking { sessions.session.value.graph.ai!!.observeSettings().first().enabled })
        rule.onNodeWithTag("release-notes-ok").performClick()
        waitGone("release-notes")
    }

    @Test fun about_shows_the_notes_again_without_the_ai_paragraph() {
        aiOn()
        show()
        rule.waitForIdle()
        rule.onNodeWithTag("release-notes").assertDoesNotExist()
        rule.onNodeWithTag("nav-settings").performClick()
        waitFor("settings-list")
        rule.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-about"))
        rule.onNodeWithTag("settings-about").performClick()
        waitFor("about-page")
        rule.onNodeWithText("${BuildConfig.VERSION_NAME} 版的新功能和隐私政策的变化").assertExists()
        TestShots.capture(rule.onNodeWithTag("about-page"), "release-notes", "about")
        rule.onNodeWithTag("about-whats-new").performClick()
        waitFor("release-notes")
        rule.onNodeWithTag("release-notes-text").performScrollToNode(hasText("隐私政策的变化"))
        rule.onNodeWithTag("release-notes-ai").assertDoesNotExist()
        rule.onNodeWithTag("release-notes-ok").performClick()
        waitGone("release-notes")
        rule.onNodeWithTag("about-whats-new").performClick()
        waitFor("release-notes")
        rule.onNodeWithTag("release-notes-privacy").performClick()
        waitFor("privacy-policy-page")
        rule.onNodeWithTag("release-notes").assertDoesNotExist()
    }
}
