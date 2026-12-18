package dev.valnook.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.valnook.designsystem.CapsuleChoiceRow
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassStyle
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.ThemePreview
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.designsystem.rememberGlassLimits
import dev.valnook.domain.model.AppThemeMode
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassStrength
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Settings -> Appearance: the theme, and how the glass is drawn and how strongly. [onChange] saves a whole new
 * [AppearanceSettings] and says whether it was saved; a new theme restarts the screen, anything else shows at once.
 * [onAdvanced] opens the page where the glass is tuned value by value.
 */
@Composable
fun AppearanceScreen(settings: AppearanceSettings, onChange: suspend (AppearanceSettings) -> Boolean,
    onAdvanced: () -> Unit = {}) {
    val saver = rememberAppearanceSaver(onChange)
    val busy = saver.busy
    val save: (AppearanceSettings) -> Unit = { next -> if (!busy) saver.save(settings, next) }
    val limits = rememberGlassLimits()
    // Why a chosen liquid glass is drawn as the classic one now; null while it is drawn as chosen.
    val paused = if (!settings.liquidGlass || settings.glassStyle(limits) == GlassStyle.Liquid) null
        else stringResource(if (GlassLimit.Contrast in limits) R.string.settings_glass_paused_contrast
            else R.string.settings_glass_paused_power)
    val needsLiquid = stringResource(R.string.settings_page_glow_needs_liquid)
    LazyColumn(Modifier.fillMaxSize().testTag("appearance"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        item { SettingsSectionTitle(stringResource(R.string.settings_theme)) }
        item {
            GlassCard {
                Row(Modifier.fillMaxWidth().padding(Space.cardInset).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(Space.md)) {
                    AppThemeMode.entries.forEach { mode ->
                        ThemeOption(mode, mode == settings.theme, !busy, Modifier.weight(1f)) {
                            save(settings.copy(theme = mode))
                        }
                    }
                }
            }
        }
        if (saver.failed) item {
            Note(stringResource(R.string.settings_appearance_save_failed), "appearance-save-failed",
                MaterialTheme.colorScheme.error)
        }
        item { SettingsSectionTitle(stringResource(R.string.settings_appearance_section_effects)) }
        item {
            GlassCard {
                SwitchRow(stringResource(R.string.settings_liquid_glass), settings.liquidGlass,
                    { save(settings.copy(liquidGlass = it)) }, Modifier.testTag("appearance-liquid"),
                    summary = stringResource(R.string.settings_liquid_glass_summary), enabled = !busy,
                    extra = paused?.let { text -> {
                        Text(text, Modifier.testTag("appearance-paused"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    } })
                HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                // The rows that need liquid glass are kept in place while it is off, so the page does not shift when
                // it is turned on.
                StrengthRow(settings.glassStrength, enabled = !busy && settings.liquidGlass,
                    summary = if (settings.liquidGlass) null else needsLiquid) { strength ->
                    // Custom chosen before any tuning starts from the strength in use, not from a default.
                    save(settings.copy(glassStrength = strength, customGlass = if (strength == GlassStrength.CUSTOM)
                        settings.customStart else settings.customGlass))
                }
                HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                SettingEntry(stringResource(R.string.settings_glass_advanced),
                    if (settings.liquidGlass) stringResource(R.string.settings_glass_advanced_summary) else needsLiquid,
                    onAdvanced, Modifier.testTag("appearance-advanced"), enabled = settings.liquidGlass,
                    titleStyle = MaterialTheme.typography.bodyLarge)
                HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                SwitchRow(stringResource(R.string.settings_page_glow), settings.pageGlow,
                    { save(settings.copy(pageGlow = it)) }, Modifier.testTag("appearance-glow"),
                    summary = if (settings.liquidGlass) stringResource(R.string.settings_page_glow_summary)
                        else needsLiquid,
                    enabled = !busy && settings.liquidGlass)
                HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                SwitchRow(stringResource(R.string.settings_glass_power_save), settings.classicOnPowerSave,
                    { save(settings.copy(classicOnPowerSave = it)) }, Modifier.testTag("appearance-power-save"),
                    summary = stringResource(R.string.settings_glass_power_save_summary),
                    enabled = !busy && settings.liquidGlass)
            }
        }
        item { Note(stringResource(R.string.settings_glass_contrast_note), "appearance-contrast-note") }
        item { Note(stringResource(R.string.settings_appearance_local_note), "appearance-local-note") }
    }
}

/**
 * How strongly the liquid glass is drawn: the three presets and Custom, on a capsule whose indicator the finger can
 * also take, with what the chosen one does under it, or [summary] instead.
 */
@Composable
private fun StrengthRow(strength: GlassStrength, enabled: Boolean, summary: String?, onSelect: (GlassStrength) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.cardInset, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        Text(stringResource(R.string.settings_glass_strength), style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .38f))
        CapsuleChoiceRow(GlassStrength.entries, strength, onSelect, Modifier.fillMaxWidth().testTag("appearance-strength"),
            optionModifier = { Modifier.testTag("strength-${it.name}") }, enabled = enabled, draggable = true) {
            Text(strengthLabel(it), style = MaterialTheme.typography.labelLarge)
        }
        Text(summary ?: stringResource(when (strength) {
            GlassStrength.LIGHT -> R.string.settings_glass_strength_light_summary
            GlassStrength.STANDARD -> R.string.settings_glass_strength_standard_summary
            GlassStrength.STRONG -> R.string.settings_glass_strength_strong_summary
            GlassStrength.CUSTOM -> R.string.settings_glass_strength_custom_summary
        }), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun strengthLabel(strength: GlassStrength): String = stringResource(when (strength) {
    GlassStrength.LIGHT -> R.string.settings_glass_strength_light
    GlassStrength.STANDARD -> R.string.settings_glass_strength_standard
    GlassStrength.STRONG -> R.string.settings_glass_strength_strong
    GlassStrength.CUSTOM -> R.string.settings_glass_strength_custom
})

/**
 * Saves the appearance one change at a time for a page, and says whether the last change failed. A change made while
 * one is being saved waits and is saved after it, the latest one only: a slider let go twice in quick succession
 * keeps where it was let go the second time.
 */
@Stable
internal class AppearanceSaver(private val scope: CoroutineScope,
    private val onChange: State<suspend (AppearanceSettings) -> Boolean>) {
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var waiting: AppearanceSettings? = null

    /** Saves [next] unless it is [current] already. */
    fun save(current: AppearanceSettings, next: AppearanceSettings) {
        if (next == current && !busy) return
        if (busy) {
            waiting = next
            return
        }
        busy = true
        failed = false
        scope.launch {
            var change: AppearanceSettings? = next
            try {
                while (change != null) {
                    failed = !onChange.value(change)
                    change = waiting.also { waiting = null }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                waiting = null
                busy = false
            }
        }
    }
}

@Composable
internal fun rememberAppearanceSaver(onChange: suspend (AppearanceSettings) -> Boolean): AppearanceSaver {
    val scope = rememberCoroutineScope()
    val latest = rememberUpdatedState(onChange)
    return remember(scope) { AppearanceSaver(scope, latest) }
}

/** One theme to choose: its picture over its name; the whole column selects it. */
@Composable
private fun ThemeOption(mode: AppThemeMode, selected: Boolean, enabled: Boolean, modifier: Modifier,
    onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .testTag("theme-option-${mode.name}"), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        ThemePreview(when (mode) {
            AppThemeMode.SYSTEM -> null
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
        }, selected, Modifier.fillMaxWidth())
        Text(themeLabel(mode), style = MaterialTheme.typography.bodyMedium,
            color = if (selected) colors.onSurface else colors.onSurfaceVariant)
    }
}

@Composable
internal fun themeLabel(mode: AppThemeMode): String = stringResource(when (mode) {
    AppThemeMode.SYSTEM -> R.string.settings_theme_system
    AppThemeMode.DARK -> R.string.settings_theme_dark
    AppThemeMode.LIGHT -> R.string.settings_theme_light
})

/** The summary on the settings home: the theme, then the glass as chosen. */
@Composable
internal fun appearanceSummary(settings: AppearanceSettings): String {
    val effect = stringResource(when {
        !settings.liquidGlass -> R.string.settings_appearance_effect_classic
        settings.pageGlow -> R.string.settings_appearance_effect_glow
        else -> R.string.settings_appearance_effect_liquid
    })
    return "${themeLabel(settings.theme)} · $effect"
}
