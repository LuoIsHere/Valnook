package dev.valnook.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** How far the press capsule reaches past the text on each side. Less than half the gap between tabs. */
private val TAB_PRESS_OVERHANG = 10.dp

/**
 * Text tabs with one underline that slides between them. Tabs keep their natural width, and a name that does not fit
 * shrinks instead of being cut off.
 *
 * With [progress] (a fractional index into [options], as a pager scrolls), the underline sits that far between two
 * tabs on every frame instead of animating to [selected] on its own.
 */
@Composable
fun <T> UnderlineTabRow(
    options: List<T>,
    selected: T,
    onSelected: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    optionModifier: (T) -> Modifier = { Modifier },
    progress: (() -> Float)? = null,
    showDivider: Boolean = true,
) {
    val density = LocalDensity.current
    val height = maxOf(48.dp, (24f * density.fontScale + 16f).dp)
    val bounds = remember { mutableStateMapOf<T, Rect>() }
    val geometry = options.map { it to bounds[it] }
    val target = bounds[selected]?.takeIf { selected in options }
    val indicatorColor = MaterialTheme.colorScheme.primary
    val style = MaterialTheme.typography.labelLarge
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(height).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxSize().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                options.forEach { option -> key(option) {
                    val isSelected = option == selected
                    val color by animateColorAsState(
                        if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        tween(120), label = "tab-content")
                    val text = label(option)
                    val interaction = remember { MutableInteractionSource() }
                    Box(Modifier.weight(text.length.coerceAtLeast(1).toFloat(), fill = false).fillMaxHeight()
                        .onGloballyPositioned { coordinates ->
                            val origin = coordinates.positionInParent()
                            bounds[option] = Rect(origin.x, origin.y,
                                origin.x + coordinates.size.width, origin.y + coordinates.size.height)
                        }
                        .then(optionModifier(option))
                        .selectable(selected = isSelected, interactionSource = interaction, indication = null,
                            role = Role.Tab, onClick = { onSelected(option) }),
                        contentAlignment = Alignment.Center) {
                        // The press shows as a capsule a little wider than the text; the touch area stays the full tab.
                        Box(Modifier.matchParentSize().padding(vertical = 8.dp)
                            .layout { measurable, constraints ->
                                val extra = TAB_PRESS_OVERHANG.roundToPx() * 2
                                val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth + extra, constraints.maxHeight))
                                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(-extra / 2, 0) }
                            }
                            .clip(RoundedCornerShape(percent = 50)).indication(interaction, ripple()))
                        Text(text, color = color, style = style, maxLines = 1,
                            autoSize = TextAutoSize.StepBased(6.sp, style.fontSize, .25.sp))
                    }
                } }
            }
            if (progress != null && options.isNotEmpty()) {
                // Read on every frame in layout only, so following the finger never recomposes the row.
                fun at(): Rect? {
                    val value = progress().coerceIn(0f, options.lastIndex.toFloat())
                    val from = value.toInt()
                    val start = bounds[options[from]] ?: return null
                    val end = bounds[options[minOf(from + 1, options.lastIndex)]] ?: start
                    val fraction = value - from
                    return Rect(start.left + (end.left - start.left) * fraction, start.top,
                        start.right + (end.right - start.right) * fraction, start.bottom)
                }
                Box(Modifier.align(AbsoluteAlignment.BottomLeft)
                    .absoluteOffset { IntOffset(at()?.left?.roundToInt() ?: 0, 0) }
                    .layout { measurable, _ ->
                        val placeable = measurable.measure(Constraints.fixed(
                            (at()?.width?.roundToInt() ?: 0).coerceAtLeast(0), 2.dp.roundToPx()))
                        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                    }
                    .background(indicatorColor)
                    .testTag("underline-indicator"))
            } else if (target != null && target.width > 0) {
                val position = remember { Animatable(target, capsuleBoundsConverter) }
                var previousGeometry by remember { mutableStateOf(geometry) }
                val springs = MotionSprings.current
                LaunchedEffect(target, geometry) {
                    if (previousGeometry != geometry) {
                        previousGeometry = geometry
                        position.snapTo(target)
                    } else position.animateTo(target, springs.underline())
                }
                Box(Modifier.align(AbsoluteAlignment.BottomLeft)
                    .absoluteOffset { IntOffset(position.value.left.roundToInt(), 0) }
                    .layout { measurable, _ ->
                        val placeable = measurable.measure(Constraints.fixed(
                            position.value.width.roundToInt().coerceAtLeast(0), 2.dp.roundToPx()))
                        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                    }
                    .background(indicatorColor)
                    .testTag("underline-indicator"))
            }
        }
        if (showDivider) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
