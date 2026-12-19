package dev.valnook.designsystem

import android.graphics.RuntimeShader
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize

/*
 * The pieces of shader source that the page, the liquid glass and the liquid card share. Each is written once and put
 * in front of the shaders that use it, so the page's lights, the rim of a rounded rectangle and the glass's colour
 * steps are the same wherever they are drawn.
 */

/**
 * The lights of a glowing page at a point of the window, as [PageGlowPalette] places them. Set with [setPageGlow].
 * [grain] spreads a pixel by less than one step of the screen's colour depth, which keeps so slow a gradient from
 * showing as bands.
 */
internal const val PAGE_GLOW_SKSL = """
uniform float2 window;
uniform float3 base;
uniform float strength;
uniform float3 place0;
uniform float3 place1;
uniform float3 place2;
uniform float3 color0;
uniform float3 color1;
uniform float3 color2;

float light(float2 at, float3 place) {
    float2 offset = at - float2(place.x, place.y * window.y / window.x);
    return strength * exp(-2.4 * dot(offset, offset) / (place.z * place.z));
}

float3 pageColor(float2 inWindow) {
    float2 at = inWindow / window.x;
    float3 rgb = mix(base, color0, light(at, place0));
    rgb = mix(rgb, color1, light(at, place1));
    return mix(rgb, color2, light(at, place2));
}

float grain(float2 inWindow) {
    return (fract(52.9829189 * fract(dot(inWindow, float2(0.06711056, 0.00583715)))) - 0.5) / 255.0;
}
"""

/**
 * The signed distance from a point to the edge of a rounded rectangle, negative inside. [p] is from the centre,
 * [extent] half the size; [corner] receives how far past the straight edges the point is, for [edgeNormal], the
 * outward direction of the nearest edge.
 */
internal const val ROUNDED_EDGE_SKSL = """
float roundedEdge(float2 p, float2 extent, float radius, out float2 corner) {
    corner = abs(p) - extent + float2(radius);
    return length(max(corner, float2(0.0))) + min(max(corner.x, corner.y), 0.0) - radius;
}

float2 edgeNormal(float2 p, float2 corner) {
    float2 normal = (corner.x > 0.0 && corner.y > 0.0) ? corner / max(length(corner), 0.0001)
        : (corner.x > corner.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
    return normal * float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
}
"""

/**
 * The colour steps of the liquid materials, as LiquidGlassTone keeps them for its test: saturation, tint, then a
 * limit on luminance. [glassTone] returns linear light; [encode] turns it back for the screen. Set with [setTone].
 *
 * [cover] 1 takes every step in full, as wherever text may lie; below 1 the tint and the limits give way, for the rim
 * of a surface, where nothing is written and the page may show through clearer.
 */
internal const val GLASS_TONE_SKSL = """
uniform float saturation;
uniform float4 tint;
uniform float lumaFloor;
uniform float lumaCeiling;

const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

float3 glassTone(float3 rgb, float cover) {
    rgb = clamp(mix(float3(dot(rgb, LUMA)), rgb, saturation), 0.0, 1.0);
    float3 light = pow(mix(rgb, tint.rgb, tint.a * cover), float3(2.2));
    float luminance = dot(light, LUMA);
    float lowest = lumaFloor * cover;
    float highest = mix(1.0, lumaCeiling, cover);
    if (lowest > 0.0) {
        light += float3(1.0 - (1.0 - lowest) * (1.0 - pow(luminance, 1.0 / (1.0 - lowest))) - luminance);
    }
    if (highest < 1.0) {
        light *= highest * (1.0 - pow(1.0 - luminance, 1.0 / highest)) / max(luminance, 0.0001);
    }
    return light;
}

float3 encode(float3 light) {
    return pow(clamp(light, 0.0, 1.0), float3(1.0 / 2.2));
}
"""

/**
 * The light on the rim of a liquid surface, as premultiplied white and black to lay over it: a fine line along the
 * edge, brightest where the edge faces the light at the top left and fainter on the far side where it comes back, a
 * broader sheen on the lit side, a glow just inside the rim, and a shade inside the lower rim that gives the glass its
 * thickness. [p] is from the centre and [extent] half the size, in pixels. Set with [setEdgeLight].
 *
 * It lies along the rim only, where nothing is written, so it never takes text below its contrast.
 */
internal const val EDGE_LIGHT_SKSL = """
uniform float highlight;
uniform float lineWidth;
uniform float sheenWidth;
uniform float rimGlow;
uniform float glowBand;
uniform float innerShadow;
uniform float shadowBand;
uniform float prism;

half4 edgeLight(float2 p, float2 extent, float radius) {
    float2 corner;
    float edge = roundedEdge(p, extent, radius, corner);
    float inside = max(-edge, 0.0);
    float2 normal = edgeNormal(p, corner);
    float facing = dot(normal, float2(-0.6, -0.8));
    float lit = pow(max(facing, 0.0), 1.5);
    float line = exp(-inside * inside / (lineWidth * lineWidth)) * (lit + 0.55 * pow(max(-facing, 0.0), 2.0) + 0.12);
    float sheen = 0.35 * exp(-inside * inside / (sheenWidth * sheenWidth)) * lit * lit;
    float glow = rimGlow * pow(clamp(1.0 - inside / glowBand, 0.0, 1.0), 3.0);
    float white = clamp(highlight * (line + sheen) + glow, 0.0, 1.0);
    float shade = innerShadow * pow(clamp(1.0 - inside / shadowBand, 0.0, 1.0), 2.0) * clamp(normal.y, 0.0, 1.0);
    float3 rgb = float3(white);
    float alpha = white + shade * (1.0 - white);
    if (prism > 0.0) {
        float rimBand = exp(-inside * inside / (sheenWidth * sheenWidth * 0.30));
        float angle = atan(normal.y, normal.x) * 2.0;
        float3 spectrum = 0.5 + 0.5 * cos(angle + float3(0.0, 2.094, 4.189));
        float irid = clamp(prism * rimBand * (0.28 + 0.72 * abs(facing)), 0.0, 0.24);
        rgb = rgb + spectrum * irid * 0.55;
        alpha = max(alpha, irid * 0.45);
        rgb = min(rgb, float3(alpha));
    }
    // Nothing outside the shape, with one pixel of antialiasing: a surface that is not clipped, such as a moving
    // indicator, keeps its light on itself.
    float cover = clamp(0.5 - edge, 0.0, 1.0);
    return half4(half3(rgb), alpha) * cover;
}
"""

/**
 * Sets the uniforms of [PAGE_GLOW_SKSL]: the page's [base] colour and its [lights] at [strength], in a window of
 * [window] pixels. A strength of 0 leaves the plain colour; the lights are still set, so no light has a zero size.
 */
internal fun RuntimeShader.setPageGlow(base: Color, lights: List<PageGlowPalette.Light>, strength: Float,
    window: IntSize) {
    setFloatUniform("window", window.width.toFloat(), window.height.toFloat())
    setFloatUniform("base", base.red, base.green, base.blue)
    setFloatUniform("strength", strength)
    lights.forEachIndexed { index, light ->
        val tone = Color(light.color)
        setFloatUniform("place$index", light.x, light.y, light.radius)
        setFloatUniform("color$index", tone.red, tone.green, tone.blue)
    }
}

/** Sets the uniforms of [GLASS_TONE_SKSL]; [tint]'s alpha is how far it covers the colour under it. */
internal fun RuntimeShader.setTone(saturation: Float, tint: Color, lumaFloor: Float, lumaCeiling: Float) {
    setFloatUniform("saturation", saturation)
    setFloatUniform("tint", tint.red, tint.green, tint.blue, tint.alpha)
    setFloatUniform("lumaFloor", lumaFloor)
    setFloatUniform("lumaCeiling", lumaCeiling)
}
