package dev.valnook.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A page whose bar floats over the end of its content, such as a chat's input bar. The content runs on under the bar,
 * which shows it through glass once some of it is there and is clear while none is, fading in over the first
 * [BAR_FADE] of it. The bar keeps clear of the system bar itself, and its background reaches under that bar.
 *
 * [content] gets the height of the bar, to leave at its end so that its last item comes to rest above the bar, and
 * [under] says how much of it lies under the bar, in pixels: for a list, [LazyListState.underBar]. What lies on the
 * bar takes its colours from [GlassContent].
 */
@Composable
fun FloatingBarPage(under: () -> Float, bar: @Composable ColumnScope.() -> Unit, modifier: Modifier = Modifier,
    content: @Composable (barHeight: Dp) -> Unit) {
    val backdrop = rememberGlassBackdrop()
    val density = LocalDensity.current
    val fade = with(density) { BAR_FADE.toPx() }
    val latestUnder by rememberUpdatedState(under)
    // Only whether anything is under the bar reaches composition, not every pixel of a scroll.
    val covering by remember { derivedStateOf { latestUnder() > 0f } }
    var barHeight by remember { mutableIntStateOf(0) }
    Box(modifier.fillMaxSize()) {
        GlassPage(backdrop, Modifier.fillMaxSize()) { content(with(density) { barHeight.toDp() }) }
        // The bar takes every touch on it, between its controls too: what lies under it is out of reach, as a
        // bar's own background would leave it.
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { barHeight = it.height }
            .pointerInput(Unit) {}) {
            if (covering) GlassSurface(Modifier.matchParentSize().testTag("floating-bar-background"), RectangleShape, backdrop,
                shown = { (latestUnder() / fade).coerceIn(0f, 1f) }) {}
            CompositionLocalProvider(LocalOnLiquidGlass provides drawsLiquid(backdrop)) {
                Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
                    content = bar)
            }
        }
    }
}

/**
 * How much of this list lies under a bar over its end, in pixels: the part of its items inside the end padding, which
 * the bar covers. Nothing once the list is at its end.
 */
fun LazyListState.underBar(): Float {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return 0f
    val clearEnd = info.viewportEndOffset - info.afterContentPadding
    return (minOf(last.offset + last.size, info.viewportEndOffset) - clearEnd).coerceAtLeast(0).toFloat()
}

/** How much content under the bar brings its background fully in. */
private val BAR_FADE = 24.dp
