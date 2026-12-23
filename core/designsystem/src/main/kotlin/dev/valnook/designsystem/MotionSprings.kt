package dev.valnook.designsystem

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.util.lerp
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassTuning

/**
 * The springs of the parts that move to a new place: one per kind of motion, so that alike parts move alike. Under
 * liquid glass they follow its tuning; in the classic style they keep their calm values. A spring carries on from
 * where a moving part is and how fast it goes, so a change of mind halfway or a finger letting go flows on instead of
 * starting over. With animations turned off the callers go straight to the end.
 */
@Immutable
class MotionSprings internal constructor(internal val motion: GlassMotion) {
    /** An indicator going to the newly chosen option. */
    fun <T> indicator(): SpringSpec<T> = spring(motion.indicatorDamping, motion.indicatorStiffness)

    /** A thin line moving between tabs: too thin to show an overshoot well, so close to none. */
    fun <T> underline(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 600f)

    /** A bar folding or opening: bounces noticeably under liquid glass, calm under classic. */
    fun <T> fold(): SpringSpec<T> = spring(motion.foldDamping, motion.foldStiffness)

    /** A held part swelling under the finger: quick, with a little give. */
    internal fun <T> press(): SpringSpec<T> = spring(dampingRatio = 0.7f, stiffness = 700f)

    /** A held part let go, or a drop's shape, settling back: at the tuned damping, so it visibly springs back. */
    internal fun <T> release(): SpringSpec<T> = spring(motion.deformDamping, DEFORM_STIFFNESS)

    /** A held indicator following the finger: no overshoot, at the tuned stiffness. */
    internal fun <T> follow(): SpringSpec<T> = spring(FOLLOW_DAMPING, motion.followStiffness)

    companion object {
        /** The springs in effect where this is read. */
        val current: MotionSprings
            @Composable @ReadOnlyComposable get() = LocalMotionSprings.current

        internal const val FOLD_STIFFNESS = 400f
        /** The stiffness a drop's shape comes back with; its damping is tuned. */
        internal const val DEFORM_STIFFNESS = 300f
        internal const val FOLLOW_DAMPING = 0.85f
    }
}

/** The numbers the springs and a drop's shape are made of. */
@Immutable
internal data class GlassMotion(
    val indicatorDamping: Float,
    val indicatorStiffness: Float,
    val followStiffness: Float,
    /** How far a held indicator and a pressed glass button swell. */
    val holdScale: Float,
    val pressScale: Float,
    /** How far a fast drop stretches at most, as a share of its width. */
    val stretch: Float,
    val deformDamping: Float,
    val foldDamping: Float,
    val foldStiffness: Float = MotionSprings.FOLD_STIFFNESS,
) {
    companion object {
        /** The classic style's: an indicator overshoots about 2% and a bar folds without any. */
        val Classic = GlassMotion(indicatorDamping = 0.78f, indicatorStiffness = 500f, followStiffness = 3000f,
            holdScale = 1f, pressScale = 1f, stretch = 0f, deformDamping = 1f, foldDamping = 1f,
            foldStiffness = MotionSprings.FOLD_STIFFNESS)

        /** Liquid glass's, from [tuning]. Folding follows the indicator spring closely so the bounce stays lively. */
        fun of(tuning: GlassTuning): GlassMotion {
            val damping = tuning[GlassParameter.INDICATOR_DAMPING]
            val stiffness = tuning[GlassParameter.INDICATOR_STIFFNESS]
            return GlassMotion(indicatorDamping = damping, indicatorStiffness = stiffness,
                followStiffness = tuning[GlassParameter.FOLLOW_STIFFNESS], holdScale = tuning[GlassParameter.HOLD_SCALE],
                pressScale = tuning[GlassParameter.PRESS_SCALE], stretch = tuning[GlassParameter.STRETCH],
                deformDamping = tuning[GlassParameter.DEFORM_DAMPING],
                foldDamping = lerp(damping, 1f, 0.1f),
                foldStiffness = stiffness * 0.85f)
        }
    }
}

internal val LocalMotionSprings = staticCompositionLocalOf { MotionSprings(GlassMotion.Classic) }
