package dev.valnook.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp

private val PreviewShape = RoundedCornerShape(12.dp)

/**
 * A small picture of a page in one theme: [dark] true or false, or null for following the system, drawn light on the
 * left and dark on the right. Always in the theme it shows, whatever the current one is. Only the layout of a page:
 * a title, two cards and the navigation bar, with no glass, text or shadow. [selected] outlines it in the accent.
 */
@Composable
fun ThemePreview(dark: Boolean?, selected: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.aspectRatio(3f / 4f).clip(PreviewShape)
        .border(if (selected) 1.5.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, PreviewShape)) {
        when (dark) {
            null -> {
                clipRect(right = size.width / 2) { drawPage(LightColors, dark = false) }
                clipRect(left = size.width / 2) { drawPage(DarkColors, dark = true) }
            }
            else -> drawPage(if (dark) DarkColors else LightColors, dark)
        }
    }
}

private fun DrawScope.drawPage(scheme: ColorScheme, dark: Boolean) {
    val w = size.width
    val h = size.height
    val small = CornerRadius(4.dp.toPx())
    // Cards a step off the page, as on a real page; a light card is set apart by white, a dark one by a lighter grey.
    val card = if (dark) scheme.surfaceContainer else scheme.surfaceContainerLowest
    // The chosen item's pane, which is white in the light theme: there it takes a grey to show on the white bar.
    val pane = if (dark) scheme.secondaryContainer else scheme.surfaceContainerHigh
    drawRect(scheme.background)
    drawRoundRect(scheme.onSurface.copy(alpha = 0.7f), Offset(w * 0.12f, h * 0.09f), Size(w * 0.40f, h * 0.045f),
        CornerRadius(h * 0.0225f))
    drawRoundRect(card, Offset(w * 0.10f, h * 0.20f), Size(w * 0.80f, h * 0.26f), small)
    drawRoundRect(card, Offset(w * 0.10f, h * 0.50f), Size(w * 0.80f, h * 0.17f), small)
    val bar = Size(w * 0.60f, h * 0.09f)
    val barAt = Offset((w - bar.width) / 2, h * 0.84f)
    drawRoundRect(card, barAt, bar, CornerRadius(bar.height / 2))
    drawCircle(pane, bar.height * 0.30f,
        Offset(barAt.x + bar.height * 0.55f, barAt.y + bar.height / 2))
}
