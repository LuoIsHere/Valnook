package dev.valnook.domain.model

import kotlinx.coroutines.flow.StateFlow

/** Device appearance preference, independent of the active ledger or demo session. */
enum class AppThemeMode { SYSTEM, DARK, LIGHT }

/** How strongly the liquid glass is drawn: one of three presets, or the user's own values. */
enum class GlassStrength { LIGHT, STANDARD, STRONG, CUSTOM }

/** The two groups the tunable values of the liquid glass fall into. */
enum class GlassParameterGroup { MATERIAL, MOTION }

/**
 * One value of the liquid glass that can be tuned, with its range and the step it moves by. [key] names it in storage
 * and in backups and never changes. Lengths are in dp; the other values have no unit.
 *
 * The ranges are the promise that any combination is safe: text on the glass keeps its contrast whatever the material
 * values are (the luminance limits that keep it are not tunable), and the springs come to rest within about a second
 * with at most about a quarter of overshoot.
 */
enum class GlassParameter(val key: String, val min: Float, val max: Float, val step: Float,
    val group: GlassParameterGroup) {
    /** How far the page is blurred under the glass, in dp. */
    BLUR_RADIUS("blur_radius", 0f, 16f, 0.5f, GlassParameterGroup.MATERIAL),
    /** How far the glass's own colour covers the page in the light themes; the dark ones add a little. */
    TINT("tint", 0f, 0.40f, 0.01f, GlassParameterGroup.MATERIAL),
    /** How far the rim, where nothing is written, lets the page through untinted, 0 to 1. */
    CLEAR_RIM("clear_rim", 0f, 1f, 0.05f, GlassParameterGroup.MATERIAL),
    /** How far the page is bent at the rim, in dp. */
    REFRACTION("refraction", 0f, 32f, 1f, GlassParameterGroup.MATERIAL),
    /** How far the colours part at the rim, as a share of the bend. */
    DISPERSION("dispersion", 0f, 0.20f, 0.01f, GlassParameterGroup.MATERIAL),
    /** The strength of the light along the rim. */
    HIGHLIGHT("highlight", 0f, 1.5f, 0.05f, GlassParameterGroup.MATERIAL),
    /** The depth of the shade inside the lower rim. */
    INNER_SHADOW("inner_shadow", 0f, 0.30f, 0.01f, GlassParameterGroup.MATERIAL),
    /** The light under a finger on the glass. */
    TOUCH_LIGHT("touch_light", 0f, 0.50f, 0.01f, GlassParameterGroup.MATERIAL),
    /** The damping ratio of an indicator going to its place. */
    INDICATOR_DAMPING("indicator_damping", 0.40f, 1f, 0.01f, GlassParameterGroup.MOTION),
    /** The stiffness of an indicator going to its place. */
    INDICATOR_STIFFNESS("indicator_stiffness", 200f, 1000f, 10f, GlassParameterGroup.MOTION),
    /** The stiffness with which a held indicator follows the finger; the top of the range is all but rigid. */
    FOLLOW_STIFFNESS("follow_stiffness", 300f, 3000f, 50f, GlassParameterGroup.MOTION),
    /** How far a held indicator swells. */
    HOLD_SCALE("hold_scale", 1f, 1.30f, 0.01f, GlassParameterGroup.MOTION),
    /** How far a fast indicator stretches at most, as a share of its width. */
    STRETCH("stretch", 0f, 0.35f, 0.01f, GlassParameterGroup.MOTION),
    /** The damping ratio of an indicator's shape coming back after it stretched or swelled. */
    DEFORM_DAMPING("deform_damping", 0.25f, 1f, 0.01f, GlassParameterGroup.MOTION),
    /** How far a glass button swells under the finger. */
    PRESS_SCALE("press_scale", 1f, 1.20f, 0.01f, GlassParameterGroup.MOTION);

    /** [value] within the range; a value that is not a number takes the bottom of it. */
    fun clamp(value: Float): Float = if (value.isNaN()) min else value.coerceIn(min, max)

    /** The value of the range's step nearest to [value]. */
    fun snap(value: Float): Float = clamp(min + kotlin.math.round((clamp(value) - min) / step) * step)
}

/**
 * A value for every [GlassParameter], each within its range. Built only from whole sets: a missing value takes the
 * one of another tuning, so a tuning saved before a parameter existed still has every value.
 */
class GlassTuning private constructor(private val values: FloatArray) {
    operator fun get(parameter: GlassParameter): Float = values[parameter.ordinal]

    /** This tuning with [parameter] set to [value], brought into its range. */
    fun with(parameter: GlassParameter, value: Float): GlassTuning =
        GlassTuning(values.copyOf().also { it[parameter.ordinal] = parameter.clamp(value) })

    override fun equals(other: Any?): Boolean = other is GlassTuning && values.contentEquals(other.values)
    override fun hashCode(): Int = values.contentHashCode()
    override fun toString(): String = GlassParameter.entries.joinToString(prefix = "GlassTuning(", postfix = ")") {
        "${it.key}=${this[it]}"
    }

    companion object {
        /** A tuning with [value] for each parameter; where it gives none, [fallback]'s. Values are brought into range. */
        fun of(fallback: GlassTuning = STANDARD, value: (GlassParameter) -> Float?): GlassTuning =
            GlassTuning(FloatArray(GlassParameter.entries.size) { index ->
                val parameter = GlassParameter.entries[index]
                parameter.clamp(value(parameter) ?: fallback[parameter])
            })

        private fun preset(vararg values: Pair<GlassParameter, Float>): GlassTuning {
            val map = values.toMap()
            require(map.keys == GlassParameter.entries.toSet()) { "A preset sets every parameter" }
            return GlassTuning(FloatArray(GlassParameter.entries.size) { index ->
                GlassParameter.entries[index].let { it.clamp(map.getValue(it)) }
            })
        }

        /** Restrained: little bend and colour at the rim, and springs that barely overshoot. */
        val LIGHT = preset(
            GlassParameter.BLUR_RADIUS to 7.5f, GlassParameter.TINT to 0.18f, GlassParameter.CLEAR_RIM to 0.45f,
            GlassParameter.REFRACTION to 12f, GlassParameter.DISPERSION to 0.03f, GlassParameter.HIGHLIGHT to 0.75f,
            GlassParameter.INNER_SHADOW to 0.04f, GlassParameter.TOUCH_LIGHT to 0.12f,
            GlassParameter.INDICATOR_DAMPING to 0.78f, GlassParameter.INDICATOR_STIFFNESS to 500f,
            GlassParameter.FOLLOW_STIFFNESS to 3000f, GlassParameter.HOLD_SCALE to 1.10f, GlassParameter.STRETCH to 0.10f,
            GlassParameter.DEFORM_DAMPING to 0.62f, GlassParameter.PRESS_SCALE to 1.04f)

        /** The default: a clear rim that bends the page, and springs with a visible give. */
        val STANDARD = preset(
            GlassParameter.BLUR_RADIUS to 4.5f, GlassParameter.TINT to 0.10f, GlassParameter.CLEAR_RIM to 0.75f,
            GlassParameter.REFRACTION to 22f, GlassParameter.DISPERSION to 0.08f, GlassParameter.HIGHLIGHT to 1f,
            GlassParameter.INNER_SHADOW to 0.10f, GlassParameter.TOUCH_LIGHT to 0.25f,
            GlassParameter.INDICATOR_DAMPING to 0.62f, GlassParameter.INDICATOR_STIFFNESS to 380f,
            GlassParameter.FOLLOW_STIFFNESS to 1500f, GlassParameter.HOLD_SCALE to 1.16f, GlassParameter.STRETCH to 0.22f,
            GlassParameter.DEFORM_DAMPING to 0.42f, GlassParameter.PRESS_SCALE to 1.08f)

        /** Pronounced: the clearest rim, the strongest bend and light, and the most give. */
        val STRONG = preset(
            GlassParameter.BLUR_RADIUS to 2.0f, GlassParameter.TINT to 0.03f, GlassParameter.CLEAR_RIM to 1.00f,
            GlassParameter.REFRACTION to 30f, GlassParameter.DISPERSION to 0.14f, GlassParameter.HIGHLIGHT to 1.30f,
            GlassParameter.INNER_SHADOW to 0.16f, GlassParameter.TOUCH_LIGHT to 0.35f,
            GlassParameter.INDICATOR_DAMPING to 0.68f, GlassParameter.INDICATOR_STIFFNESS to 340f,
            GlassParameter.FOLLOW_STIFFNESS to 900f, GlassParameter.HOLD_SCALE to 1.22f, GlassParameter.STRETCH to 0.28f,
            GlassParameter.DEFORM_DAMPING to 0.52f, GlassParameter.PRESS_SCALE to 1.12f)

        /** The preset of [strength]; null for [GlassStrength.CUSTOM], whose values are the user's. */
        fun preset(strength: GlassStrength): GlassTuning? = when (strength) {
            GlassStrength.LIGHT -> LIGHT
            GlassStrength.STANDARD -> STANDARD
            GlassStrength.STRONG -> STRONG
            GlassStrength.CUSTOM -> null
        }
    }
}

/**
 * How this device draws the app. Kept on the device, outside the ledgers and the demo, so switching to the demo never
 * changes it; a backup carries it, and restoring one brings it back.
 */
data class AppearanceSettings(
    val theme: AppThemeMode = AppThemeMode.SYSTEM,
    /** Liquid glass for the bars and buttons over the page; off is the classic look. */
    val liquidGlass: Boolean = true,
    /** Soft lights in the page background. Shown and used only with [liquidGlass]. */
    val pageGlow: Boolean = false,
    /** Draw the classic look while battery saver is on. */
    val classicOnPowerSave: Boolean = true,
    /** How strongly the liquid glass is drawn. */
    val glassStrength: GlassStrength = GlassStrength.STANDARD,
    /**
     * The values of [GlassStrength.CUSTOM], kept while another strength is chosen. Null until first tuned: tuning
     * then starts from the strength chosen at the time.
     */
    val customGlass: GlassTuning? = null,
) {
    /** The values the liquid glass is drawn with. */
    val glassTuning: GlassTuning get() = GlassTuning.preset(glassStrength) ?: customGlass ?: GlassTuning.STANDARD

    /** Where tuning by hand starts: the values tuned before, else those in use now. */
    val customStart: GlassTuning get() = customGlass ?: glassTuning

    companion object {
        /** The look before liquid glass existed, for screens and tests that do not follow the user's choice. */
        val Classic = AppearanceSettings(liquidGlass = false)
    }
}

/** Where this device keeps its [AppearanceSettings]. */
interface AppearanceStore {
    /** The saved settings, updated on every save, including one made by restoring a backup. */
    val settings: StateFlow<AppearanceSettings>

    /** Saves [next]; true once it is saved and [settings] holds it. */
    suspend fun save(next: AppearanceSettings): Boolean
}
