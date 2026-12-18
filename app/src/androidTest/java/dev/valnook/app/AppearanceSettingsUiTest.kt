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
import androidx.compose.ui.semantics.SemanticsActions
import dev.valnook.data.appearance.DeviceAppearanceStore
import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassLimits
import dev.valnook.domain.model.AppThemeMode
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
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
    private val store get() = DeviceAppearanceStore.of(context)

    @Before fun prepare() {
        hilt.inject()
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        original = preferences.all.toMap()
        originalSystemMode = context.getSystemService(UiModeManager::class.java).nightMode
        assertTrue(runBlocking { store.save(AppearanceSettings()) })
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
                is Float -> editor.putFloat(key, value)
            }
        }
        assertTrue(editor.commit())
        runBlocking { store.reload() }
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

    private fun saved() = store.settings.value

    /** Writes the preferences file as [edit] says and has the store read it, as at the next start. */
    private fun writeFile(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        assertTrue(preferences.edit().apply(edit).commit())
        runBlocking { store.reload() }
    }

    private fun string(id: Int) = rule.activity.getString(id)

    /** A root page with the navigation bar, or the appearance or tuning page that a recreated screen comes back to. */
    private fun waitForPage() = rule.waitUntil(10_000) {
        listOf("nav-settings", "appearance", "glass-tuning").any { rule.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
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
        writeFile { putString("theme", "FUTURE_THEME") }
        assertEquals(AppThemeMode.SYSTEM, saved().theme)
        rule.activityRule.scenario.recreate()
        val systemNight = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        assertAppearance(systemNight == Configuration.UI_MODE_NIGHT_YES)
        openPage()
        rule.onNodeWithTag("theme-option-SYSTEM").assertIsSelected()
    }

    @Test fun nothing_saved_is_liquid_glass_without_glow() {
        writeFile { clear() }
        assertEquals(AppearanceSettings(), saved())
        assertEquals(GlassTuning.STANDARD, saved().glassTuning)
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
        rule.onNodeWithTag("strength-STRONG").assertIsNotEnabled()
        rule.onNodeWithTag("appearance-advanced").assertIsNotEnabled()
        rule.onAllNodesWithText(string(SettingsR.string.settings_page_glow_needs_liquid)).assertCountEquals(3)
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

    private fun openAdvanced() {
        openPage()
        rule.onNodeWithTag("appearance-advanced").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("glass-tuning").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun backToAppearance() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("appearance-strength").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Sets [parameter]'s slider to [value] as a finger letting go there would. */
    private fun slide(parameter: GlassParameter, value: Float) {
        rule.onNodeWithTag("glass-tuning-list").performScrollToNode(hasTestTag("glass-param-${parameter.key}"))
        rule.onNodeWithTag("glass-param-${parameter.key}").performSemanticsAction(SemanticsActions.SetProgress) {
            it(value)
        }
    }

    @Test fun strength_switches_keep_custom_values_and_tuning_turns_custom_on() {
        openPage()
        rule.onNodeWithTag("strength-STANDARD").assertIsSelected()
        rule.onNodeWithTag("strength-STRONG").performClick()
        rule.waitUntil(5_000) { saved().glassStrength == GlassStrength.STRONG }
        assertEquals(GlassTuning.STRONG, saved().glassTuning)
        assertNull(saved().customGlass)

        // Tuning starts from the strength in use and says that any change turns Custom on.
        openAdvanced()
        rule.onNodeWithTag("glass-preview").assertExists()
        rule.onNodeWithTag("glass-preset-note", useUnmergedTree = true).assertExists()
        slide(GlassParameter.BLUR_RADIUS, 11f)
        rule.waitUntil(5_000) { saved().glassStrength == GlassStrength.CUSTOM }
        val custom = GlassTuning.STRONG.with(GlassParameter.BLUR_RADIUS, 11f)
        assertEquals(custom, saved().customGlass)
        assertEquals(custom, saved().glassTuning)
        rule.onAllNodesWithTag("glass-preset-note", useUnmergedTree = true).assertCountEquals(0)
        screenshot("appearance-advanced")

        // Another strength leaves the custom values as they are, and Custom brings them back.
        backToAppearance()
        rule.onNodeWithTag("strength-CUSTOM").assertIsSelected()
        rule.onNodeWithTag("strength-LIGHT").performClick()
        rule.waitUntil(5_000) { saved().glassStrength == GlassStrength.LIGHT }
        assertEquals(GlassTuning.LIGHT, saved().glassTuning)
        assertEquals(custom, saved().customGlass)
        rule.onNodeWithTag("strength-CUSTOM").performClick()
        rule.waitUntil(5_000) { saved().glassStrength == GlassStrength.CUSTOM }
        assertEquals(custom, saved().glassTuning)

        // Kept across a restart, read back from the file.
        runBlocking { store.reload() }
        assertEquals(custom, saved().customGlass)
        assertEquals(GlassStrength.CUSTOM, saved().glassStrength)
    }

    @Test fun restore_defaults_sets_custom_to_the_chosen_preset() {
        openAdvanced()
        slide(GlassParameter.REFRACTION, 3f)
        rule.waitUntil(5_000) { saved().customGlass?.get(GlassParameter.REFRACTION) == 3f }

        rule.onNodeWithTag("glass-tuning-list").performScrollToNode(hasTestTag("glass-restore"))
        rule.onNodeWithTag("glass-restore").performClick()
        rule.onNodeWithTag("glass-restore-dialog").assertExists()
        rule.onNodeWithTag("glass-restore-STANDARD").assertIsSelected()
        rule.onNodeWithTag("glass-restore-LIGHT").performClick()
        rule.onNodeWithTag("glass-restore-confirm").performClick()
        rule.waitUntil(5_000) { saved().customGlass == GlassTuning.LIGHT }
        assertEquals(GlassStrength.CUSTOM, saved().glassStrength)
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("glass-restore-dialog").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun custom_values_outside_their_range_are_brought_within_it() {
        writeFile {
            putString("glass_strength", "CUSTOM")
            putFloat("custom_glass_${GlassParameter.HOLD_SCALE.key}", 9f)
            putFloat("custom_glass_${GlassParameter.BLUR_RADIUS.key}", -4f)
        }
        // Values never saved take the standard ones.
        val expected = GlassTuning.STANDARD.with(GlassParameter.HOLD_SCALE, GlassParameter.HOLD_SCALE.max)
            .with(GlassParameter.BLUR_RADIUS, GlassParameter.BLUR_RADIUS.min)
        assertEquals(expected, saved().glassTuning)
    }
}
