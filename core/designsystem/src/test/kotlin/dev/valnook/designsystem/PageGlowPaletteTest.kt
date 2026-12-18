package dev.valnook.designsystem

import dev.valnook.domain.model.GlassTuning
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

    @Test fun negative_amounts_on_the_page_keep_their_contrast_on_every_light() {
        // ValnookTheme's red, for losses and debts, written on the page itself in the accounts list.
        listOf(Triple(PageGlowPalette.light, lightPage, 0xFFC62828), Triple(PageGlowPalette.dark, darkPage, 0xFFFF737D))
            .forEach { (lights, page, red) ->
                lights.forEach { light ->
                    val glow = mix(channels(page), channels(light.color), PageGlowPalette.STRENGTH.toDouble())
                    val onPage = contrast(glow, channels(red))
                    assertTrue("red on the light ${light.color.toString(16)}: $onPage", onPage >= 4.5)
                }
            }
    }

    @Test fun the_weakest_text_keeps_its_contrast_on_a_liquid_card_over_every_light() {
        val spec = LiquidGlassSpec.of(GlassTuning.STANDARD)
        fun checkCard(name: String, lights: List<PageGlowPalette.Light>, page: Long, text: Long, tint: Long,
            tintAlpha: Float, sheen: Float, floor: Float, ceiling: Float) {
            // The centre of each light, and the plain page, where the card is nearly solid.
            val unders = lights.map {
                mix(channels(page), channels(it.color), PageGlowPalette.STRENGTH.toDouble()) to tintAlpha
            } + listOf(channels(page) to LiquidCardSpec.PLAIN_TINT)
            unders.forEach { (under, alpha) ->
                val toned = LiquidGlassTone.apply(FloatArray(3) { under[it].toFloat() }, LiquidCardSpec.SATURATION,
                    FloatArray(3) { channels(tint)[it].toFloat() }, alpha, floor, ceiling)
                // The sheen at its strongest, at the top of the card.
                val card = mix(DoubleArray(3) { toned[it].toDouble() }, doubleArrayOf(1.0, 1.0, 1.0), sheen.toDouble())
                val onCard = contrast(card, channels(text))
                assertTrue("$name text on a liquid card: $onCard", onCard >= 4.5)
            }
        }
        checkCard("light", PageGlowPalette.light, lightPage, lightText, 0xFFFFFFFF, LiquidCardSpec.LIGHT_TINT,
            LiquidCardSpec.LIGHT_SHEEN, spec.lightFloor, 1f)
        // The dark card's tint is the theme's low container colour, the ordinary card's own.
        checkCard("dark", PageGlowPalette.dark, darkPage, darkText, darkCard, LiquidCardSpec.DARK_TINT,
            LiquidCardSpec.DARK_SHEEN, 0f, spec.darkCeiling)
    }

    @Test fun both_themes_place_their_lights_alike() {
        // One picture in two palettes: changing the theme must not move the lights.
        PageGlowPalette.light.zip(PageGlowPalette.dark).forEach { (light, dark) ->
            assertTrue(light.x == dark.x && light.y == dark.y && light.radius == dark.radius)
        }
    }
}
