package dev.valnook.designsystem

import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassTuning
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import android.graphics.RenderEffect as PlatformRenderEffect

/**
 * The liquid material, from the tuned [GlassTuning] and the numbers that are not tuned. The floor and the ceiling are
 * relative luminance: with them the theme's text keeps 4.5:1 on the glass over any page and at any tuning (see
 * LiquidGlassTone and its test), which is why they are not tuned. The rest are looks.
 */
@Immutable
internal data class LiquidGlassSpec(
    val blurRadius: Dp,
    /** How far the page is bent at the rim. */
    val lensShift: Dp,
    /** How far the light themes' white covers the page; [darkTint] is the dark themes'. */
    val lightTint: Float,
    val darkTint: Float,
    /** How far the rim lets the page through untinted, 0 to 1 (see [CLEAR_BAND]). */
    val clearRim: Float,
    /** How far the colours part where the page is bent, as a share of the bend. */
    val dispersion: Float,
    /** The rim's light and the shade inside its lower part (see [GlassEdge]). */
    val highlight: Float,
    val innerShadow: Float,
    /** The light under a finger, at its centre. */
    val touchLight: Float,
    /**
     * The page under a surface is drawn this much smaller, blurred, and scaled back up: a quarter of the pixels to
     * fill and to blur at one half. Not below one half: pictures and layers on the page are then sampled with gaps.
     */
    val sampleScale: Float = 0.5f,
    /** How far in from the edge the page is bent; never more than [LENS_SHARE] of a surface's shorter side. */
    val lensBand: Dp = 18.dp,
    val saturation: Float = 1.7f,
    /**
     * The least luminance of light glass and the most of dark glass, whatever the page and the tint: on their own they
     * keep the themes' text at 4.5:1 or more over any page, so no tuning can take that away.
     */
    val lightFloor: Float = 0.25f,
    val darkCeiling: Float = 0.15f,
) {
    companion object {
        /** The dark themes' glass is a little denser than the light themes'. */
        private const val DARK_TINT_EXTRA = 0.03f

        fun of(tuning: GlassTuning) = LiquidGlassSpec(
            blurRadius = tuning[GlassParameter.BLUR_RADIUS].dp,
            lensShift = tuning[GlassParameter.REFRACTION].dp,
            lightTint = tuning[GlassParameter.TINT],
            darkTint = tuning[GlassParameter.TINT] + DARK_TINT_EXTRA,
            clearRim = tuning[GlassParameter.CLEAR_RIM],
            dispersion = tuning[GlassParameter.DISPERSION],
            highlight = tuning[GlassParameter.HIGHLIGHT],
            innerShadow = tuning[GlassParameter.INNER_SHADOW],
            touchLight = tuning[GlassParameter.TOUCH_LIGHT],
        )
    }
}

/**
 * How far in from the edge a floating surface may be clear of tint, at most: inside it lie the labels and icons, which
 * the full tone keeps readable. The navigation capsule keeps at least 10 dp free above and below its labels at any
 * font size, and a round button has only its icon in the middle.
 */
private val CLEAR_BAND = 8.dp

/** The bend reaches no further in than this share of a surface's shorter side. */
private const val LENS_SHARE = 0.35f

/** How far the light under a finger spreads. */
private val TOUCH_RADIUS = 28.dp

internal val LocalLiquidGlassSpec = staticCompositionLocalOf { LiquidGlassSpec.of(GlassTuning.STANDARD) }

/** Whether this device's graphics driver takes the liquid glass shader. Checked once, on first use. */
internal val liquidGlassSupported: Boolean by lazy { runCatching { RuntimeShader(LIQUID_GLASS_SHADER) }.isSuccess }

/** Whether a surface over [backdrop] is drawn as liquid glass: the style asks for it and the device can draw it. */
@Composable
internal fun drawsLiquid(backdrop: GlassBackdrop?): Boolean =
    backdrop != null && LocalGlassStyle.current == GlassStyle.Liquid && liquidGlassSupported

/** The colour the liquid glass lays over the page, with its strength as alpha: white in light themes. */
internal fun liquidTint(colors: ColorScheme, spec: LiquidGlassSpec): Color {
    val dark = colors.background.luminance() < 0.5f
    return (if (dark) colors.surfaceContainerLow else Color.White).copy(alpha = if (dark) spec.darkTint else spec.lightTint)
}

/** [lens] bends the page at the rim; a surface as wide as the screen leaves it out. */
@Composable
internal fun rememberLiquidGlass(lens: Boolean): LiquidGlass {
    val colors = MaterialTheme.colorScheme
    val spec = LocalLiquidGlassSpec.current
    val edge = if (lens) rememberGlassEdge(GlassEdgeKind.Floating) else null
    return remember(colors, spec, lens, edge) {
        LiquidGlass(spec, colors.background, liquidTint(colors, spec), colors.background.luminance() < 0.5f, lens, edge)
    }
}

/**
 * One surface's liquid drawing. The blur and the shader are rebuilt only when the surface changes size or place, or
 * the light under a finger moves.
 */
@Stable
internal class LiquidGlass(
    private val spec: LiquidGlassSpec,
    private val background: Color,
    tint: Color,
    dark: Boolean,
    private val lens: Boolean,
    private val edge: GlassEdge?,
) {
    // Null on a device whose graphics driver rejects the shader: the surface then keeps the classic drawing.
    private val shader = runCatching {
        RuntimeShader(LIQUID_GLASS_SHADER).apply {
            setTone(spec.saturation, tint, if (dark) 0f else spec.lightFloor, if (dark) spec.darkCeiling else 1f)
            setFloatUniform("clearRim", spec.clearRim)
            setFloatUniform("dispersion", spec.dispersion)
        }
    }.getOrNull()
    val available get() = shader != null
    private var geometry = FloatArray(0)
    private var effect: RenderEffect? = null

    /**
     * Draws the page behind the surface into [sample] and [sample] onto the surface, with [touch] lighting it where a
     * finger is (strength 0 for none). False while the page has not been recorded yet, and where the shader is not
     * available: the caller then draws its opaque fallback, so the sharp page never shows through.
     */
    fun DrawScope.draw(backdrop: GlassBackdrop, sample: GraphicsLayer, origin: Offset, shape: Shape,
        touch: Offset = Offset.Zero, touchStrength: Float = 0f): Boolean {
        val shader = shader
        if (shader == null || backdrop.generation == 0 || size.width <= 0f || size.height <= 0f) return false
        val scale = spec.sampleScale
        val reach = ceil(spec.blurRadius.toPx())
        val delta = backdrop.origin - origin
        // Recorded past the surface only as far as the blur reaches, and never past the page: the blur repeats the
        // edge there. The bend takes the page from further inside, so it needs no room of its own.
        val left = min(reach, max(0f, -delta.x))
        val top = min(reach, max(0f, -delta.y))
        val right = min(reach, max(0f, backdrop.size.width + delta.x - size.width))
        val bottom = min(reach, max(0f, backdrop.size.height + delta.y - size.height))
        val outline = shape.createOutline(size, layoutDirection, this)
        val bend = lens && outline !is Outline.Generic
        val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        val shorter = min(size.width, size.height)
        sample.alpha = 1f
        sample.renderEffect = effect(shader, floatArrayOf(spec.blurRadius.toPx() * scale, left * scale, top * scale,
            size.width * scale, size.height * scale, corner * scale,
            if (bend) min(spec.lensBand.toPx(), shorter * LENS_SHARE) * scale else 0f, spec.lensShift.toPx() * scale,
            min(CLEAR_BAND.toPx(), shorter * LENS_SHARE) * scale, (touch.x + left) * scale, (touch.y + top) * scale,
            if (bend) touchStrength else 0f, TOUCH_RADIUS.toPx() * scale))
        sample.record(size = IntSize(ceil((size.width + left + right) * scale).toInt(),
            ceil((size.height + top + bottom) * scale).toInt())) {
            drawRect(background)
            scale(scale, scale, Offset.Zero) { translate(delta.x + left, delta.y + top) { drawLayer(backdrop.layer) } }
        }
        translate(-left, -top) { scale(1f / scale, 1f / scale, Offset.Zero) { drawLayer(sample) } }
        // At full sharpness: the sample under it is half size.
        if (bend && edge != null) with(edge) { draw(shape) }
        return true
    }

    /** [next] is the blur, then the shader's place, size, corner, bend, clear band and light under a finger. */
    private fun effect(shader: RuntimeShader, next: FloatArray): RenderEffect {
        effect?.let { if (next.contentEquals(geometry)) return it }
        val blur = next[0]
        shader.setFloatUniform("origin", next[1], next[2])
        shader.setFloatUniform("size", next[3], next[4])
        shader.setFloatUniform("radius", min(next[5], min(next[3], next[4]) / 2f))
        shader.setFloatUniform("band", next[6])
        shader.setFloatUniform("shift", next[7])
        shader.setFloatUniform("clearBand", max(next[8], 1f))
        shader.setFloatUniform("touch", next[9], next[10], next[11])
        shader.setFloatUniform("touchRadius", next[12])
        // One chain on one layer: the blur's result goes straight into the shader, with no layer in between.
        return PlatformRenderEffect.createChainEffect(PlatformRenderEffect.createRuntimeShaderEffect(shader, "content"),
            PlatformRenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)).asComposeRenderEffect().also {
            effect = it
            geometry = next
        }
    }
}

/**
 * Per pixel of the blurred page: bend it near the rim of a rounded rectangle, parting its colours a little as it is
 * bent, light it under a finger, then colour it as LiquidGlassTone does; near the very rim the tint and the luminance
 * limits give way by [clearRim]. [origin] and [size] place the surface inside the layer, which is a little larger than
 * it; all lengths are in the layer's pixels. A circle and a capsule are rounded rectangles whose radius is half their
 * height; with [band] 0 nothing is bent and nothing is clear, as for a bar.
 *
 * The light under a finger goes in before the tone, so the luminance limits hold it as they hold the page.
 */
private const val LIQUID_GLASS_SHADER = ROUNDED_EDGE_SKSL + GLASS_TONE_SKSL + """
uniform shader content;
uniform float2 origin;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float shift;
uniform float clearRim;
uniform float clearBand;
uniform float dispersion;
uniform float3 touch;
uniform float touchRadius;

half4 main(float2 xy) {
    float cover = 1.0;
    float3 rgb;
    if (band > 0.0) {
        float2 extent = size * 0.5;
        float2 p = xy - origin - extent;
        float2 corner;
        float inside = max(-roundedEdge(p, extent, radius, corner), 0.0);
        cover = 1.0 - clearRim * (1.0 - smoothstep(0.0, clearBand, inside));
        float rim = clamp(1.0 - inside / band, 0.0, 1.0);
        // A round edge: flat further in, steep at the rim. The page is taken from further inside.
        float2 bend = edgeNormal(p, corner) * ((1.0 - sqrt(1.0 - rim * rim)) * shift);
        if (dispersion > 0.0 && rim > 0.0) {
            float spread = dispersion * 1.6;
            rgb = float3(content.eval(xy - bend * (1.0 + spread)).r, content.eval(xy - bend).g,
                content.eval(xy - bend * max(0.0, 1.0 - spread)).b);
        } else {
            rgb = content.eval(xy - bend).rgb;
        }
    } else {
        rgb = content.eval(xy).rgb;
    }
    float2 toTouch = xy - touch.xy;
    rgb += (1.0 - rgb) * (touch.z * exp(-dot(toTouch, toTouch) / (touchRadius * touchRadius)));
    return half4(encode(glassTone(rgb, cover)), 1.0);
}
"""
