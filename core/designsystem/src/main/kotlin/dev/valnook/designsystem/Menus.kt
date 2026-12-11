package dev.valnook.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val MenuShape = RoundedCornerShape(16.dp)
private val ItemShape = RoundedCornerShape(10.dp)
private val MenuMaxHeight = 336.dp
private val MenuGap = 6.dp
private val FadeHeight = 24.dp

/**
 * The app's popup menu: a rounded card that opens [MenuGap] below its anchor, or the same distance above it when there
 * is no room below. It goes in the [Box] around its anchor, which it takes the place and size of. With [width] it is
 * that wide, which form fields use to match their input; without it, it sizes to its widest item between 200dp and
 * 280dp, for chips, text buttons and overflow buttons. Taller than about seven rows it scrolls, with the bottom edge
 * fading while more is below.
 *
 * Built on the Material [DropdownMenu] so its popup window, placement, back handling and accessibility stay the
 * platform's own; the lock screen hides popup windows the same way it always has.
 */
@Composable
fun BoxScope.ValnookMenu(expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    width: Dp? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    // Raised above the page: lighter than it in both themes, which is white on a light page.
    val fill = if (isDarkTheme()) colors.surfaceContainerHigh else colors.surfaceContainerLowest
    // Material puts the menu flush against its anchor and adds the same y offset on whichever side it opens, so an
    // offset that leaves a gap below would push a menu that opens upward into the anchor. The popup anchors to the
    // layout it is placed in instead: this box, which reaches MenuGap past the real anchor above and below.
    Box(Modifier.matchParentSize().layout { measurable, constraints ->
        val gap = MenuGap.roundToPx()
        val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight + 2 * gap))
        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, -gap) }
    }) {
        DropdownMenu(expanded, onDismissRequest,
            modifier.then(if (width != null && width > 0.dp) Modifier.width(width) else Modifier.widthIn(min = 200.dp, max = 280.dp))
                .heightIn(max = MenuMaxHeight)
                .drawWithContent {
                    drawContent()
                    if (scroll.canScrollForward) {
                        val height = FadeHeight.toPx()
                        drawRect(Brush.verticalGradient(listOf(Color.Transparent, fill), size.height - height, size.height),
                            Offset(0f, size.height - height), Size(size.width, height))
                    }
                }
                .padding(horizontal = 6.dp),
            scrollState = scroll, shape = MenuShape, containerColor = fill, tonalElevation = 0.dp, shadowElevation = 8.dp,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .5f)), content = content)
    }
}

/**
 * [anchor] with a [ValnookMenu] below it that is exactly as wide as the anchor: for form fields and rows. [modifier]
 * goes on the box around the anchor, [menuModifier] on the menu.
 */
@Composable
fun FieldMenuBox(expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    menuModifier: Modifier = Modifier, anchor: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val density = LocalDensity.current
    var width by remember { mutableStateOf(0.dp) }
    Box(modifier.fillMaxWidth().onSizeChanged { width = with(density) { it.width.toDp() } }) {
        anchor()
        ValnookMenu(expanded, onDismissRequest, menuModifier, width, content)
    }
}

/**
 * One line of a [ValnookMenu]. A [selected] item is bold with a check at its end and scrolls itself into view when the
 * menu opens; choices mark the current one this way, while action menus mark none. [icon] is a drawable shown at the
 * start; [destructive] colours the line as an error, for delete actions placed last after a [ValnookMenuDivider].
 * [leading] takes the place of the icon for a control such as a checkbox.
 */
@Composable
fun ValnookMenuItem(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, selected: Boolean = false,
    icon: Int? = null, destructive: Boolean = false, enabled: Boolean = true, leading: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        destructive -> colors.error
        else -> colors.onSurface
    }
    val requester = remember { BringIntoViewRequester() }
    // The rows are placed by the first layout after composition; wait one frame so there is a position to scroll to.
    if (selected) LaunchedEffect(Unit) { withFrameNanos { }; requester.bringIntoView() }
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(requester).clip(ItemShape)
        .clickable(enabled = enabled, onClick = onClick)
        .then(if (selected) Modifier.semantics { this.selected = true } else Modifier)
        .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (leading != null) leading()
        else if (icon != null) FaIcon(icon, null, Modifier.size(18.dp),
            if (destructive || !enabled) tint else colors.onSurfaceVariant)
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = tint,
            fontWeight = if (selected) FontWeight.SemiBold else null, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (selected) SelectedIcon(Modifier.size(18.dp), colors.onSurface)
    }
}

/** Separates groups in a [ValnookMenu], such as a delete action from the rest. */
@Composable
fun ValnookMenuDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), 1.dp, MaterialTheme.colorScheme.outlineVariant)
}

/** A line of explanation in a [ValnookMenu], above its items; it wraps rather than widening the menu. */
@Composable
fun ValnookMenuNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
