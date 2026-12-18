package dev.valnook.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A finger on a floating liquid surface: where it is and how bright the light under it is, and for a button that
 * [swells], how far the surface has swelled. Read while drawing, so a moving finger draws again and composes nothing.
 */
@Stable
internal class GlassTouch(private val scope: CoroutineScope, val swells: Boolean, private val springs: MotionSprings,
    private val touchLight: Float, private val reduced: Boolean) {
    /** Where the finger is or was last, in the surface's own pixels. */
    var at by mutableStateOf(Offset.Zero)
        private set
    private val light = Animatable(0f)
    val scale = Animatable(1f)

    /** The light under the finger now, as the shader takes it. */
    fun strength(): Float = light.value * touchLight

    fun press(position: Offset) {
        at = position
        scope.launch { if (reduced) light.snapTo(1f) else light.animateTo(1f, springs.press()) }
        if (swells && !reduced) scope.launch { scale.animateTo(springs.motion.pressScale, springs.press()) }
    }

    fun move(position: Offset) {
        at = position
    }

    /** The light fades and a swelled button springs back past its size and settles, at the tuned damping. */
    fun release() {
        scope.launch { if (reduced) light.snapTo(0f) else light.animateTo(0f, tween(LIGHT_FADE_MS)) }
        if (swells && !reduced) scope.launch { scale.animateTo(1f, springs.release()) }
    }
}

@Composable
internal fun rememberGlassTouch(swells: Boolean): GlassTouch {
    val scope = rememberCoroutineScope()
    val springs = MotionSprings.current
    val touchLight = LocalLiquidGlassSpec.current.touchLight
    val reduced = rememberReducedMotion()
    return remember(scope, swells, springs, touchLight, reduced) { GlassTouch(scope, swells, springs, touchLight, reduced) }
}

/**
 * Follows the fingers on the surface into [touch] without taking them: the surface's own controls, such as a tap or
 * a drag of its indicator, still get every touch.
 */
internal fun Modifier.glassTouch(touch: GlassTouch): Modifier = pointerInput(touch) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        touch.press(down.position)
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.firstOrNull { it.id == down.id && it.pressed }?.let { touch.move(it.position) }
            } while (event.changes.any { it.pressed })
        } finally {
            touch.release()
        }
    }
}

/** How long the light under a finger takes to fade once it lifts. */
private const val LIGHT_FADE_MS = 320
