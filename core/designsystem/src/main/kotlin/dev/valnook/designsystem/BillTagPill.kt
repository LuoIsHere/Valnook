package dev.valnook.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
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

/**
 * A [TagPill] that can be taken off: a small "x" after the name, read out as [removeLabel]. The pill keeps its size;
 * taps near the "x" still reach it, as Compose widens a small target's touch area to the accessible minimum.
 */
@Composable fun RemovableTagPill(name: String, colorKey: String, removeLabel: String, onRemove: () -> Unit,
    modifier: Modifier = Modifier, removeModifier: Modifier = Modifier) {
    val dark = isDarkTheme()
    Row(modifier.clip(TagPillShape).background(tagPillFill(billColor(colorKey), dark))
        .padding(start = 6.dp, end = 4.dp, top = 1.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("#$name", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium,
            color = tagPillText(dark), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(3.dp))
        FaIcon(FaIcons.xmark, null, removeModifier.size(10.dp)
            .clickable(onClick = onRemove)
            .semantics { contentDescription = removeLabel; role = Role.Button }, tint = tagPillText(dark))
    }
}

/** A tag as a row of pills shows it. */
data class TagPillItem(val name: String, val colorKey: String)

/**
 * Tags in one line, in the order given, within the width the line is given: as many whole pills as fit, the rest
 * counted in one "+N"; when not even the first fits, it is cut short before the "+N". Nothing is drawn for no tags.
 * The pills are not read out one by one: [description] is read instead, and with null the caller says what they are.
 */
@Composable fun TagPillRow(tags: List<TagPillItem>, description: String?, modifier: Modifier = Modifier) {
    if (tags.isEmpty()) return
    val gap = with(LocalDensity.current) { TAG_PILL_GAP.roundToPx() }
    // Read as text, not a description: inside a row read as one, a description would be read instead of the row's text.
    SubcomposeLayout(modifier.clearAndSetSemantics { if (description != null) text = AnnotatedString(description) }) { constraints ->
        val free = Constraints()
        val pills = subcompose("pills") { tags.forEach { TagPill(it.name, it.colorKey) } }.map { it.measure(free) }
        val counts = mutableMapOf<Int, Placeable>()
        fun more(n: Int) = counts.getOrPut(n) { subcompose("more-$n") { MoreTags(n) }.single().measure(free) }
        val max = constraints.maxWidth
        fun widthOf(k: Int) = pills.take(k).sumOf { it.width } + gap * (k - 1).coerceAtLeast(0)
        val shown: List<Placeable> = when {
            widthOf(pills.size) <= max -> pills
            else -> {
                val whole = (pills.size - 1 downTo 1).firstOrNull { k -> widthOf(k) + gap + more(pills.size - k).width <= max }
                if (whole != null) pills.take(whole) + more(pills.size - whole)
                else {
                    // Not even the first fits beside the count: it gives way, down to nothing, before the count does.
                    val rest = if (pills.size > 1) more(pills.size - 1) else null
                    val room = (max - (rest?.let { it.width + gap } ?: 0)).coerceAtLeast(0)
                    val first = subcompose("first") { TagPill(tags[0].name, tags[0].colorKey) }.single()
                        .measure(Constraints(maxWidth = room))
                    listOfNotNull(first, rest)
                }
            }
        }
        val height = shown.maxOf { it.height }
        val width = (shown.sumOf { it.width } + gap * (shown.size - 1)).coerceAtMost(max)
        layout(width, height) {
            var x = 0
            shown.forEach { it.placeRelative(x, (height - it.height) / 2); x += it.width + gap }
        }
    }
}

/** How many more tags a line has than it shows, as a pill without a colour of its own. */
@Composable private fun MoreTags(count: Int) {
    Text("+$count", Modifier.padding(horizontal = 2.dp, vertical = 1.dp), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
}

private val TAG_PILL_GAP = 4.dp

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
