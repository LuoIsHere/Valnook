package dev.valnook.designsystem

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring

/**
 * The springs of the parts that move to a new place: one per kind of motion, so that alike parts move alike. A
 * spring carries on from where a moving part is and how fast it goes, so a change of mind halfway or a finger
 * letting go flows on instead of starting over. With animations turned off the callers go straight to the end.
 */
object MotionSprings {
    /** An indicator going to the newly chosen option: a slight overshoot (about 2%), settled in about 0.3 s. */
    fun <T> indicator(): SpringSpec<T> = spring(dampingRatio = 0.78f, stiffness = 500f)

    /** A thin line moving between tabs: too thin to show an overshoot well, so close to none. */
    fun <T> underline(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 600f)

    /** A bar folding or opening: no overshoot, which would show as a bounce of the whole bar. */
    fun <T> fold(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 400f)

    /** A held part swelling under the finger: quick, with a little give. */
    internal fun <T> press(): SpringSpec<T> = spring(dampingRatio = 0.7f, stiffness = 700f)

    /** A held part let go and settling back: softer than the press, so it visibly springs back. */
    internal fun <T> release(): SpringSpec<T> = spring(dampingRatio = 0.62f, stiffness = 420f)
}
