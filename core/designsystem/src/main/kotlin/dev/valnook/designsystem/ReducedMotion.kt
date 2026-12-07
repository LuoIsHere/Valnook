package dev.valnook.designsystem

import android.animation.ValueAnimator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Whether the system has animations turned off ("Remove animations" in accessibility, or an animator duration scale
 * of 0 in developer options). Pages that run their own motion then jump straight to where it would end.
 */
object ReducedMotion {
    /**
     * Forces the answer when not null. Compose tests run on their own clock whatever the device setting is, so the test
     * runner fixes this to false, and a test of the jump sets it to true and puts it back.
     */
    @Volatile var override: Boolean? = null
}

/** Read once when the page is entered: switching the setting while it is open takes effect on the next visit. */
@Composable fun rememberReducedMotion(): Boolean =
    remember { ReducedMotion.override ?: !ValueAnimator.areAnimatorsEnabled() }
