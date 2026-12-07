package dev.valnook.feature.wallet

import androidx.compose.animation.core.animate
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * The card stack's overscroll. A finger that keeps pulling past the top or the bottom stretches the stack against a
 * growing resistance instead of stopping, and on release the stack springs back without running past its end. A fling
 * that hits an end carries the rest of its speed into a short stretch.
 *
 * It draws nothing itself: the cards read [offset] and move themselves (see [walletStretchShift]). [offset] is how far
 * the stack has moved in px, positive when pulled down past the top and negative when pulled up past the bottom.
 * [limit] and [speedLimit] are [WalletMotion.stretchLimit] and [WalletMotion.stretchSpeedLimit] in px; the way back
 * runs in [scope], so it finishes even when a touch cancels the fling that started it.
 */
@Stable
internal class WalletStackStretch(private val scope: CoroutineScope, private val limit: Float,
    private val speedLimit: Float) : OverscrollEffect {
    var offset by mutableFloatStateOf(0f)
        private set
    /** The finger travel past the end that [offset] stands for. */
    private var pull = 0f
    private var back: Job? = null

    override val isInProgress: Boolean get() = offset != 0f
    override val node: DelegatableNode = object : Modifier.Node() {}

    private fun stretchTo(next: Float) {
        pull = next
        offset = walletStretch(next, limit, WalletMotion.STRETCH_RESISTANCE)
    }

    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
        // A finger taking hold again stops the way back and carries on from where the stack is.
        if (back?.isActive == true) {
            back?.cancel()
            pull = walletStretchPull(offset, limit, WalletMotion.STRETCH_RESISTANCE)
        }
        // First give back the stretch this delta works against; only the rest scrolls the cards.
        var eased = 0f
        if (pull != 0f && delta.y != 0f && sign(delta.y) != sign(pull)) {
            val next = if (pull > 0f) (pull + delta.y).coerceAtLeast(0f) else (pull + delta.y).coerceAtMost(0f)
            eased = next - pull
            stretchTo(next)
        }
        val rest = Offset(delta.x, delta.y - eased)
        val consumed = performScroll(rest)
        val left = rest.y - consumed.y
        // Only a finger stretches the stack. A fling stops at the end and hands its speed to applyToFling.
        if (source == NestedScrollSource.UserInput && left != 0f) {
            stretchTo(pull + left)
            return Offset(consumed.x, delta.y)
        }
        return Offset(consumed.x, eased + consumed.y)
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        if (offset != 0f) {
            // Let go while stretched: back to the end, without flinging the cards.
            performFling(Velocity.Zero)
            release(velocity.y)
            return
        }
        val left = velocity.y - performFling(velocity).y
        if (abs(left) > 1f) release(left)
    }

    /** Springs back to the end, leaving with [speed] (px/s of the finger or the fling) scaled to the stack's share. */
    private fun release(speed: Float) {
        back?.cancel()
        val start = offset
        val side = if (start != 0f) sign(start) else sign(speed)
        val launch = (speed * WalletMotion.STRETCH_RESISTANCE).coerceIn(-speedLimit, speedLimit)
        back = scope.launch {
            animate(start, 0f, launch, WalletMotion.stretchBack()) { value, _ ->
                // A hard push towards the end could carry the stack through it; past the top it would jump up.
                offset = if (side > 0f) value.coerceIn(0f, limit) else value.coerceIn(-limit, 0f)
                pull = walletStretchPull(offset, limit, WalletMotion.STRETCH_RESISTANCE)
            }
        }
    }
}
