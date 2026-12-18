package dev.valnook.designsystem

import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class LiquidGlassToneTest {
    private val spec = LiquidGlassSpec.of(GlassTuning.STANDARD)

    /** The glass at the standard strength and at both ends of the tint a user can set. */
    private val specs = listOf(GlassParameter.TINT.min, GlassParameter.TINT.max).map { tint ->
        LiquidGlassSpec.of(GlassTuning.STANDARD.with(GlassParameter.TINT, tint))
    } + spec
    // The themes' text colour on the glass, and the tint each theme gives it (ValnookTheme, LiquidGlass.kt).
    private val lightText = floatArrayOf(0x20 / 255f, 0x20 / 255f, 0x23 / 255f)
    private val darkText = floatArrayOf(0xF2 / 255f, 0xF2 / 255f, 0xF4 / 255f)
    private val lightTint = floatArrayOf(1f, 1f, 1f)
    private val darkTint = floatArrayOf(0x1C / 255f, 0x1C / 255f, 0x1F / 255f)

    private fun luminance(rgb: FloatArray): Double {
        fun channel(value: Float) = if (value <= 0.04045f) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(rgb[0]) + 0.7152 * channel(rgb[1]) + 0.0722 * channel(rgb[2])
    }

    private fun contrast(a: FloatArray, b: FloatArray): Double {
        val first = luminance(a)
        val second = luminance(b)
        return (maxOf(first, second) + 0.05) / (minOf(first, second) + 0.05)
    }

    private fun light(page: FloatArray, glass: LiquidGlassSpec = spec) =
        LiquidGlassTone.apply(page, glass.saturation, lightTint, glass.lightTint, glass.lightFloor, 1f)
    private fun dark(page: FloatArray, glass: LiquidGlassSpec = spec) =
        LiquidGlassTone.apply(page, glass.saturation, darkTint, glass.darkTint, 0f, glass.darkCeiling)

    /** Every page colour on a grid, the primaries and black and white among them. */
    private fun pages(): List<FloatArray> {
        val steps = (0..16).map { it / 16f }
        return steps.flatMap { r -> steps.flatMap { g -> steps.map { b -> floatArrayOf(r, g, b) } } }
    }

    @Test fun text_keeps_its_contrast_over_any_page() {
        var lowestLight = Double.MAX_VALUE
        var lowestDark = Double.MAX_VALUE
        specs.forEach { glass ->
            pages().forEach { page ->
                val name = "${page.joinToString()} at tint ${glass.lightTint}"
                val onLight = contrast(light(page, glass), lightText)
                val onDark = contrast(dark(page, glass), darkText)
                assertTrue("light glass over $name: $onLight", onLight >= 4.5)
                assertTrue("dark glass over $name: $onDark", onDark >= 4.5)
                lowestLight = minOf(lowestLight, onLight)
                lowestDark = minOf(lowestDark, onDark)
            }
        }
        println("lowest contrast: light $lowestLight, dark $lowestDark")
    }

    @Test fun a_page_in_the_themes_own_range_passes_nearly_unchanged() {
        // The limits act on the far end only: a light page under light glass and a dark page under dark glass keep
        // their place between the page and the tint, so the glass does not turn into a flat grey pane.
        val lightPage = floatArrayOf(0xF2 / 255f, 0xF2 / 255f, 0xF4 / 255f)
        val darkPage = floatArrayOf(0x11 / 255f, 0x11 / 255f, 0x13 / 255f)
        val onLight = light(lightPage)
        val onDark = dark(darkPage)
        for (channel in 0..2) {
            val lightMix = lightPage[channel] + (lightTint[channel] - lightPage[channel]) * spec.lightTint
            val darkMix = darkPage[channel] + (darkTint[channel] - darkPage[channel]) * spec.darkTint
            assertEquals(lightMix, onLight[channel], 0.02f)
            assertEquals(darkMix, onDark[channel], 0.02f)
        }
    }

    @Test fun brighter_pages_stay_brighter_under_the_glass() {
        val greys = (0..32).map { it / 32f }
        specs.forEach { spec ->
            listOf({ page: FloatArray -> light(page, spec) }, { page: FloatArray -> dark(page, spec) }).forEach { glass ->
                val seen = greys.map { luminance(glass(floatArrayOf(it, it, it))) }
                seen.zipWithNext().forEach { (below, above) -> assertTrue("$below then $above", above >= below - 1e-6) }
            }
        }
    }
}
