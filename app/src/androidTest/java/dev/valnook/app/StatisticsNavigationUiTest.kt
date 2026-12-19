package dev.valnook.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@HiltAndroidTest
class StatisticsNavigationUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

    /** A scrolled root page folds the bar to one tab; open it before choosing another page, as a person would. */
    private fun openNavigation() {
        if (rule.onAllNodesWithTag("navigation-expand").fetchSemanticsNodes().isEmpty()) return
        rule.onNodeWithTag("navigation-expand").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("navigation-expand").fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
    }

    private fun openSettings() {
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-settings").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("nav-settings").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun clickSetting(matcher: SemanticsMatcher) {
        val list = rule.onNodeWithTag("settings-list")
        list.performScrollToNode(matcher)
        val entry = rule.onNode(matcher)
        val bars = rule.onAllNodesWithTag("navigation-capsule").fetchSemanticsNodes()
        if (bars.isNotEmpty()) {
            val under = entry.fetchSemanticsNode().boundsInRoot.bottom - bars.first().boundsInRoot.top
            if (under > 0f) list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, under + 16f) }
        }
        entry.performClick()
    }
    @Test fun defaultNavigationOpensThreeIndependentChartsAndSettingsEditor() {
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("nav-accounts").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("nav-accounts").assertExists()
        rule.onNodeWithTag("nav-investments").assertExists()
        rule.onNodeWithTag("nav-statistics").assertExists().performClick()
        try {
            rule.waitUntil(5_000) {
                rule.onAllNodesWithTag("statistics-total_assets").fetchSemanticsNodes().isNotEmpty()
            }
        } catch (error: Throwable) {
            throw AssertionError(rule.onRoot().printToString(maxDepth = 6), error)
        }
        rule.onNodeWithTag("statistics-total_assets").assertExists()
        rule.onNodeWithTag("statistics-summary").assertExists()
        rule.onNodeWithTag("statistics-list").performScrollToNode(hasTestTag("statistics-chart-total_assets"))
        val daily = rule.onNodeWithTag("statistics-granularity-total_assets-daily")
        val monthly = rule.onNodeWithTag("statistics-granularity-total_assets-monthly")
        daily.assertIsSelected()
        monthly.assertIsNotSelected().performClick()
        rule.waitUntil(5_000) {
            rule.onNodeWithTag("statistics-granularity-total_assets-monthly")
                .fetchSemanticsNode().config[SemanticsProperties.Selected]
        }
        monthly.assertIsSelected()
        daily.performClick()
        rule.waitUntil(5_000) {
            rule.onNodeWithTag("statistics-granularity-total_assets-daily")
                .fetchSemanticsNode().config[SemanticsProperties.Selected]
        }
        rule.onNodeWithTag("statistics-monthly-change").assertDoesNotExist()
        rule.onNodeWithTag("statistics-change-total_assets").assertExists()
        assertTrue(rule.onNodeWithTag("statistics-readout-total_assets")
            .fetchSemanticsNode().boundsInRoot.height > 0f)
        val chart = rule.onNodeWithTag("statistics-chart-total_assets")
        val selectionBeforeScroll = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        chart.performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(selectionBeforeScroll,
            rule.onNodeWithTag("statistics-chart-total_assets").fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription])
        chart.performTouchInput { swipeUp() }
        rule.waitForIdle()
        assertEquals(selectionBeforeScroll,
            rule.onNodeWithTag("statistics-chart-total_assets").fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription])

        // The asset list by name: the tab pager and the expense page beside it scroll too.
        rule.onNodeWithTag("statistics-list").performScrollToNode(hasTestTag("statistics-investment_value"))
        rule.onNodeWithTag("statistics-investment_value").assertExists()
        openNavigation()
        openSettings()
        clickSetting(hasText(rule.activity.getString(dev.valnook.feature.settings.R.string.settings_navigation)))
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("navigation-row-statistics").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("navigation-row-statistics").assertExists()
        rule.onNodeWithTag("navigation-visible-settings").assertIsNotEnabled()
    }

    @Test fun backup_page_exposes_real_actions_and_demo_only_excel() {
        openSettings()
        clickSetting(hasTestTag("settings-backup-export"))
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("backup-create").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("backup-create").assertExists()
        rule.onNodeWithTag("backup-restore").assertExists()
        rule.onNodeWithTag("backup-export-excel").assertExists()
        rule.onNodeWithTag("cloud-connect").assertExists()
        rule.onNodeWithTag("cloud-title-icon", useUnmergedTree = true).assertExists()
        rule.activity.onBackPressedDispatcher.onBackPressed()
        // The switch is further down the settings list, which only builds what is on screen.
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isNotEmpty() }
        clickSetting(hasTestTag("settings-demo-switch"))
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText(rule.activity.getString(dev.valnook.feature.settings.R.string.settings_demo_banner))
                .fetchSemanticsNodes().isNotEmpty()
        }
        openSettings()
        clickSetting(hasTestTag("settings-backup-export"))
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("backup-export-excel").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("backup-export-excel").assertExists()
        rule.onNodeWithTag("backup-create").assertDoesNotExist()
        rule.onNodeWithTag("backup-restore").assertDoesNotExist()
        rule.onNodeWithTag("cloud-connect").assertDoesNotExist()
    }
}
