package dev.valnook.feature.settings

import dev.valnook.designsystem.GlassLimit
import dev.valnook.designsystem.GlassStyle

/** Device appearance preference, independent of the active ledger or demo session. */
enum class AppThemeMode { SYSTEM, DARK, LIGHT }

/**
 * How this device draws the app. Kept on the device, outside backups, ledgers and the demo, so restoring a backup or
 * switching to the demo never changes it.
 */
data class AppearanceSettings(
    val theme: AppThemeMode = AppThemeMode.SYSTEM,
    /** Liquid glass for the bars and buttons over the page; off is the classic look. */
    val liquidGlass: Boolean = true,
    /** Soft lights in the page background. Shown and used only with [liquidGlass]. */
    val pageGlow: Boolean = false,
    /** Draw the classic look while battery saver is on. */
    val classicOnPowerSave: Boolean = true,
) {
    /** The style drawn under [limits]: the user's choice unless the device asks for the classic look. */
    fun glassStyle(limits: Set<GlassLimit>): GlassStyle = when {
        !liquidGlass -> GlassStyle.Classic
        GlassLimit.Contrast in limits -> GlassStyle.Classic
        GlassLimit.PowerSave in limits && classicOnPowerSave -> GlassStyle.Classic
        else -> GlassStyle.Liquid
    }

    companion object {
        /** The look before liquid glass existed, for screens and tests that do not follow the user's choice. */
        val Classic = AppearanceSettings(liquidGlass = false)
    }
}
