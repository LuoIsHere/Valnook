package dev.valnook.designsystem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Allows a screen rendered inside [GlassPage] to promote a fixed sub-header (such as a filter bar or tab row) into
 * the root [GlassTopBar]. Because the promoted header lives outside [GlassPage]'s recording layer, scrolling content
 * glides behind both bars under one continuous gradient scrim, and optical controls (such as a draggable drop) stay
 * unnested.
 */
@Stable
class GlassTopHeaderHost(
    internal val backdrop: GlassBackdrop,
    private val onHeader: ((@Composable () -> Unit)?) -> Unit,
) {
    @Composable
    fun Register(content: @Composable () -> Unit) {
        val latest by rememberUpdatedState(content)
        DisposableEffect(this) {
            val slot: @Composable () -> Unit = { latest() }
            onHeader(slot)
            onDispose { onHeader(null) }
        }
    }
}

/** Provided to pages whose fixed sub-header may float inside a liquid [GlassTopBar]; null in classic mode. */
val LocalGlassTopHeaderHost = compositionLocalOf<GlassTopHeaderHost?> { null }

/** The backdrop recorded beneath the active [GlassTopBar], exposed only inside its liquid [header] slot. */
val LocalTopBarBackdrop = compositionLocalOf<GlassBackdrop?> { null }

/** Returns a [GlassTopHeaderHost] only when liquid glass is active on [backdrop]; null in classic mode. */
@Composable
fun rememberGlassTopHeaderHost(backdrop: GlassBackdrop?,
    onHeader: ((@Composable () -> Unit)?) -> Unit): GlassTopHeaderHost? {
    val liquid = drawsLiquid(backdrop)
    return if (liquid && backdrop != null) remember(backdrop, onHeader) { GlassTopHeaderHost(backdrop, onHeader) } else null
}

/**
 * Provides a [GlassTopHeaderHost] to [content] in liquid glass mode so its fixed sub-header floats in [GlassTopBar].
 * Adds [headerHeight] to [LocalPageTopSpace] within this page's scope so enter and exit transitions keep a stable
 * top inset regardless of what the root bar currently hosts.
 */
@Composable
fun ProvideGlassTopHeader(backdrop: GlassBackdrop?, onHeader: ((@Composable () -> Unit)?) -> Unit,
    headerHeight: () -> Dp = { 0.dp }, content: @Composable () -> Unit) {
    val host = rememberGlassTopHeaderHost(backdrop, onHeader)
    if (host != null) {
        CompositionLocalProvider(
            LocalGlassTopHeaderHost provides host,
            LocalPageTopSpace provides (LocalPageTopSpace.current + headerHeight()),
            content = content,
        )
    } else {
        CompositionLocalProvider(LocalGlassTopHeaderHost provides null, content = content)
    }
}

/**
 * Shared top bar shell for root and standalone scaffolds. In classic mode (or when shaders are unavailable) it keeps
 * the original flat [GlassSurface] backing and leaves [header] unrendered so pages keep their own inline layout. In
 * liquid glass mode it lays a single progressive bottom-to-top blurred scrim behind [bar] and an optional [header],
 * fading from transparent at the bottom edge up to a soft frosted veil at the top edge.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassTopBar(
    backdrop: GlassBackdrop?,
    shown: () -> Float,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier,
    backgroundModifier: Modifier = Modifier,
    headerKey: Any? = null,
    header: (@Composable () -> Unit)? = null,
    onBarHeightPx: ((Int) -> Unit)? = null,
    onHeaderHeightPx: ((Any, Int) -> Unit)? = null,
    bar: @Composable (TopAppBarColors) -> Unit,
) {
    val liquid = drawsLiquid(backdrop)
    val visible by remember(shown) { derivedStateOf { shown() > 0f } }
    val measuredBarModifier = barModifier.onSizeChanged { if (it.height > 0) onBarHeightPx?.invoke(it.height) }
    Box(modifier) {
        if (liquid && backdrop != null) {
            if (visible) {
                GlassTopScrim(backdrop, shown, Modifier.matchParentSize().then(backgroundModifier))
            }
            Column(Modifier.fillMaxWidth()) {
                Box(measuredBarModifier) { GlassBarContent(backdrop, bar) }
                val activeKey = headerKey ?: Unit
                val headerSlot = if (header != null) activeKey to header else null
                AnimatedContent(
                    targetState = headerSlot,
                    contentKey = { it?.first },
                    transitionSpec = {
                        (fadeIn(tween(160, easing = FastOutSlowInEasing)) togetherWith
                            fadeOut(tween(100, easing = FastOutSlowInEasing)))
                            .using(SizeTransform(clip = false) { _, _ -> tween(160, easing = FastOutSlowInEasing) })
                    },
                    label = "glass-top-header",
                ) { active ->
                    if (active != null) {
                        CompositionLocalProvider(
                            LocalOnLiquidGlass provides true,
                            LocalTopBarBackdrop provides backdrop,
                        ) {
                            Box(
                                Modifier.fillMaxWidth().onSizeChanged { size ->
                                    if (size.height > 0 && active.first == activeKey) {
                                        onHeaderHeightPx?.invoke(active.first, size.height)
                                    }
                                },
                            ) {
                                active.second()
                            }
                        }
                    }
                }
            }
        } else {
            if (visible) {
                GlassSurface(
                    Modifier.matchParentSize().then(backgroundModifier),
                    shape = RectangleShape,
                    backdrop = backdrop,
                    shown = shown,
                ) {}
            }
            Box(measuredBarModifier) { GlassBarContent(backdrop, bar) }
        }
    }
}

private const val TOP_VEIL_DARK = 0.48f
private const val TOP_VEIL_LIGHT = 0.44f

/**
 * Progressive bottom-to-top frosted scrim over the proven [GlassSurface] pipeline: a soft background veil keeps
 * toolbar labels legible at the top while a [BlendMode.DstIn] alpha mask fades the entire surface to transparent at
 * the bottom edge without a custom translucent shader.
 */
@Composable
private fun GlassTopScrim(backdrop: GlassBackdrop, shown: () -> Float, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val veil = colors.background.copy(alpha = if (dark) TOP_VEIL_DARK else TOP_VEIL_LIGHT)
    val mask = remember {
        Brush.verticalGradient(
            0.00f to Color.Black,
            0.46f to Color.Black.copy(alpha = 0.94f),
            0.76f to Color.Black.copy(alpha = 0.52f),
            0.92f to Color.Black.copy(alpha = 0.14f),
            1.00f to Color.Transparent,
        )
    }
    Box(
        modifier
            .graphicsLayer {
                alpha = shown().coerceIn(0f, 1f)
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                drawRect(brush = Brush.verticalGradient(listOf(veil, Color.Transparent)))
                drawRect(brush = mask, blendMode = BlendMode.DstIn)
            },
    ) {
        GlassSurface(
            Modifier.matchParentSize(),
            shape = RectangleShape,
            backdrop = backdrop,
            floating = false,
        ) {}
    }
}
