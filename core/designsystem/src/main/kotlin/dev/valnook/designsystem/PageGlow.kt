package dev.valnook.designsystem

import android.graphics.RuntimeShader
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize

/**
 * Whether pages have soft lights in their background instead of one flat colour. Only set together with the liquid
 * glass: the lights are what its bars and buttons bend, and cards let some of them through.
 */
val LocalPageGlow = staticCompositionLocalOf { false }

/**
 * False inside a window that opens over the page, such as a dialog or a sheet: no lights reach it, and its surfaces
 * keep the plain look whatever the page's style is. Set by the window controls, never by a page.
 */
internal val LocalGlassOnPage = staticCompositionLocalOf { true }

/** Whether the page under the current content glows. */
@Composable
internal fun pageGlows(): Boolean = LocalPageGlow.current && LocalGlassOnPage.current

/**
 * The lights of a glowing page: where each one sits and its colour. Places are in page widths from the top left, with
 * the vertical place as a share of the window's height, so the picture keeps its shape on any screen.
 *
 * The colours are bounded by the text that is read on them: the themes' weakest text colour keeps 4.5:1 on every one of
 * them at full strength (see the test), directly on the page and through a card.
 */
internal object PageGlowPalette {
    class Light(val x: Float, val y: Float, val radius: Float, val color: Long)

    val light = listOf(Light(0.02f, 0.06f, 0.95f, 0xFFD6E4FF), Light(1.05f, 0.44f, 0.80f, 0xFFEBDDFF),
        Light(0.12f, 0.98f, 0.95f, 0xFFFFE6D4))
    val dark = listOf(Light(0.02f, 0.06f, 0.95f, 0xFF22306A), Light(1.05f, 0.44f, 0.80f, 0xFF3C2460),
        Light(0.12f, 0.98f, 0.95f, 0xFF0E3B44))

    /**
     * How far a light replaces the page colour at its centre. No more: the red of a negative amount, written straight
     * on the page, keeps 4.5:1 on the light theme's lights up to here (see the test).
     */
    const val STRENGTH = 0.75f

    /** A card on a glowing page lets this much of the page through; on a plain page it is [GlassMaterial.cardAlpha]. */
    const val CARD_ALPHA = 0.74f

    /** A card inside a liquid card on a glowing page: it lets the card's light through, a little deeper than the card. */
    const val INSET_CARD_ALPHA = 0.60f

    /** The lights for a theme whose page is [base]. */
    fun lightsFor(base: Color): List<Light> = if (base.luminance() < 0.5f) dark else light
}

/**
 * What a page draws behind its content, as [pageBackground] draws it. Each place that draws one remembers its own: it
 * keeps where that place is in the window.
 */
@Stable
class PageBackground internal constructor(internal val color: Color, lights: List<PageGlowPalette.Light>?, window: IntSize) {
    internal var origin by mutableStateOf(Offset.Zero)
    // Null without lights, and on a device whose graphics driver rejects the shader: the page is then plain.
    private val shader = lights?.takeIf { window.width > 0 && window.height > 0 }?.let {
        runCatching {
            RuntimeShader(PAGE_GLOW_SHADER).apply { setPageGlow(color, it, PageGlowPalette.STRENGTH, window) }
        }.getOrNull()
    }
    private val brush = shader?.let(::ShaderBrush)
    internal val lit get() = brush != null

    internal fun DrawScope.draw() {
        val brush = brush
        if (shader == null || brush == null) return drawRect(color)
        shader.setFloatUniform("origin", origin.x, origin.y)
        drawRect(brush)
    }
}

/** The plain background colour, or the glowing one while the page glows (see [pageGlows]). */
@Composable
fun rememberPageBackground(): PageBackground {
    val color = MaterialTheme.colorScheme.background
    val glow = pageGlows()
    val window = LocalWindowInfo.current.containerSize
    return remember(color, glow, window) {
        PageBackground(color, PageGlowPalette.lightsFor(color).takeIf { glow }, window)
    }
}

/**
 * Fills the page. The lights are placed in the window, not in the piece that draws them: every piece that draws this
 * shows its own part of one picture, so a page that stops short of the window's edges meets what is drawn around it
 * without a seam. They stay where they are while the page's content scrolls over them, and cost one pass of simple
 * arithmetic per pixel in place of the flat fill: no pictures, no layers, nothing that moves.
 */
fun Modifier.pageBackground(background: PageBackground): Modifier =
    if (background.lit) onGloballyPositioned { background.origin = it.positionInWindow() }
        .drawBehind { with(background) { draw() } }
    else drawBehind { drawRect(background.color) }

/**
 * The alpha of a surface that lies on the page, which [GlassSurface] uses unless it is given one. A surface inside an
 * opaque panel, or in a window over the page, has no lights under it and keeps the plain alpha; inside a liquid card
 * it lets that card's light through.
 */
@Composable
internal fun pageCardAlpha(): Float = when {
    !pageGlows() -> GlassMaterial.cardAlpha
    !LocalGlassInset.current -> PageGlowPalette.CARD_ALPHA
    LocalOnLiquidCard.current -> PageGlowPalette.INSET_CARD_ALPHA
    else -> GlassMaterial.cardAlpha
}

/** Three lights with a bell-shaped falloff, mixed into the base colour one after the other. */
private const val PAGE_GLOW_SHADER = PAGE_GLOW_SKSL + """
uniform float2 origin;

half4 main(float2 xy) {
    float2 inWindow = xy + origin;
    return half4(pageColor(inWindow) + grain(inWindow), 1.0);
}
"""
