package dev.valnook.designsystem

import kotlin.math.pow

/**
 * The colour steps of the liquid glass, in the order the shader in LiquidGlass.kt applies them to each pixel of the
 * blurred page: saturation, tint, then a limit on luminance. The shader cannot run in a unit test, so the same steps
 * are kept here, where a test checks the one promise they make: whatever the page shows, text on the glass keeps its
 * contrast. A change to either copy goes into the other.
 */
internal object LiquidGlassTone {
    private const val RED = 0.2126f
    private const val GREEN = 0.7152f
    private const val BLUE = 0.0722f
    private const val GAMMA = 2.2f

    /**
     * [rgb] and [tint] are gamma-encoded, 0 to 1. [floor] above 0 lifts dark pages under dark text (light theme);
     * [ceiling] below 1 holds bright pages down under light text (dark theme). Both are relative luminance.
     */
    fun apply(rgb: FloatArray, saturation: Float, tint: FloatArray, tintAlpha: Float, floor: Float, ceiling: Float): FloatArray {
        val grey = rgb[0] * RED + rgb[1] * GREEN + rgb[2] * BLUE
        val linear = FloatArray(3) { channel ->
            val vivid = (grey + (rgb[channel] - grey) * saturation).coerceIn(0f, 1f)
            (vivid + (tint[channel] - vivid) * tintAlpha).pow(GAMMA)
        }
        val luminance = linear[0] * RED + linear[1] * GREEN + linear[2] * BLUE
        if (floor > 0f) {
            // Bright pages pass unchanged (slope 1 at white); black ends at the floor.
            val lift = 1f - (1f - floor) * (1f - luminance.pow(1f / (1f - floor))) - luminance
            for (channel in 0..2) linear[channel] += lift
        }
        if (ceiling < 1f) {
            // Dark pages pass unchanged (slope 1 at black); white ends at the ceiling.
            val scale = ceiling * (1f - (1f - luminance).pow(1f / ceiling)) / luminance.coerceAtLeast(0.0001f)
            for (channel in 0..2) linear[channel] *= scale
        }
        return FloatArray(3) { linear[it].coerceIn(0f, 1f).pow(1f / GAMMA) }
    }
}
