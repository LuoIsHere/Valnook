package dev.valnook.designsystem

import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.RuntimeShader
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.min

/** Whether this device's graphics driver accepts the optical drop shader. Checked once, on first use. */
internal val dropLensSupported: Boolean by lazy { runCatching { RuntimeShader(DROP_ROW_SHADER) }.isSuccess }

/** Vivid accent colour for icons and labels covered by the liquid drop. */
private val DROP_ACCENT_DARK = Color(0xFF64B8FF)
private val DROP_ACCENT_LIGHT = Color(0xFF0858C8)

internal fun dropAccentColor(dark: Boolean): Color = if (dark) DROP_ACCENT_DARK else DROP_ACCENT_LIGHT

/** Resting glaze behind the selected tab before hold/drag makes the drop clear like a lens. */
private const val REST_ALPHA_DARK_ON_GLASS = 0.18f
private const val REST_ALPHA_LIGHT_ON_GLASS = 0.38f

/** Optical geometry constants in dp. */
private val DROP_LENS_BAND = 14.dp
private val DROP_LINE_WIDTH = 1.1.dp
private val DROP_SHEEN_WIDTH = 6.dp
private val DROP_SHADOW_BAND = 6.dp

/** Extra refraction factor tuned so the curved capsule edge visibly bends strokes without emptying them. */
private const val DROP_REFRACT_SCALE = 0.24f
private const val DROP_DARK_HIGHLIGHT_SHARE = 0.68f

/**
 * Full-resolution optical drop lens applied to a capsule option row's layer. Because it transforms the row in place,
 * icons and labels covered by the drop smoothly shift into the accent colour, bend near the curved rim, and split
 * into RGB fringes when the drop moves, with no duplicate layer behind them.
 */
@Composable
internal fun rememberDropLens(): DropLens? {
    if (!dropLensSupported) return null
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val spec = LocalLiquidGlassSpec.current
    val accent = dropAccentColor(dark)
    val restPane = if (dark) {
        colors.surfaceContainerHighest.copy(alpha = REST_ALPHA_DARK_ON_GLASS)
    } else {
        Color.White.copy(alpha = REST_ALPHA_LIGHT_ON_GLASS)
    }
    return remember(spec, dark, accent, restPane) {
        DropLens(spec, dark, accent, restPane)
    }.takeIf { it.available }
}

@Stable
internal class DropLens(
    private val spec: LiquidGlassSpec,
    private val dark: Boolean,
    private val accent: Color,
    private val restPane: Color,
) {
    private val shader = runCatching { RuntimeShader(DROP_ROW_SHADER) }.getOrNull()
    val available get() = shader != null
    private var geometry = FloatArray(0)
    private var cachedEffect: RenderEffect? = null

    /**
     * Builds the render effect for the drop at [rect] (in row coordinates), scaled by [swell] and velocity [stretch]
     * around [pivot] (0 left .. 1 right), inside a layer padded on all sides by [padPx]. [energy] runs from 0 (at rest:
     * calm glaze, sharp text, subtle chromatic edge) to 1 (held/moving: clear lens, strong bend and dispersion).
     */
    fun effect(rect: Rect, swell: Float, stretch: Float, pivot: Float, energy: Float, padPx: Float,
        density: Density): RenderEffect? {
        val shader = shader ?: return null
        val clampedEnergy = energy.coerceIn(0f, 1f)
        val next = floatArrayOf(rect.left, rect.top, rect.right, rect.bottom, swell, stretch, pivot, clampedEnergy,
            padPx, density.density, density.fontScale)
        cachedEffect?.let { if (next.contentEquals(geometry)) return it }
        val lensExpandX = 1f + 0.02f * clampedEnergy
        val lensExpandY = 1f + 0.14f * clampedEnergy
        val sx = swell * (1f + stretch) * lensExpandX
        val sy = swell * (1f - stretch * 0.25f) * lensExpandY
        val pivotX = rect.left + rect.width * pivot
        val pivotY = rect.center.y
        val left = pivotX + (rect.left - pivotX) * sx
        val right = pivotX + (rect.right - pivotX) * sx
        val top = pivotY + (rect.top - pivotY) * sy
        val bottom = pivotY + (rect.bottom - pivotY) * sy
        val cx = (left + right) * 0.5f + padPx
        val cy = (top + bottom) * 0.5f + padPx
        val halfW = ((right - left) * 0.5f).coerceAtLeast(1f)
        val halfH = ((bottom - top) * 0.5f).coerceAtLeast(1f)
        val radius = min(halfW, halfH)
        with(density) {
            shader.setFloatUniform("center", cx, cy)
            shader.setFloatUniform("extent", halfW, halfH)
            shader.setFloatUniform("radius", radius)
            shader.setFloatUniform("energy", clampedEnergy)
            shader.setFloatUniform("lensBand", DROP_LENS_BAND.toPx())
            shader.setFloatUniform("lensShift", spec.lensShift.toPx() * DROP_REFRACT_SCALE)
            shader.setFloatUniform("dispersion", spec.dispersion)
            shader.setFloatUniform("highlight", spec.highlight * if (dark) DROP_DARK_HIGHLIGHT_SHARE else 1f)
            shader.setFloatUniform("innerShadow", spec.innerShadow)
            shader.setFloatUniform("lineWidth", DROP_LINE_WIDTH.toPx())
            shader.setFloatUniform("sheenWidth", DROP_SHEEN_WIDTH.toPx())
            shader.setFloatUniform("shadowBand", DROP_SHADOW_BAND.toPx())
            shader.setFloatUniform("accent", accent.red, accent.green, accent.blue)
            shader.setFloatUniform("pane", restPane.red, restPane.green, restPane.blue, restPane.alpha)
            shader.setFloatUniform("dark", if (dark) 1f else 0f)
        }
        return PlatformRenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect().also {
            geometry = next
            cachedEffect = it
        }
    }
}

private const val DROP_ROW_SHADER = ROUNDED_EDGE_SKSL + """
uniform shader content;
uniform float2 center;
uniform float2 extent;
uniform float radius;
uniform float energy;
uniform float lensBand;
uniform float lensShift;
uniform float dispersion;
uniform float highlight;
uniform float innerShadow;
uniform float lineWidth;
uniform float sheenWidth;
uniform float shadowBand;
uniform float3 accent;
uniform float4 pane;
uniform float dark;

half4 main(float2 xy) {
    half4 base = content.eval(xy);
    float2 p = xy - center;
    float2 corner;
    float edge = roundedEdge(p, extent, radius, corner);
    float inDrop = clamp(0.5 - edge, 0.0, 1.0);
    if (inDrop <= 0.0) return base;

    float inside = max(-edge, 0.0);
    float2 normal = edgeNormal(p, corner);
    float shorter = min(extent.x, extent.y);
    float band = max(min(lensBand, shorter * 0.48), 1.0);
    float rim = clamp(1.0 - inside / band, 0.0, 1.0);
    // Steep outer wall: keeps the interior intact while bending strokes sharply near the curved rim.
    float curve = rim * rim * rim;

    // At rest the drop stays crisp and legible; while held or sliding it turns crystal-clear with stronger optics.
    float bendScale = mix(0.25, 1.0, energy);
    float mag = mix(1.02, 1.08, energy);
    float disp = dispersion * mix(0.35, 1.0, energy) * 3.0;

    float2 radialOffset = p * (1.0 - 1.0 / mag);
    // Sample slightly outward along the edge normal so icons crossing the rim pull into the lens and curve along it.
    float2 refract = normal * (curve * lensShift * bendScale);

    float aR = float(content.eval(xy - radialOffset + refract * (1.0 + disp)).a);
    float aG = float(content.eval(xy - radialOffset + refract).a);
    float aB = float(content.eval(xy - radialOffset + refract * max(0.0, 1.0 - disp)).a);

    float coreA = clamp((aR + aG + aB) * 0.36, 0.0, 1.0);
    float maxA = max(max(aR, aG), aB);
    float minA = min(min(aR, aG), aB);
    float fringe = clamp((maxA - minA) * mix(0.35, 0.85, energy), 0.0, 1.0);

    // Chromatic tint of the refracted icon strokes: strong theme accent in the core, vivid RGB split at edges.
    float3 strokeRgb = accent * coreA;
    float3 prismTint = float3(1.0, 0.42, 0.25) * aR + float3(0.20, 0.95, 0.85) * aG + float3(0.35, 0.55, 1.0) * aB;
    float3 tintedStroke = mix(strokeRgb, max(strokeRgb, prismTint * 0.85), fringe);
    float glyphA = clamp(max(coreA, maxA * 0.95), 0.0, 1.0);
    tintedStroke = min(tintedStroke, float3(glyphA));

    // Liquid glass body glaze: fuller at rest, crystal-clear in the middle while held or sliding.
    float glazeAlpha = pane.a * mix(1.0, 0.02, energy);
    float rimBody = clamp(pow(rim, 2.5) * mix(0.06, 0.18, energy), 0.0, 0.22);
    float bodyA = clamp(glazeAlpha + rimBody * (1.0 - glazeAlpha), 0.0, 0.92);
    float3 bodyTint = mix(pane.rgb, accent, dark * 0.08 + mix(0.05, 0.20, energy) * rim);
    float3 bodyRgb = bodyTint * bodyA;

    // Composite tinted refracted glyph over glass body (premultiplied alpha).
    float outA = glyphA + bodyA * (1.0 - glyphA);
    float3 outRgb = tintedStroke + bodyRgb * (1.0 - glyphA);

    // Specular rim line, opposite bounce, soft inner shadow, and vivid spectral iridescence on the curved edge.
    float facing = dot(normal, float2(-0.6, -0.8));
    float lit = pow(max(facing, 0.0), 1.4);
    float bounce = 0.65 * pow(max(-facing, 0.0), 1.9);
    float line = exp(-inside * inside / (lineWidth * lineWidth)) * (lit + bounce + 0.16);
    float sheen = 0.44 * exp(-inside * inside / (sheenWidth * sheenWidth)) * (lit * lit + 0.26 * bounce);
    float specWhite = clamp(highlight * (line + sheen), 0.0, 1.0);

    float rimIridBand = exp(-inside * inside / (sheenWidth * sheenWidth * 0.25));
    float angle = atan(normal.y, normal.x) * 3.0 + energy * 0.8;
    float3 spectrum = 0.5 + 0.5 * cos(angle + float3(0.0, 2.094, 4.189));
    float iridStrength = clamp(dispersion * mix(1.0, 3.0, energy) * rimIridBand * (0.38 + 0.62 * abs(facing)),
        0.0, mix(0.10, 0.28, energy));
    float3 iridRgb = spectrum * iridStrength;

    float shade = innerShadow * pow(clamp(1.0 - inside / shadowBand, 0.0, 1.0), 2.0) * clamp(normal.y, 0.0, 1.0);

    float lightA = clamp(max(specWhite, iridStrength * 0.55), 0.0, 1.0);
    float3 lightRgb = clamp(float3(specWhite) + iridRgb * 0.55, 0.0, lightA);

    // Apply bottom inner shadow then rim light over the glass and refracted glyph.
    float totalA = outA + shade * (1.0 - outA);
    float3 totalRgb = outRgb * (1.0 - shade);
    float finalA = lightA + totalA * (1.0 - lightA);
    float3 finalRgb = clamp(lightRgb + totalRgb * (1.0 - lightA), 0.0, finalA);

    half4 dropOut = half4(half3(finalRgb), finalA);
    return mix(base, dropOut, half(inDrop));
}
"""
