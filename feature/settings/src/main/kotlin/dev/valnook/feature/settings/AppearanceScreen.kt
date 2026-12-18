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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassStyle
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.ThemePreview
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.designsystem.rememberGlassLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Settings -> Appearance: the theme, and how the glass is drawn. [onChange] saves a whole new [AppearanceSettings] and
 * says whether it was saved; a new theme restarts the screen, anything else shows at once.
 */
@Composable
fun AppearanceScreen(settings: AppearanceSettings, onChange: suspend (AppearanceSettings) -> Boolean) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val save: (AppearanceSettings) -> Unit = { next ->
        if (!busy && next != settings) scope.launch {
            busy = true
            failed = false
            try {
                failed = !onChange(next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    val limits = rememberGlassLimits()
    // Why a chosen liquid glass is drawn as the classic one now; null while it is drawn as chosen.
    val paused = if (!settings.liquidGlass || settings.glassStyle(limits) == GlassStyle.Liquid) null
        else stringResource(if (GlassLimit.Contrast in limits) R.string.settings_glass_paused_contrast
            else R.string.settings_glass_paused_power)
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
        if (failed) item {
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
                // Kept in place while liquid glass is off, so the page does not shift when it is turned on.
                SwitchRow(stringResource(R.string.settings_page_glow), settings.pageGlow,
                    { save(settings.copy(pageGlow = it)) }, Modifier.testTag("appearance-glow"),
                    summary = stringResource(if (settings.liquidGlass) R.string.settings_page_glow_summary
                        else R.string.settings_page_glow_needs_liquid),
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
