package dev.valnook.feature.settings

import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassStyle
import dev.valnook.domain.model.AppearanceSettings

/** The style drawn under [limits]: the user's choice unless the device asks for the classic look. */
fun AppearanceSettings.glassStyle(limits: Set<GlassLimit>): GlassStyle = when {
    !liquidGlass -> GlassStyle.Classic
    GlassLimit.Contrast in limits -> GlassStyle.Classic
    GlassLimit.PowerSave in limits && classicOnPowerSave -> GlassStyle.Classic
    else -> GlassStyle.Liquid
}
