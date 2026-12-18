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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * The liquid card: the one card of a page that stands out, such as a page's summary, drawn as a pane of the liquid
 * material resting on the page. It does not sample the page: it works out the page's lights where it lies, as the
 * page itself does, so it costs one pass of arithmetic and no layer. The page shows through clearer and a little more
 * vivid than through an ordinary card, light gathers at the rim and on the upper part, a hairline catches the light
 * along the edge, and a soft shadow lifts it.
 *
 * The weakest text keeps 4.5:1 on it over every light (see LiquidCardToneTest), and the steps are those of
 * LiquidGlassTone, so text reads on it as on the glass. The numbers other than those limits are looks.
 */
internal object LiquidCardSpec {
    const val SATURATION = 1.35f
    /** The tint and how far it covers the page, on a glowing page. */
    const val LIGHT_TINT = 0.46f
    const val DARK_TINT = 0.50f
    /** On a plain page there is nothing to let through: the card is near solid, and stands out by its light. */
    const val PLAIN_TINT = 0.92f
    val rimBand = 10.dp
    const val RIM_GLOW = 0.06f
    /** White laid over the upper part of the card, fading out at [SHEEN_REACH] of its height. */
    const val LIGHT_SHEEN = 0.035f
    const val DARK_SHEEN = 0.025f
    const val SHEEN_REACH = 0.45f
    val shadow = 3.dp
    val shadowColor = Color.Black.copy(alpha = 0.3f)
}

/** Set inside a liquid card: a card in it lets the card's light through (see [pageCardAlpha]). */
internal val LocalOnLiquidCard = staticCompositionLocalOf { false }

/**
 * The hairline of light along a liquid surface's edge, brightest on top, faint at the sides and catching some light
 * again at the bottom: light from above, as on every liquid surface. The values are the white's alpha.
 */
internal enum class GlassHighlight(val top: Float, val middle: Float, val bottom: Float) {
    FloatingLight(0.75f, 0.04f, 0.35f),
    FloatingDark(0.26f, 0.04f, 0.10f),
    CardLight(0.60f, 0.04f, 0.22f),
    CardDark(0.20f, 0.03f, 0.08f),
}

internal fun DrawScope.glassHighlight(shape: Shape, highlight: GlassHighlight) {
    val stroke = 1.dp.toPx()
    val inner = shape.createOutline(Size(size.width - stroke, size.height - stroke), layoutDirection, this)
    val brush = Brush.verticalGradient(0f to Color.White.copy(alpha = highlight.top),
        0.5f to Color.White.copy(alpha = highlight.middle), 1f to Color.White.copy(alpha = highlight.bottom),
        endY = size.height - stroke)
    translate(stroke / 2, stroke / 2) { drawOutline(inner, brush, style = Stroke(stroke)) }
}

/**
 * The liquid card for a card that lies on the page here, or null where a card stays ordinary: in the classic style,
 * in a window over the page, inside another surface, and where the device cannot draw the shader.
 */
@Composable
internal fun rememberLiquidCard(): LiquidCard? {
    if (LocalGlassStyle.current != GlassStyle.Liquid || !LocalGlassOnPage.current || LocalGlassInset.current ||
        LocalGlassDialogBlur.current != null) return null
    val colors = MaterialTheme.colorScheme
    val spec = LocalLiquidGlassSpec.current
    val glow = pageGlows()
    val window = LocalWindowInfo.current.containerSize
    val card = remember(colors, spec, glow, window) {
        val dark = colors.background.luminance() < 0.5f
        val tint = (if (dark) colors.surfaceContainerLow else Color.White).copy(alpha = when {
            !glow -> LiquidCardSpec.PLAIN_TINT
            dark -> LiquidCardSpec.DARK_TINT
            else -> LiquidCardSpec.LIGHT_TINT
        })
        LiquidCard(colors.background, tint, if (dark) 0f else spec.lightFloor, if (dark) spec.darkCeiling else 1f, dark,
            glow, window)
    }
    return card.takeIf { it.available }
}

/** One card's drawing; the shader is built once, and only the card's place and size change it afterwards. */
@Stable
internal class LiquidCard(background: Color, tint: Color, lumaFloor: Float, lumaCeiling: Float, private val dark: Boolean,
    glow: Boolean, window: IntSize) {
    /** Where the card lies in the window: the page's lights under it are taken from there. */
    var origin by mutableStateOf(Offset.Zero)
    private val shader = window.takeIf { it.width > 0 && it.height > 0 }?.let {
        runCatching {
            RuntimeShader(LIQUID_CARD_SHADER).apply {
                setPageGlow(background, PageGlowPalette.lightsFor(background), if (glow) PageGlowPalette.STRENGTH else 0f,
                    window)
                setTone(LiquidCardSpec.SATURATION, tint, lumaFloor, lumaCeiling)
                setFloatUniform("rimGlow", LiquidCardSpec.RIM_GLOW)
                setFloatUniform("sheen", if (dark) LiquidCardSpec.DARK_SHEEN else LiquidCardSpec.LIGHT_SHEEN)
                setFloatUniform("sheenReach", LiquidCardSpec.SHEEN_REACH)
            }
        }.getOrNull()
    }
    private val brush = shader?.let(::ShaderBrush)
    val available get() = shader != null

    fun DrawScope.draw(shape: Shape) {
        val shader = shader ?: return
        val brush = brush ?: return
        val outline = shape.createOutline(size, layoutDirection, this)
        val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        shader.setFloatUniform("origin", origin.x, origin.y)
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("radius", minOf(corner, minOf(size.width, size.height) / 2f))
        shader.setFloatUniform("band", LiquidCardSpec.rimBand.toPx())
        drawRect(brush)
        glassHighlight(shape, if (dark) GlassHighlight.CardDark else GlassHighlight.CardLight)
    }
}

/**
 * Per pixel of the card: the page's colour where it lies, coloured as the glass is, with the light at the rim and the
 * sheen on the upper part laid over it. The sheen is laid in screen colour, not light: in light, so faint a white
 * would lift a dark card by several steps.
 */
private const val LIQUID_CARD_SHADER = PAGE_GLOW_SKSL + ROUNDED_EDGE_SKSL + GLASS_TONE_SKSL + """
uniform float2 origin;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float rimGlow;
uniform float sheen;
uniform float sheenReach;

half4 main(float2 xy) {
    float2 corner;
    float edge = roundedEdge(xy - size * 0.5, size * 0.5, radius, corner);
    float rim = clamp(1.0 + edge / band, 0.0, 1.0);
    float3 light = glassTone(pageColor(xy + origin)) + float3(rimGlow * rim * rim * rim);
    float3 rgb = mix(encode(light), float3(1.0), sheen * clamp(1.0 - xy.y / (size.y * sheenReach), 0.0, 1.0));
    return half4(rgb + grain(xy + origin), 1.0);
}
"""
