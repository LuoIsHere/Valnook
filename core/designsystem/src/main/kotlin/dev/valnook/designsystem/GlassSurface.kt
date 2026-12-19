package dev.valnook.designsystem

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.valnook.core.designsystem.R
import kotlin.math.ceil

/** Dialogs use a denser material; fallback stays opaque when window blur is unavailable. */
internal val LocalGlassDialogBlur = compositionLocalOf<Boolean?> { null }

internal object GlassMaterial {
    val blurRadius = 20.dp
    const val panelAlpha = 0.92f
    const val cardAlpha = 0.92f

    /** Under a liquid surface that floats over the page. */
    val shadow = 6.dp
}

/**
 * Set inside an opaque panel: the cards in it take the page's own colour, a little deeper than the panel, so they stay
 * apart from it instead of matching it.
 */
val LocalGlassInset = staticCompositionLocalOf { false }

/** One page drawing, shared by the two overlays; never includes either overlay. */
@Stable
class GlassBackdrop internal constructor(internal val layer: GraphicsLayer) {
    internal var origin by mutableStateOf(Offset.Zero)
    internal var size by mutableStateOf(IntSize.Zero)
    internal var generation by mutableIntStateOf(0)
}

@Composable
fun rememberGlassBackdrop(): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdrop(layer) }
}

fun Modifier.glassSource(backdrop: GlassBackdrop): Modifier =
    onGloballyPositioned {
        backdrop.origin = it.positionInRoot()
        backdrop.size = it.size
    }.drawWithContent {
        backdrop.layer.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop.layer)
        // Observe only at the consumer's draw phase, not in composition or this source.
        Snapshot.withoutReadObservation { backdrop.generation++ }
    }

/**
 * The page under the glass: it fills itself with the page background, plain or glowing, and is what the surfaces
 * given the same [backdrop] show. Without a backdrop nothing is recorded.
 */
@Composable
fun GlassPage(backdrop: GlassBackdrop?, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.then(if (backdrop != null) Modifier.glassSource(backdrop) else Modifier)
        .pageBackground(rememberPageBackground()), content = content)
}

/**
 * The one control for every glass surface. Without a [backdrop] it is a tinted panel, as a card is. With one it shows
 * the page behind it as [LocalGlassStyle] says: in the classic style an opaque tint with a faint blurred sample of the
 * page; in the liquid style the blurred page itself, and for a [floating] surface bent at the rim, with a line of
 * light along it and a shadow under it. Text and interaction layers are drawn afterwards.
 *
 * A bar across the screen is not [floating]; by default a rectangle is taken for one. The surface clips itself and
 * casts its own shadow: pass [onClick] instead of a clipped, clickable modifier, which would cut the shadow off. What
 * lies on the surface takes the colours that read on it from [GlassContent], with nothing passed in.
 *
 * [shown], from 0 to 1, fades the whole surface in, such as a title bar's background as the page scrolls under it.
 * It is read only while drawing, and fades each part as it is drawn rather than the surface as one picture, which
 * would take one more offscreen pass on every frame of the fade.
 *
 * A [prominent] surface on the page, at most one a page such as its summary, is a liquid card in the liquid style
 * (see [LiquidCardSpec]); elsewhere it is an ordinary one.
 *
 * [selected], when given, makes the surface one of a set the user picks from, such as the figure a keypad types
 * into: the chosen one is outlined in the accent colour, and accessibility services hear which it is.
 *
 * A floating liquid surface lights up under the finger; one with [onClick] also swells while pressed and springs back
 * when let go, in place of a ripple, with the page under it magnified as it swells.
 *
 * When [clipContent] is false, the glass background and border are still clipped to [shape], while [content] is left
 * unclipped so an overflowing overlay (such as a swollen navigation indicator) can protrude past the edges.
 */
@Composable
fun GlassSurface(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(20.dp),
    backdrop: GlassBackdrop? = null, tintAlpha: Float = pageCardAlpha(), floating: Boolean = shape != RectangleShape,
    onClick: (() -> Unit)? = null, shown: (() -> Float)? = null, prominent: Boolean = false, selected: Boolean? = null,
    clipContent: Boolean = true, content: @Composable BoxScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dialogBlur = LocalGlassDialogBlur.current
    val alpha = when (dialogBlur) { true -> GlassMaterial.panelAlpha; false -> 1f; null -> tintAlpha }
    val tint = glassTint(colors, LocalGlassInset.current, alpha)
    val sample = if (backdrop != null) rememberGraphicsLayer() else null
    // Without the shader the surface is classic in every respect, shadow and content colours included.
    val liquid = if (drawsLiquid(backdrop)) rememberLiquidGlass(floating).takeIf { it.available } else null
    val touch = if (liquid != null && floating) rememberGlassTouch(swells = onClick != null) else null
    val card = if (prominent && backdrop == null) rememberLiquidCard() else null
    // What a surface over the page stands on when it does not show the page itself (the classic glass, or the
    // liquid one before the page is recorded): the page's own background, so on a glowing page it is no flat patch.
    val foundation = if (backdrop != null) rememberPageBackground() else null
    var origin by remember { mutableStateOf(Offset.Zero) }
    val radius = with(LocalDensity.current) { GlassMaterial.blurRadius.toPx() }
    val blur = remember(radius, backdrop) { if (backdrop != null) BlurEffect(radius, radius, TileMode.Clamp) else null }
    val selectedBorder = if (selected == true) Modifier.border(SELECTED_OUTLINE, colors.primary, shape) else Modifier
    val drawBackground: DrawScope.() -> Unit = {
        drawGlassBackground(card, liquid, backdrop, sample, origin, shape, touch, foundation, tint,
            colors.background, radius, blur)
    }
    val surface = modifier
        // Measured before the surface swells, so the page it shows is magnified about its middle.
        .then(if (backdrop != null) Modifier.onGloballyPositioned {
            origin = it.positionInRoot()
            foundation?.origin = it.positionInWindow()
        } else Modifier)
        .then(if (shown != null || touch?.swells == true) Modifier.graphicsLayer {
            if (shown != null) {
                this.alpha = shown()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            if (touch != null) {
                scaleX = touch.scale.value
                scaleY = touch.scale.value
            }
        } else Modifier)
        .then(when {
            liquid != null && floating ->
                Modifier.shadow(GlassMaterial.shadow, shape, clip = false, ambientColor = GlassShadow, spotColor = GlassShadow)
            card != null -> Modifier.shadow(LiquidCardSpec.shadow, shape, clip = false,
                ambientColor = LiquidCardSpec.shadowColor, spotColor = LiquidCardSpec.shadowColor)
            else -> Modifier
        })
        .then(if (clipContent) Modifier.clip(shape) else Modifier)
        .then(if (touch != null) Modifier.glassTouch(touch) else Modifier)
        .then(if (onClick != null) Modifier.clickable(interactionSource = null,
            indication = if (touch != null) null else LocalIndication.current, role = Role.Button, onClick = onClick)
            else Modifier)
        .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier)
        .then(if (clipContent) selectedBorder else Modifier)
        .then(if (card != null) Modifier.onGloballyPositioned { card.origin = it.positionInWindow() } else Modifier)
        .then(if (clipContent) Modifier.drawWithContent {
            drawBackground()
            drawContent()
        } else Modifier)
    val boxContent: @Composable BoxScope.() -> Unit = if (clipContent) content else {
        {
            Box(Modifier.matchParentSize().clip(shape).then(selectedBorder).drawBehind(drawBackground))
            content()
        }
    }
    // Only the few surfaces over the page, and the liquid card, tell their content what they are; a card stays as
    // cheap as it was.
    when {
        card != null -> CompositionLocalProvider(LocalOnLiquidCard provides true) { Box(surface, content = boxContent) }
        backdrop == null -> Box(surface, content = boxContent)
        else -> CompositionLocalProvider(LocalOnLiquidGlass provides (liquid != null)) { Box(surface, content = boxContent) }
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawGlassBackground(card: LiquidCard?, liquid: LiquidGlass?, backdrop: GlassBackdrop?,
    sample: GraphicsLayer?, origin: Offset, shape: Shape, touch: GlassTouch?, foundation: PageBackground?,
    tint: Color, background: Color, radius: Float, blur: BlurEffect?) {
    if (card != null) {
        with(card) { draw(shape) }
        return
    }
    if (liquid != null && backdrop != null && sample != null && with(liquid) {
            draw(backdrop, sample, origin, shape, touch?.at ?: Offset.Zero, touch?.strength() ?: 0f)
        }) {
        return
    }
    // Keep the material tint and the blurred scene contribution independent.
    // An opaque foundation prevents the unblurred page leaking through overlays.
    if (foundation != null) with(foundation) { draw() }
    drawRect(tint)
    if (backdrop != null && sample != null && backdrop.generation > 0 && size.width > 0 && size.height > 0) {
        val overscan = ceil(radius * 2).toInt()
        val delta = backdrop.origin - origin
        sample.renderEffect = blur
        sample.alpha = 0.28f
        sample.record(size = IntSize(size.width.toInt() + overscan * 2,
            size.height.toInt() + overscan * 2)) {
            drawRect(background)
            translate(delta.x + overscan, delta.y + overscan) { drawLayer(backdrop.layer) }
        }
        translate(-overscan.toFloat(), -overscan.toFloat()) { drawLayer(sample) }
    }
}

private val GlassShadow = Color.Black.copy(alpha = 0.5f)

/** The outline of a selected surface. */
private val SELECTED_OUTLINE = 1.5.dp

internal fun glassTint(colors: ColorScheme, inset: Boolean, alpha: Float): Color =
    (if (inset) colors.background else lerp(colors.surfaceContainerLow, Color.White, 0.02f)).copy(alpha = alpha)

/** The title bar's background as [pageHeaderBackground] draws it: the bar's glass tint, faded in as far as [shown]. */
@Stable
class PageHeaderBackground internal constructor(internal val tint: Color, internal val shown: () -> Float)

/** Provided by the app's root for its title bar; elsewhere a header draws nothing. */
val LocalPageHeaderBackground = compositionLocalOf { PageHeaderBackground(Color.Transparent) { 0f } }

/**
 * The [PageHeaderBackground] for a title bar [GlassSurface] given [backdrop], whose background shows as far as
 * [shown], 0 to 1. Under liquid glass the header lays the bar's own light tint over the page, so the page shows
 * through the header as it does through the bar, instead of stopping at a near-opaque band.
 */
@Composable
fun rememberPageHeaderBackground(shown: State<Float>, backdrop: GlassBackdrop?): PageHeaderBackground {
    val colors = MaterialTheme.colorScheme
    val tint = if (drawsLiquid(backdrop)) liquidTint(colors, LocalLiquidGlassSpec.current)
        else glassTint(colors, inset = false, alpha = GlassMaterial.cardAlpha)
    return remember(tint, shown) { PageHeaderBackground(tint) { shown.value } }
}

/**
 * For a header that stays right under the title bar while its page scrolls below it, such as a filter bar or a tab
 * row: draws the bar's background behind it as the bar's own fades in, so the bar and the header read as one. Put it
 * outside the header's [LocalPageTopSpace] padding, so the part under the bar takes it too and the bar's blur samples
 * the same colour.
 */
fun Modifier.pageHeaderBackground(background: PageHeaderBackground): Modifier =
    drawBehind { drawRect(background.tint, alpha = background.shown()) }

/** A grouped surface, intentionally without a live blur layer per scrolling item. */
@Composable
fun GlassCard(modifier: Modifier = Modifier, prominent: Boolean = false,
    content: @Composable ColumnScope.() -> Unit) {
    GlassSurface(modifier.fillMaxWidth(), RoundedCornerShape(if (prominent) 24.dp else 18.dp), prominent = prominent) {
        Column(content = content)
    }
}

@Composable
fun SummaryMetric(label: String, value: String, modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, labelTrailing: (@Composable () -> Unit)? = null) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (labelTrailing == null) Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            labelTrailing()
        }
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), color = valueColor)
    }
}

@Composable
fun MetricGrid(count: Int, content: @Composable (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 280.dp || LocalDensity.current.fontScale > 1.3f) 1 else 2
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (start in 0 until count step columns) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (column in 0 until columns) {
                        Box(Modifier.weight(1f)) { if (start + column < count) content(start + column) }
                    }
                }
            }
        }
    }
}

@Composable
fun HintMessage(message: String, modifier: Modifier = Modifier, isError: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = if (isError) colors.errorContainer.copy(alpha = 0.55f) else colors.surfaceContainerHigh.copy(alpha = 0.65f),
        shape = RoundedCornerShape(12.dp)) {
        Text(message, Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) colors.onErrorContainer else colors.onSurfaceVariant)
    }
}

/*
 * A page with nothing to show yet, or nothing to show at all, fills its place with one of these. Each sits in the
 * middle of the page clear of the bars over it, whichever page it is in, instead of in the top corner under the bar.
 */

/** The page is still reading what it shows. */
@Composable
fun PageLoading() = PageCentre { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp) }

/** The page could not read what it shows, and [onRetry] reads it again. */
@Composable
fun PageFailure(message: String, onRetry: () -> Unit) = PageCentre {
    HintMessage(message, isError = true)
    SecondaryButton(onClick = onRetry) { Text(stringResource(R.string.retry_loading)) }
}

/**
 * The page has only a sentence to show: what it was opened for no longer exists, or it failed in a way that trying
 * again would not change ([isError]).
 */
@Composable
fun PageMessage(message: String, isError: Boolean = false) = PageCentre { HintMessage(message, isError = isError) }

@Composable
private fun PageCentre(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().padding(pageContentPadding()), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content)
    }
}

/** Set only when the root toolbar already presents this exact form title. */
val LocalPageTitle = compositionLocalOf { "" }
