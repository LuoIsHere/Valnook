package dev.valnook.data.portability

import dev.valnook.domain.model.AppThemeMode
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import org.json.JSONObject

/**
 * This device's appearance in `preferences/appearance.json`, from data schema 21: the theme, the glass switches, the
 * glass strength and Custom's values. They sit beside the data's own appearance keys (language, colours, navigation)
 * but are not data: a restore puts them back on the device once it has committed. Custom's values are strings, as
 * numbers are elsewhere in the archive, keyed by [GlassParameter.key]; null when Custom was never tuned.
 */
internal object BackupAppearance {
    const val SINCE = 21
    private const val THEME = "theme"
    private const val LIQUID_GLASS = "liquidGlass"
    private const val PAGE_GLOW = "pageGlow"
    private const val CLASSIC_ON_POWER_SAVE = "classicOnPowerSave"
    private const val GLASS_STRENGTH = "glassStrength"
    private const val CUSTOM_GLASS = "customGlass"

    val keys = setOf(THEME, LIQUID_GLASS, PAGE_GLOW, CLASSIC_ON_POWER_SAVE, GLASS_STRENGTH, CUSTOM_GLASS)

    fun write(into: JSONObject, settings: AppearanceSettings) {
        into.put(THEME, settings.theme.name)
        into.put(LIQUID_GLASS, settings.liquidGlass)
        into.put(PAGE_GLOW, settings.pageGlow)
        into.put(CLASSIC_ON_POWER_SAVE, settings.classicOnPowerSave)
        into.put(GLASS_STRENGTH, settings.glassStrength.name)
        into.put(CUSTOM_GLASS, settings.customGlass?.let { tuning ->
            JSONObject().apply { GlassParameter.entries.forEach { put(it.key, tuning[it].toString()) } }
        } ?: JSONObject.NULL)
    }

    /**
     * Reads what [write] wrote, from the parsed file. Every key must be there and of its kind; a value outside its
     * parameter's range is brought within it, as the device's own store does.
     */
    fun read(map: Map<*, *>): AppearanceSettings {
        val custom = map[CUSTOM_GLASS]?.let { value ->
            val values = value as? Map<*, *> ?: invalid()
            if (values.keys != GlassParameter.entries.map { it.key }.toSet()) invalid()
            GlassTuning.of { parameter ->
                (values[parameter.key] as? String)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: invalid()
            }
        }
        return AppearanceSettings(
            theme = enumOf<AppThemeMode>(map[THEME]),
            liquidGlass = map[LIQUID_GLASS] as? Boolean ?: invalid(),
            pageGlow = map[PAGE_GLOW] as? Boolean ?: invalid(),
            classicOnPowerSave = map[CLASSIC_ON_POWER_SAVE] as? Boolean ?: invalid(),
            glassStrength = enumOf<GlassStrength>(map[GLASS_STRENGTH]),
            customGlass = custom,
        )
    }

    private inline fun <reified T : Enum<T>> enumOf(value: Any?): T =
        enumValues<T>().firstOrNull { it.name == value } ?: invalid()

    private fun invalid(): Nothing = throw PortabilityException(PortabilityErrorCode.INVALID_DATA)
}
