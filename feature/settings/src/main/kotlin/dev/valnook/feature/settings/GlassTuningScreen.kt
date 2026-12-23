package dev.valnook.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.AnimatedGlassDialog
import dev.valnook.designsystem.DialogCard
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.LiquidGlassPreview
import dev.valnook.designsystem.LocalPageTopSpace
import dev.valnook.designsystem.RadioRow
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SyncTopBarScrolled
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassParameterGroup
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
import dev.valnook.domain.model.NavigationItemId
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Settings -> Appearance -> Advanced settings: every value of the liquid glass on a slider, under a preview that stays
 * in view. A slider moves the preview as it moves; let go, the value is saved as Custom's and the whole app takes it.
 * Tuning starts from Custom's values, or from the strength in use if Custom was never tuned. [onChange] saves as on
 * the appearance page.
 */
@Composable
fun GlassTuningScreen(settings: AppearanceSettings, onChange: suspend (AppearanceSettings) -> Boolean) {
    val saver = rememberAppearanceSaver(onChange)
    val start = settings.customStart
    var draft by remember { mutableStateOf(start) }
    // The values last handed to the saver: their own save coming back leaves a slider being moved alone.
    var kept by remember { mutableStateOf(start) }
    var restoring by remember { mutableStateOf(false) }
    // Values saved elsewhere, such as by a restore, replace what is shown.
    LaunchedEffect(start) {
        if (start != kept) {
            kept = start
            draft = start
        }
    }
    val keep: (GlassTuning) -> Unit = { tuning ->
        kept = tuning
        draft = tuning
        saver.save(settings, settings.copy(glassStrength = GlassStrength.CUSTOM, customGlass = tuning))
    }
    val tabs = PreviewTabs.map { navigationIcon(it) to navigationLabel(it) }
    // The preview stays pinned under the top bar, so slider scrolling must not frost empty space above it.
    SyncTopBarScrolled { false }
    Column(Modifier.fillMaxSize().padding(top = LocalPageTopSpace.current).testTag("glass-tuning")) {
        LiquidGlassPreview(draft, tabs, stringResource(R.string.settings_glass_preview),
            Modifier.padding(start = Space.cardInset, top = Space.sm, end = Space.cardInset).fillMaxWidth()
                .height(PREVIEW_HEIGHT))
        // The page's top space is above the preview already; the list keeps only the bottom one.
        val bottom = pageContentPadding().calculateBottomPadding()
        LazyColumn(Modifier.weight(1f).testTag("glass-tuning-list"), contentPadding = PaddingValues(start = Space.cardInset, top = Space.sm,
            end = Space.cardInset, bottom = bottom), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            item {
                Note(stringResource(R.string.settings_glass_preview_hint), "glass-preview-hint")
            }
            if (settings.glassStrength != GlassStrength.CUSTOM) item {
                Note(stringResource(R.string.settings_glass_advanced_preset_note, strengthLabel(settings.glassStrength)),
                    "glass-preset-note", MaterialTheme.colorScheme.primary)
            }
            if (saver.failed) item {
                Note(stringResource(R.string.settings_appearance_save_failed), "appearance-save-failed",
                    MaterialTheme.colorScheme.error)
            }
            GlassParameterGroup.entries.forEach { group ->
                item { SettingsSectionTitle(stringResource(groupTitle(group))) }
                item {
                    GlassCard {
                        GlassParameter.entries.filter { it.group == group }.forEachIndexed { index, parameter ->
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = Space.cardInset))
                            ParameterSlider(parameter, draft[parameter], { draft = draft.with(parameter, it) },
                                { keep(draft) })
                        }
                    }
                }
            }
            item {
                GlassCard {
                    SettingEntry(stringResource(R.string.settings_glass_restore),
                        stringResource(R.string.settings_glass_restore_summary), { restoring = true },
                        Modifier.testTag("glass-restore"), titleStyle = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
    RestoreDialog(restoring, onDismiss = { restoring = false }) { preset ->
        restoring = false
        GlassTuning.preset(preset)?.let(keep)
    }
}

/** One value: its name and what it does, the value as it reads, and the slider, which moves by the value's step. */
@Composable
private fun ParameterSlider(parameter: GlassParameter, value: Float, onChange: (Float) -> Unit, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text = parameterText(parameter)
    val name = stringResource(text.name)
    val shown = valueText(parameter, value)
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.cardInset, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(shown, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant)
        }
        Text(stringResource(text.summary), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Slider(value, { onChange(parameter.snap(it)) },
            Modifier.fillMaxWidth().testTag("glass-param-${parameter.key}").semantics {
                contentDescription = name
                stateDescription = shown
            }, valueRange = parameter.min..parameter.max, onValueChangeFinished = onDone)
    }
}

/** Asks which preset Custom's values go back to, Standard first chosen; Restore sets them. */
@Composable
private fun RestoreDialog(visible: Boolean, onDismiss: () -> Unit, onRestore: (GlassStrength) -> Unit) {
    var chosen by remember(visible) { mutableStateOf(GlassStrength.STANDARD) }
    AnimatedGlassDialog(visible, onDismiss) {
        DialogCard(stringResource(R.string.settings_glass_restore), Modifier.testTag("glass-restore-dialog"), buttons = {
            ValnookTextButton(stringResource(dev.valnook.core.designsystem.R.string.cancel), onDismiss)
            ValnookTextButton(stringResource(R.string.settings_glass_restore_confirm), { onRestore(chosen) },
                Modifier.testTag("glass-restore-confirm"))
        }) {
            Text(stringResource(R.string.settings_glass_restore_message), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.selectableGroup()) {
                Presets.forEach { preset ->
                    RadioRow(strengthLabel(preset), preset == chosen, { chosen = preset },
                        Modifier.testTag("glass-restore-${preset.name}"))
                }
            }
        }
    }
}

private class ParameterText(val name: Int, val summary: Int)

private fun parameterText(parameter: GlassParameter): ParameterText = when (parameter) {
    GlassParameter.BLUR_RADIUS -> ParameterText(R.string.settings_glass_param_blur_radius,
        R.string.settings_glass_param_blur_radius_summary)
    GlassParameter.TINT -> ParameterText(R.string.settings_glass_param_tint, R.string.settings_glass_param_tint_summary)
    GlassParameter.CLEAR_RIM -> ParameterText(R.string.settings_glass_param_clear_rim,
        R.string.settings_glass_param_clear_rim_summary)
    GlassParameter.REFRACTION -> ParameterText(R.string.settings_glass_param_refraction,
        R.string.settings_glass_param_refraction_summary)
    GlassParameter.DISPERSION -> ParameterText(R.string.settings_glass_param_dispersion,
        R.string.settings_glass_param_dispersion_summary)
    GlassParameter.HIGHLIGHT -> ParameterText(R.string.settings_glass_param_highlight,
        R.string.settings_glass_param_highlight_summary)
    GlassParameter.INNER_SHADOW -> ParameterText(R.string.settings_glass_param_inner_shadow,
        R.string.settings_glass_param_inner_shadow_summary)
    GlassParameter.TOUCH_LIGHT -> ParameterText(R.string.settings_glass_param_touch_light,
        R.string.settings_glass_param_touch_light_summary)
    GlassParameter.INDICATOR_DAMPING -> ParameterText(R.string.settings_glass_param_indicator_damping,
        R.string.settings_glass_param_indicator_damping_summary)
    GlassParameter.INDICATOR_STIFFNESS -> ParameterText(R.string.settings_glass_param_indicator_stiffness,
        R.string.settings_glass_param_indicator_stiffness_summary)
    GlassParameter.FOLLOW_STIFFNESS -> ParameterText(R.string.settings_glass_param_follow_stiffness,
        R.string.settings_glass_param_follow_stiffness_summary)
    GlassParameter.HOLD_SCALE -> ParameterText(R.string.settings_glass_param_hold_scale,
        R.string.settings_glass_param_hold_scale_summary)
    GlassParameter.STRETCH -> ParameterText(R.string.settings_glass_param_stretch,
        R.string.settings_glass_param_stretch_summary)
    GlassParameter.DEFORM_DAMPING -> ParameterText(R.string.settings_glass_param_deform_damping,
        R.string.settings_glass_param_deform_damping_summary)
    GlassParameter.PRESS_SCALE -> ParameterText(R.string.settings_glass_param_press_scale,
        R.string.settings_glass_param_press_scale_summary)
}

/** The value as it reads: lengths in dp, shares as percentages, ratios and stiffness as numbers, scales as times. */
@Composable
private fun valueText(parameter: GlassParameter, value: Float): String = when (parameter) {
    GlassParameter.BLUR_RADIUS, GlassParameter.REFRACTION ->
        stringResource(R.string.settings_glass_value_dp, fixed(value, if (value % 1f == 0f) 0 else 1))
    GlassParameter.TINT, GlassParameter.CLEAR_RIM, GlassParameter.DISPERSION, GlassParameter.HIGHLIGHT,
    GlassParameter.INNER_SHADOW, GlassParameter.TOUCH_LIGHT, GlassParameter.STRETCH ->
        stringResource(R.string.settings_glass_value_percent, fixed(value * 100f, 0))
    GlassParameter.INDICATOR_DAMPING, GlassParameter.DEFORM_DAMPING -> fixed(value, 2)
    GlassParameter.INDICATOR_STIFFNESS, GlassParameter.FOLLOW_STIFFNESS -> fixed(value, 0)
    GlassParameter.HOLD_SCALE, GlassParameter.PRESS_SCALE ->
        stringResource(R.string.settings_glass_value_times, fixed(value, 2))
}

/** [value], which is never negative here, with [digits] decimals, rounded half up. */
internal fun fixed(value: Float, digits: Int): String {
    val unit = 10.0.pow(digits).toLong()
    val scaled = (value.toDouble() * unit).roundToLong()
    if (digits == 0) return scaled.toString()
    return "${scaled / unit}.${abs(scaled % unit).toString().padStart(digits, '0')}"
}

@StringRes
private fun groupTitle(group: GlassParameterGroup): Int = when (group) {
    GlassParameterGroup.MATERIAL -> R.string.settings_glass_material
    GlassParameterGroup.MOTION -> R.string.settings_glass_motion
}

private val Presets = listOf(GlassStrength.LIGHT, GlassStrength.STANDARD, GlassStrength.STRONG)

/** The preview's bar: four pages, as a bar commonly holds. */
private val PreviewTabs = listOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS, NavigationItemId.STATISTICS,
    NavigationItemId.SETTINGS)

private val PREVIEW_HEIGHT = 216.dp
