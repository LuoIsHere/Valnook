package dev.valnook.designsystem

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class PageGlowPaletteTest {
    // ValnookTheme: the page colour, the weakest text colour read on pages and cards, and the card's tint.
    private val lightPage = 0xFFF2F2F4
    private val darkPage = 0xFF111113
    private val lightText = 0xFF626269
    private val darkText = 0xFFA6A6AE
    private val lightCard = 0xFFF8F8FA
    private val darkCard = 0xFF1C1C1F

    private fun channels(color: Long) = DoubleArray(3) { ((color shr (16 - it * 8)) and 0xFF) / 255.0 }
    private fun mix(from: DoubleArray, to: DoubleArray, share: Double) = DoubleArray(3) { from[it] + (to[it] - from[it]) * share }

    private fun luminance(rgb: DoubleArray): Double {
        fun channel(value: Double) = if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(rgb[0]) + 0.7152 * channel(rgb[1]) + 0.0722 * channel(rgb[2])
    }

    private fun contrast(a: DoubleArray, b: DoubleArray): Double {
        val first = luminance(a)
        val second = luminance(b)
        return (maxOf(first, second) + 0.05) / (minOf(first, second) + 0.05)
    }

    private fun check(name: String, lights: List<PageGlowPalette.Light>, page: Long, text: Long, card: Long) {
        lights.forEach { light ->
            // Where lights overlap the colour lies between them, so the centre of each one is the far end.
            val glow = mix(channels(page), channels(light.color), PageGlowPalette.STRENGTH.toDouble())
            val onPage = contrast(glow, channels(text))
            val onCard = contrast(mix(glow, channels(card), PageGlowPalette.CARD_ALPHA.toDouble()), channels(text))
            assertTrue("$name text on the light ${light.color.toString(16)}: $onPage", onPage >= 4.5)
            assertTrue("$name text on a card over the light ${light.color.toString(16)}: $onCard", onCard >= 4.5)
        }
    }

    @Test fun the_weakest_text_keeps_its_contrast_on_every_light() {
        check("light", PageGlowPalette.light, lightPage, lightText, lightCard)
        check("dark", PageGlowPalette.dark, darkPage, darkText, darkCard)
    }

    @Test fun both_themes_place_their_lights_alike() {
        // One picture in two palettes: changing the theme must not move the lights.
        PageGlowPalette.light.zip(PageGlowPalette.dark).forEach { (light, dark) ->
            assertTrue(light.x == dark.x && light.y == dark.y && light.radius == dark.radius)
        }
    }
}
