package dev.valnook.designsystem

import android.graphics.RuntimeShader
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.min

/**
 * The parts whose rims catch the light (see [EDGE_LIGHT_SKSL]), each with its share of the tuned [LiquidGlassSpec]
 * highlight, how deep its glow reaches and whether it shows its thickness.
 */
internal enum class GlassEdgeKind(val share: Float, val glowBand: Dp, val shaded: Boolean, val prismatic: Boolean) {
    /** A bar or button floating over the page. */
    Floating(1f, 12.dp, true, true),

    /** A liquid card lying on the page: flat, so no shade. */
    Card(0.8f, 10.dp, false, false),

    /** The chosen option's drop on liquid glass. */
    Drop(0.7f, 6.dp, false, true),
}

/** Light from the dark themes' glass is this share of the light themes': white reads far stronger on dark glass. */
private const val DARK_SHARE = 0.50f

/** Scales tuned dispersion into the subtle prismatic sheen along curved glass rims. */
private const val PRISM_SCALE = 1.1f

/** The glow just inside the rim, as a share of the highlight. */
private const val RIM_GLOW = 0.12f

private val LINE_WIDTH = 1.dp
private val SHEEN_WIDTH = 5.dp
private val SHADOW_BAND = 6.dp

/** Sets the uniforms of [EDGE_LIGHT_SKSL] for [kind] under [spec], in pixels of [density]. */
internal fun RuntimeShader.setEdgeLight(spec: LiquidGlassSpec, dark: Boolean, kind: GlassEdgeKind, density: Density) {
    val highlight = spec.highlight * kind.share * if (dark) DARK_SHARE else 1f
    with(density) {
        setFloatUniform("highlight", highlight)
        setFloatUniform("lineWidth", LINE_WIDTH.toPx())
        setFloatUniform("sheenWidth", SHEEN_WIDTH.toPx())
        setFloatUniform("rimGlow", highlight * RIM_GLOW)
        setFloatUniform("glowBand", kind.glowBand.toPx())
        setFloatUniform("innerShadow", if (kind.shaded) spec.innerShadow else 0f)
        setFloatUniform("shadowBand", SHADOW_BAND.toPx())
        setFloatUniform("prism", if (kind.prismatic) spec.dispersion * PRISM_SCALE else 0f)
    }
}

/**
 * The light on the rim of a surface of [kind], drawn over it at full sharpness: one pass of arithmetic and no layer.
 * Null where the device cannot draw the shader.
 */
@Composable
internal fun rememberGlassEdge(kind: GlassEdgeKind): GlassEdge? {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val spec = LocalLiquidGlassSpec.current
    return remember(spec, dark, kind) { GlassEdge(spec, dark, kind) }.takeIf { it.available }
}

/** One surface's rim light; the shader is built once and only the surface's size changes it afterwards. */
@Stable
internal class GlassEdge(private val spec: LiquidGlassSpec, private val dark: Boolean, private val kind: GlassEdgeKind) {
    private val shader = runCatching { RuntimeShader(GLASS_EDGE_SHADER) }.getOrNull()
    private val brush = shader?.let(::ShaderBrush)
    val available get() = shader != null
    private var density: Density? = null

    /** Draws the rim light of [shape] over what is drawn so far. */
    fun DrawScope.draw(shape: Shape) {
        val shader = shader ?: return
        val brush = brush ?: return
        if (size.width <= 0f || size.height <= 0f) return
        val current = Density(density, fontScale)
        if (current != this@GlassEdge.density) {
            shader.setEdgeLight(spec, dark, kind, current)
            this@GlassEdge.density = current
        }
        val outline = shape.createOutline(size, layoutDirection, this)
        val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("radius", min(corner, min(size.width, size.height) / 2f))
        drawRect(brush)
    }
}

private const val GLASS_EDGE_SHADER = ROUNDED_EDGE_SKSL + EDGE_LIGHT_SKSL + """
uniform float2 size;
uniform float radius;

half4 main(float2 xy) {
    return edgeLight(xy - size * 0.5, size * 0.5, radius);
}
"""
