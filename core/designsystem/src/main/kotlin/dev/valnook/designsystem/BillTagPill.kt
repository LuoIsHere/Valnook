package dev.valnook.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * One bill tag as a small pill: "#name" on a light fill of the tag's colour. The fill is opaque (the colour laid over a
 * fixed base), so a glass card behind it never shows through and the text keeps its contrast; the text is the theme's
 * body text colour, never the tag's. No taller than a line of body text, so a list row keeps its height.
 */
@Composable fun TagPill(name: String, colorKey: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val dark = isDarkTheme()
    Text("#$name", modifier
        .clip(TagPillShape)
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
        .background(tagPillFill(billColor(colorKey), dark))
        .padding(horizontal = 6.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelMedium, color = tagPillText(dark), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A tag's colour on its own, where its name is written beside it. */
@Composable fun TagColorDot(colorKey: String, modifier: Modifier = Modifier) {
    Box(modifier.size(14.dp).background(billColor(colorKey), CircleShape))
}

internal val TagPillShape = RoundedCornerShape(50)

/** How much of the tag's colour the fill takes; the rest is the base. */
internal const val TAG_PILL_COLOR_SHARE = 0.2f

/** The fill under a tag's name: its colour ([billColor] for the theme) over white, or over the dark theme's card colour. */
internal fun tagPillFill(color: Color, dark: Boolean): Color =
    color.copy(alpha = TAG_PILL_COLOR_SHARE).compositeOver(if (dark) Color(0xFF1C1C1F) else Color.White)

/** The theme's body text colour (onSurface in ValnookTheme). */
internal fun tagPillText(dark: Boolean): Color = if (dark) Color(0xFFF2F2F4) else Color(0xFF202023)

/** Each colour key's (light, dark) shades, as [billColor] gives them, for checks that run without a theme. */
internal fun billColorShades(key: String): Pair<Color, Color> = billPalette[key] ?: billPalette.getValue("grey")
