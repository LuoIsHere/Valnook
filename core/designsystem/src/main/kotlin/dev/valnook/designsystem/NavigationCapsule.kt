package dev.valnook.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val CAPSULE_PADDING = 4.dp
private val TAB_SPACING = 4.dp
/** On a wide screen a tab stops growing here; the bar stays centered. */
private val MAX_TAB_WIDTH = 96.dp

/**
 * The bottom navigation's look: pages as icons with their names below, on a translucent capsule, with the chosen
 * page on a capsule that slides between pages. Shared by the real bar and its preview so the two always match.
 *
 * Every tab is as wide as one of [slots] tabs filling the width (at most [MAX_TAB_WIDTH]), so fewer pages make a
 * shorter bar, centered, rather than wider tabs.
 *
 * [collapse] folds it towards the start: 0 is the whole bar, 1 is a one-tab capsule holding only [selected], the same
 * size and place however many pages there are. The tabs keep their places and slide together so the chosen one ends
 * at the start; the others fade out. Past halfway the capsule is one button that calls [onExpand] and reads as
 * [expandLabel].
 *
 * [collapse] is read only while laying out and drawing, so a moving fold composes nothing; only crossing halfway does.
 */
@Composable
fun <T> NavigationCapsule(items: List<T>, selected: T, onSelect: (T) -> Unit,
    icon: (T) -> Int, label: @Composable (T) -> String,
    modifier: Modifier = Modifier, backdrop: GlassBackdrop? = null, optionModifier: (T) -> Modifier = { Modifier },
    collapse: () -> Float = { 0f }, onExpand: () -> Unit = {}, expandLabel: String = "", slots: Int = 5) {
    val fold by rememberUpdatedState(collapse)
    val clamped = { fold().coerceIn(0f, 1f) }
    val shape = RoundedCornerShape(50)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val folded by remember { derivedStateOf { clamped() >= .5f } }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val full = maxWidth
        val count = items.size.coerceAtLeast(1)
        val columns = maxOf(slots, count)
        val tab = minOf((full - CAPSULE_PADDING * 2 - TAB_SPACING * (columns - 1)) / columns, MAX_TAB_WIDTH)
        val bar = tab * count + TAB_SPACING * (count - 1) + CAPSULE_PADDING * 2
        val chosen = items.indexOf(selected).coerceAtLeast(0)
        GlassSurface(shape = shape, backdrop = backdrop, clipContent = false,
            modifier = Modifier.align(Alignment.CenterStart)
                // Narrower and towards the start as it folds; centered while whole.
                .layout { measurable, constraints ->
                    val at = clamped()
                    val barPx = bar.toPx()
                    val width = constraints.constrainWidth(lerp(barPx, (tab + CAPSULE_PADDING * 2).toPx(), at).roundToInt())
                    val start = lerp((full.toPx() - barPx) / 2, 0f, at).roundToInt()
                    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                    layout(placeable.width, placeable.height) { placeable.placeRelative(start, 0) }
                }
                // Keep layout geometry clamped while mapping spring overshoot onto a volume-preserving stretch.
                .graphicsLayer {
                    val raw = fold()
                    val overshoot = raw - raw.coerceIn(0f, 1f)
                    if (overshoot != 0f) {
                        transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 0.5f)
                        val (sx, sy) = foldOvershootScale(overshoot)
                        scaleX = sx
                        scaleY = sy
                    }
                }
                .testTag("navigation-capsule")) {
            // Clip only while folding so the held/sliding drop can bulge past the bar edges when expanded.
            Box(Modifier.fillMaxWidth().graphicsLayer {
                clip = clamped() > 0.001f
                this.shape = shape
            }) {
                Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).requiredWidth(bar)
                    .graphicsLayer {
                        val shift = (tab + TAB_SPACING).toPx() * chosen * clamped()
                        translationX = if (rtl) shift else -shift
                    }
                    .testTag("navigation-tabs")
                    // Folded, the tabs stay laid out under the button but are not read out on their own.
                    .then(if (folded) Modifier.semantics { hideFromAccessibility() } else Modifier)) {
                    CapsuleChoiceRow(items, selected, onSelect,
                        modifier = Modifier.padding(CAPSULE_PADDING), optionModifier = optionModifier,
                        controlHeight = 56.dp, containerColor = Color.Transparent,
                        indicatorInset = 0.dp, spacing = TAB_SPACING, draggable = !folded) { item ->
                        val style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp,
                            fontWeight = if (item == selected) FontWeight.SemiBold else FontWeight.Normal)
                        // The other tabs are gone a little before the capsule is down to one tab.
                        Column(Modifier.graphicsLayer { if (item != selected) alpha = (1f - clamped() * 1.6f).coerceIn(0f, 1f) },
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            FaIcon(icon(item), null, Modifier.size(20.dp))
                            Text(label(item), maxLines = 1, style = style,
                                // Every tab has the same width. A name that does not fit shrinks instead of being cut off.
                                autoSize = TextAutoSize.StepBased(6.sp, style.fontSize, .25.sp))
                        }
                    }
                }
            }
            // Folded, the whole capsule opens the bar again instead of choosing a page.
            if (folded) Box(Modifier.matchParentSize().testTag("navigation-expand")
                .clickable(role = Role.Button, onClick = onExpand)
                .clearAndSetSemantics {
                    contentDescription = expandLabel
                    role = Role.Button
                    onClick { onExpand(); true }
                })
        }
    }
}

/**
 * Volume-preserving squash/stretch pair `(scaleX, scaleY)` for spring overshoot outside `0f..1f`.
 * Positive overshoot (collapse) narrows horizontally and swells vertically; negative overshoot
 * (expand) stretches gently within the bar's 16 dp horizontal outer margin.
 */
internal fun foldOvershootScale(overshoot: Float): Pair<Float, Float> = when {
    overshoot > 0f -> (1f - overshoot * 0.45f).coerceAtLeast(0.90f) to (1f + overshoot * 0.35f).coerceAtMost(1.08f)
    overshoot < 0f -> {
        val amount = -overshoot
        (1f + amount * 0.35f).coerceAtMost(1.045f) to (1f - amount * 0.28f).coerceAtLeast(0.94f)
    }
    else -> 1f to 1f
}
