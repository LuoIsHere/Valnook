package dev.valnook.domain

import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sqrt

class GlassTuningTest {
    private val presets = listOf(GlassTuning.LIGHT, GlassTuning.STANDARD, GlassTuning.STRONG)

    @Test fun every_preset_value_is_in_range_and_on_a_slider_step() {
        presets.forEach { preset ->
            GlassParameter.entries.forEach { parameter ->
                val value = preset[parameter]
                assertTrue("$parameter $value", value in parameter.min..parameter.max)
                assertEquals("$parameter $value", value, parameter.snap(value), 1e-4f)
            }
        }
    }

    @Test fun keys_are_unique_and_ranges_are_whole_steps() {
        assertEquals(GlassParameter.entries.size, GlassParameter.entries.map { it.key }.toSet().size)
        GlassParameter.entries.forEach { parameter ->
            val steps = (parameter.max - parameter.min) / parameter.step
            assertEquals("$parameter", Math.round(steps).toFloat(), steps, 1e-3f)
            assertEquals(parameter.max, parameter.snap(parameter.max + 1f), 1e-4f)
            assertEquals(parameter.min, parameter.snap(Float.NaN), 0f)
        }
    }

    @Test fun values_out_of_range_are_brought_within_it_and_missing_ones_take_the_fallback() {
        val tuning = GlassTuning.of { parameter ->
            when (parameter) {
                GlassParameter.HOLD_SCALE -> 9f
                GlassParameter.BLUR_RADIUS -> -4f
                GlassParameter.TINT -> Float.NaN
                else -> null
            }
        }
        assertEquals(GlassParameter.HOLD_SCALE.max, tuning[GlassParameter.HOLD_SCALE])
        assertEquals(GlassParameter.BLUR_RADIUS.min, tuning[GlassParameter.BLUR_RADIUS])
        assertEquals(GlassParameter.TINT.min, tuning[GlassParameter.TINT])
        assertEquals(GlassTuning.STANDARD[GlassParameter.REFRACTION], tuning[GlassParameter.REFRACTION])
        assertEquals(GlassParameter.PRESS_SCALE.max,
            GlassTuning.STANDARD.with(GlassParameter.PRESS_SCALE, 5f)[GlassParameter.PRESS_SCALE])
    }

    /**
     * Whatever is set, a motion overshoots by about a quarter at most and settles within about a second: the lowest
     * damping and stiffness bound both. The indicator's spring has unit mass; the drop's shape uses stiffness 300.
     */
    @Test fun the_softest_springs_still_settle_soon() {
        fun overshoot(damping: Float) = exp(-PI * damping / sqrt(1.0 - damping * damping))
        fun settle(damping: Float, stiffness: Float) = 4.0 / (damping * sqrt(stiffness.toDouble()))
        val indicatorDamping = GlassParameter.INDICATOR_DAMPING.min
        assertTrue(overshoot(indicatorDamping) <= 0.26)
        assertTrue(settle(indicatorDamping, GlassParameter.INDICATOR_STIFFNESS.min) <= 1.0)
        assertTrue(settle(GlassParameter.DEFORM_DAMPING.min, 300f) <= 1.0)
    }

    @Test fun custom_values_are_used_only_for_custom_and_kept_across_switches() {
        val custom = GlassTuning.STANDARD.with(GlassParameter.REFRACTION, 3f)
        assertEquals(GlassTuning.STANDARD, AppearanceSettings().glassTuning)
        assertNull(AppearanceSettings().customGlass)
        // Never tuned: tuning starts from the strength in use, and Custom shows the standard values.
        assertEquals(GlassTuning.STRONG, AppearanceSettings(glassStrength = GlassStrength.STRONG).customStart)
        assertEquals(GlassTuning.STANDARD, AppearanceSettings(glassStrength = GlassStrength.CUSTOM).glassTuning)
        val strong = AppearanceSettings(glassStrength = GlassStrength.STRONG, customGlass = custom)
        assertEquals(GlassTuning.STRONG, strong.glassTuning)
        assertEquals(custom, strong.customStart)
        assertEquals(custom, strong.copy(glassStrength = GlassStrength.CUSTOM).glassTuning)
    }
}
