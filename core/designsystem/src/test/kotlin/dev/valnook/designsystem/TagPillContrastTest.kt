package dev.valnook.designsystem

import androidx.compose.ui.graphics.Color
import dev.valnook.domain.model.BillColors
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class TagPillContrastTest {
    private fun luminance(color: Color): Double {
        fun channel(value: Float) = if (value <= 0.04045f) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (light, dark) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (light + 0.05) / (dark + 0.05)
    }

    /** A tag's name reads at the WCAG AA ratio for body text on every colour, in both themes. */
    @Test fun every_tag_colour_keeps_its_name_readable_in_both_themes() {
        BillColors.keys.forEach { key ->
            val (light, dark) = billColorShades(key)
            listOf(false to light, true to dark).forEach { (isDark, shade) ->
                val fill = tagPillFill(shade, isDark)
                assertTrue("$key dark=$isDark", fill.alpha == 1f)
                val ratio = contrast(tagPillText(isDark), fill)
                assertTrue("$key dark=$isDark: $ratio", ratio >= 4.5)
            }
        }
    }
}
