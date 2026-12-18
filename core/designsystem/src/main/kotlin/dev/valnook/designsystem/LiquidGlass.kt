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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import android.graphics.RenderEffect as PlatformRenderEffect

/**
 * The liquid material. The floor and the ceiling are relative luminance: with them the theme's text keeps 4.5:1 on
 * the glass over any page (see LiquidGlassTone and its test); the other numbers are looks.
 */
@Immutable
internal data class LiquidGlassSpec(
    val blurRadius: Dp = 10.dp,
    /**
     * The page under a surface is drawn this much smaller, blurred, and scaled back up: a quarter of the pixels to
     * fill and to blur at one half. Not below one half: pictures and layers on the page are then sampled with gaps.
     */
    val sampleScale: Float = 0.5f,
    /** How far in from the edge the page is bent, and how far the bend reaches at the edge itself. */
    val lensBand: Dp = 14.dp,
    val lensShift: Dp = 12.dp,
    val saturation: Float = 1.7f,
    val lightTint: Float = 0.28f,
    val darkTint: Float = 0.34f,
    val lightFloor: Float = 0.24f,
    val darkCeiling: Float = 0.16f,
    /** Light gathered at the rim, added on top of the page there. */
    val rimGlow: Float = 0.10f,
)

internal val LocalLiquidGlassSpec = staticCompositionLocalOf { LiquidGlassSpec() }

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
    return remember(colors, spec, lens) {
        LiquidGlass(spec, colors.background, liquidTint(colors, spec), colors.background.luminance() < 0.5f, lens)
    }
}

/** One surface's liquid drawing. The blur and the shader are rebuilt only when the surface changes size or place. */
@Stable
internal class LiquidGlass(
    private val spec: LiquidGlassSpec,
    private val background: Color,
    tint: Color,
    private val dark: Boolean,
    private val lens: Boolean,
) {
    // Null on a device whose graphics driver rejects the shader: the surface then keeps the classic drawing.
    private val shader = runCatching {
        RuntimeShader(LIQUID_GLASS_SHADER).apply {
            setFloatUniform("saturation", spec.saturation)
            setFloatUniform("tint", tint.red, tint.green, tint.blue, tint.alpha)
            setFloatUniform("lumaFloor", if (dark) 0f else spec.lightFloor)
            setFloatUniform("lumaCeiling", if (dark) spec.darkCeiling else 1f)
            setFloatUniform("glow", spec.rimGlow)
        }
    }.getOrNull()
    val available get() = shader != null
    private var geometry = FloatArray(0)
    private var effect: RenderEffect? = null

    /**
     * Draws the page behind the surface into [sample] and [sample] onto the surface. False while the page has not
     * been recorded yet, and where the shader is not available: the caller then draws its opaque fallback, so the
     * sharp page never shows through.
     */
    fun DrawScope.draw(backdrop: GlassBackdrop, sample: GraphicsLayer, origin: Offset, shape: Shape): Boolean {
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
        sample.alpha = 1f
        sample.renderEffect = effect(shader, spec.blurRadius.toPx() * scale, left * scale, top * scale, size.width * scale,
            size.height * scale, corner * scale, if (bend) spec.lensBand.toPx() * scale else 0f,
            spec.lensShift.toPx() * scale)
        sample.record(size = IntSize(ceil((size.width + left + right) * scale).toInt(),
            ceil((size.height + top + bottom) * scale).toInt())) {
            drawRect(background)
            scale(scale, scale, Offset.Zero) { translate(delta.x + left, delta.y + top) { drawLayer(backdrop.layer) } }
        }
        translate(-left, -top) { scale(1f / scale, 1f / scale, Offset.Zero) { drawLayer(sample) } }
        if (bend) rim(shape)
        return true
    }

    /** A hairline of light along the edge, at full sharpness: the sample under it is half size. */
    private fun DrawScope.rim(shape: Shape) {
        val stroke = 1.dp.toPx()
        val inner = shape.createOutline(Size(size.width - stroke, size.height - stroke), layoutDirection, this)
        val brush = Brush.verticalGradient(0f to Color.White.copy(alpha = if (dark) 0.26f else 0.75f),
            0.5f to Color.White.copy(alpha = 0.04f), 1f to Color.White.copy(alpha = if (dark) 0.10f else 0.35f),
            endY = size.height - stroke)
        translate(stroke / 2, stroke / 2) { drawOutline(inner, brush, style = Stroke(stroke)) }
    }

    private fun effect(shader: RuntimeShader, blur: Float, x: Float, y: Float, width: Float, height: Float, corner: Float,
        band: Float, shift: Float): RenderEffect {
        val next = floatArrayOf(blur, x, y, width, height, corner, band, shift)
        effect?.let { if (next.contentEquals(geometry)) return it }
        shader.setFloatUniform("origin", x, y)
        shader.setFloatUniform("size", width, height)
        shader.setFloatUniform("radius", min(corner, min(width, height) / 2f))
        shader.setFloatUniform("band", band)
        shader.setFloatUniform("shift", shift)
        // One chain on one layer: the blur's result goes straight into the shader, with no layer in between.
        return PlatformRenderEffect.createChainEffect(PlatformRenderEffect.createRuntimeShaderEffect(shader, "content"),
            PlatformRenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)).asComposeRenderEffect().also {
            effect = it
            geometry = next
        }
    }
}

/**
 * Per pixel of the blurred page: bend it near the rim of a rounded rectangle, then colour it as LiquidGlassTone does.
 * [origin] and [size] place the surface inside the layer, which is a little larger than it; all lengths are in the
 * layer's pixels. A circle and a capsule are rounded rectangles whose radius is half their height; with [band] 0
 * nothing is bent, as for a bar.
 */
private const val LIQUID_GLASS_SHADER = """
uniform shader content;
uniform float2 origin;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float shift;
uniform float saturation;
uniform float4 tint;
uniform float lumaFloor;
uniform float lumaCeiling;
uniform float glow;

const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

half4 main(float2 xy) {
    float2 uv = xy;
    float rim = 0.0;
    if (band > 0.0) {
        float2 extent = size * 0.5;
        float2 p = xy - origin - extent;
        float2 corner = abs(p) - extent + float2(radius);
        float edge = length(max(corner, float2(0.0))) + min(max(corner.x, corner.y), 0.0) - radius;
        rim = clamp(1.0 + edge / band, 0.0, 1.0);
        if (rim > 0.0) {
            float2 normal = (corner.x > 0.0 && corner.y > 0.0) ? corner / max(length(corner), 0.0001)
                : (corner.x > corner.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
            normal *= float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
            // A round edge: flat further in, steep at the rim. The page is taken from further inside.
            uv = xy - normal * ((1.0 - sqrt(1.0 - rim * rim)) * shift);
        }
    }
    float3 rgb = content.eval(uv).rgb;
    rgb = clamp(mix(float3(dot(rgb, LUMA)), rgb, saturation), 0.0, 1.0);
    float3 light = pow(mix(rgb, tint.rgb, tint.a), float3(2.2));
    float luminance = dot(light, LUMA);
    if (lumaFloor > 0.0) {
        light += float3(1.0 - (1.0 - lumaFloor) * (1.0 - pow(luminance, 1.0 / (1.0 - lumaFloor))) - luminance);
    }
    if (lumaCeiling < 1.0) {
        light *= lumaCeiling * (1.0 - pow(1.0 - luminance, 1.0 / lumaCeiling)) / max(luminance, 0.0001);
    }
    light += float3(glow * rim * rim * rim);
    return half4(pow(clamp(light, 0.0, 1.0), float3(1.0 / 2.2)), 1.0);
}
"""
