package dev.valnook.app

import android.app.DatePickerDialog
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.appearance.AppearancePreferences
import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassLimits
import dev.valnook.feature.settings.AppThemeMode
import dev.valnook.feature.settings.AppearanceSettings
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.File
import dev.valnook.feature.settings.R as SettingsR

@HiltAndroidTest
class AppearanceSettingsUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()
    private lateinit var context: Context
    private var original: Map<String, *> = emptyMap<String, Any>()
    private var originalSystemMode = UiModeManager.MODE_NIGHT_NO

    private val preferences get() = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    @Before fun prepare() {
        hilt.inject()
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        original = preferences.all.toMap()
        originalSystemMode = context.getSystemService(UiModeManager::class.java).nightMode
        assertTrue(runBlocking { AppearancePreferences(context).save(AppearanceSettings()) })
        rule.activityRule.scenario.recreate()
        waitForPage()
    }

    @After fun restore() {
        GlassLimits.override = emptySet()
        if (!::context.isInitialized) return
        val editor = preferences.edit().clear()
        original.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
            }
        }
        assertTrue(editor.commit())
        systemMode(when (originalSystemMode) {
            UiModeManager.MODE_NIGHT_YES -> "yes"
            UiModeManager.MODE_NIGHT_AUTO -> "auto"
            UiModeManager.MODE_NIGHT_CUSTOM -> "custom"
            else -> "no"
        })
        rule.activityRule.scenario.recreate()
        waitForPage()
    }

    private fun systemMode(value: String) {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cmd uimode night $value")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private fun saved() = AppearancePreferences(context).read()

    private fun string(id: Int) = rule.activity.getString(id)

    /** A root page with the navigation bar, or the appearance page that a recreated screen comes back to. */
    private fun waitForPage() = rule.waitUntil(10_000) {
        rule.onAllNodesWithTag("nav-settings").fetchSemanticsNodes().isNotEmpty() ||
            rule.onAllNodesWithTag("appearance").fetchSemanticsNodes().isNotEmpty()
    }

    private fun openPage() {
        waitForPage()
        if (rule.onAllNodesWithTag("appearance").fetchSemanticsNodes().isNotEmpty()) return
        rule.onNodeWithTag("nav-settings").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-appearance").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("appearance").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun back() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-appearance").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Picks [mode] on the appearance page; a new theme restarts the screen, which comes back to the page. */
    private fun choose(mode: AppThemeMode) {
        openPage()
        rule.onNodeWithTag("theme-option-${mode.name}").performClick()
        try {
            rule.waitUntil(10_000) {
                saved().theme == mode &&
                    rule.onAllNodes(hasTestTag("theme-option-${mode.name}") and isSelected()).fetchSemanticsNodes()
                        .isNotEmpty()
            }
        } catch (failure: Throwable) {
            throw AssertionError("Saved=${saved()}, night=${rule.activity.resources.configuration.uiMode}; " +
                rule.onAllNodes(isRoot()).printToString(maxDepth = 8), failure)
        }
    }

    private fun assertAppearance(dark: Boolean) {
        val expected = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        rule.waitUntil(10_000) {
            rule.activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == expected
        }
        rule.waitForIdle()
        rule.runOnUiThread {
            val activity = rule.activity
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            assertEquals(!dark, controller.isAppearanceLightStatusBars)
            assertEquals(!dark, controller.isAppearanceLightNavigationBars)
            val dialog = DatePickerDialog(activity, null, 2026, 9, 5)
            assertEquals(expected, dialog.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        }
        val image = rule.onRoot().captureToImage().asAndroidBitmap()
        try {
            // Page edge is outside the glass cards and must use the selected theme's background.
            val pixel = image.getPixel(1, image.height / 2)
            val brightness = (android.graphics.Color.red(pixel) + android.graphics.Color.green(pixel) +
                android.graphics.Color.blue(pixel)) / 3
            assertTrue("Rendered theme must match resource configuration: $brightness", if (dark) brightness < 70 else brightness > 220)
        } finally { image.recycle() }
    }

    private fun screenshot(name: String) {
        if (!TestShots.enabled) { rule.waitForIdle(); return }
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    @Test fun choices_persist_restore_and_follow_system_without_changing_ledger_settings() {
        systemMode("no")
        assertAppearance(false)
        openPage()
        rule.onNodeWithTag("theme-option-SYSTEM").assertIsSelected()
        rule.onNodeWithTag("theme-option-DARK").assertIsNotSelected()
        rule.onNodeWithTag("theme-option-LIGHT").assertIsNotSelected()
        assertEquals(AppThemeMode.SYSTEM, saved().theme)

        choose(AppThemeMode.DARK)
        assertAppearance(true)
        screenshot("appearance-dark")
        assertTrue(File(context.applicationInfo.dataDir, "shared_prefs/appearance.xml").readText().contains("DARK"))
        rule.activityRule.scenario.recreate()
        assertAppearance(true)
        openPage()
        rule.onNodeWithTag("theme-option-DARK").assertIsSelected()
        systemMode("yes")
        assertAppearance(true)

        choose(AppThemeMode.LIGHT)
        assertAppearance(false)
        screenshot("appearance-light")
        rule.activityRule.scenario.recreate()
        assertAppearance(false)
        systemMode("no")
        assertAppearance(false)
        systemMode("yes")
        assertAppearance(false)

        choose(AppThemeMode.SYSTEM)
        assertAppearance(true)
        systemMode("no")
        assertAppearance(false)
        systemMode("yes")
        assertAppearance(true)
    }

    @Test fun unknown_saved_theme_falls_back_to_system() {
        assertTrue(preferences.edit().putString("theme", "FUTURE_THEME").commit())
        assertEquals(AppThemeMode.SYSTEM, saved().theme)
        rule.activityRule.scenario.recreate()
        val systemNight = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        assertAppearance(systemNight == Configuration.UI_MODE_NIGHT_YES)
        openPage()
        rule.onNodeWithTag("theme-option-SYSTEM").assertIsSelected()
    }

    @Test fun nothing_saved_is_liquid_glass_without_glow() {
        assertTrue(preferences.edit().clear().commit())
        assertEquals(AppearanceSettings(), saved())
        assertTrue(saved().liquidGlass)
        assertFalse(saved().pageGlow)
        assertTrue(saved().classicOnPowerSave)
        rule.activityRule.scenario.recreate()
        openPage()
        rule.onNodeWithTag("appearance-liquid").assertIsOn()
        rule.onNodeWithTag("appearance-glow").assertIsOff().assertIsEnabled()
        rule.onNodeWithTag("appearance-power-save").assertIsOn().assertIsEnabled()
        rule.onAllNodesWithTag("appearance-paused", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun glass_choices_apply_at_once_and_glow_waits_for_liquid_glass() {
        openPage()
        val activity = rule.activity
        rule.onNodeWithTag("appearance-glow").performClick()
        rule.waitUntil(5_000) { saved().pageGlow }
        rule.onNodeWithTag("appearance-glow").assertIsOn()
        back()
        rule.onNodeWithTag("settings-appearance").assert(hasText(
            "${string(SettingsR.string.settings_theme_system)} · ${string(SettingsR.string.settings_appearance_effect_glow)}",
            substring = true))
        rule.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("appearance").fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("appearance-liquid").performClick()
        rule.waitUntil(5_000) { !saved().liquidGlass }
        rule.onNodeWithTag("appearance-liquid").assertIsOff()
        // Kept in place, turned off, and the glow keeps its own choice for when liquid glass returns.
        rule.onNodeWithTag("appearance-glow").assertIsNotEnabled().assertIsOn()
        rule.onNodeWithTag("appearance-power-save").assertIsNotEnabled()
        rule.onNodeWithText(string(SettingsR.string.settings_page_glow_needs_liquid)).assertExists()
        assertTrue(saved().pageGlow)
        // A glass choice is applied in place: the screen is not restarted.
        assertSame(activity, rule.activity)
        back()
        rule.onNodeWithTag("settings-appearance").assert(hasText(
            "${string(SettingsR.string.settings_theme_system)} · ${string(SettingsR.string.settings_appearance_effect_classic)}",
            substring = true))
    }

    @Test fun battery_saver_and_contrast_say_why_the_classic_look_is_shown() {
        GlassLimits.override = setOf(GlassLimit.PowerSave)
        rule.activityRule.scenario.recreate()
        openPage()
        rule.onNodeWithTag("appearance-paused", useUnmergedTree = true).assertTextEquals(string(SettingsR.string.settings_glass_paused_power))
        // With the switch off, battery saver leaves the liquid glass on.
        rule.onNodeWithTag("appearance-power-save").performClick()
        rule.waitUntil(5_000) { !saved().classicOnPowerSave }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("appearance-paused", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }

        // Raised contrast always shows the classic look, whatever the switch says.
        GlassLimits.override = setOf(GlassLimit.PowerSave, GlassLimit.Contrast)
        rule.activityRule.scenario.recreate()
        openPage()
        rule.onNodeWithTag("appearance-paused", useUnmergedTree = true).assertTextEquals(string(SettingsR.string.settings_glass_paused_contrast))
        screenshot("appearance-paused")
    }
}
