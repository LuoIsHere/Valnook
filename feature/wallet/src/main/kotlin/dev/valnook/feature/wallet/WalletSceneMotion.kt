package dev.valnook.feature.wallet

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Every timing of the wallet's motion in one place: the card scene, dragging cards into order, pulling the stack past
 * its ends, turning a card over, the detail header and the copy notice. The scene runs on four springs that start at
 * their own moments: the selected card ([cardEnter], [cardReturn]), the cards in front of it, the detail panel and the
 * card's glow. Only a returning card and the front cards coming back with it bounce; an opening card stops on its
 * place without running past it, and the panel, the glow and the cards leaving the screen are critically damped as
 * well. To tune the bounce change only a damping ratio (.55 to .80 reads well); the stiffness and the delays keep the
 * stages in order. To make the opening or the return slower or faster as a whole, scale its four stiffnesses by one
 * factor and its delays by one over that factor's square root: a spring's time goes with one over the square root of
 * its stiffness. The blur follows the cards' own motion, so it lasts as long as they move.
 *
 * Each card spec takes the visibility threshold of the value it drives (the 0..1 channel or the shared card bounds),
 * so the channel and the bounds move alike.
 */
internal object WalletMotion {
    /**
     * Where a 0..1 channel counts as arrived. The default .01 of a front card's run of up to 2000px would end the
     * motion with a visible 20px jump.
     */
    const val FRACTION = .001f
    private const val GLOW = .01f

    fun <T> cardEnter(threshold: T): FiniteAnimationSpec<T> = spring(1f, 110f, threshold)
    fun <T> cardReturn(threshold: T): FiniteAnimationSpec<T> = spring(.76f, 89f, threshold)

    fun frontEnter(): AnimationSpec<Float> = spring(1f, 105f, FRACTION)
    fun frontReturn(): AnimationSpec<Float> = spring(.80f, 84f, FRACTION)
    /** Lets the returning card get ahead first; only waited for while the front cards are still off the screen. */
    const val FRONT_RETURN_DELAY = 105

    fun panelEnter(): AnimationSpec<Float> = spring(1f, 110f, FRACTION)
    const val PANEL_ENTER_DELAY = 110
    fun panelReturn(): AnimationSpec<Float> = spring(1f, 116f, FRACTION)

    fun glowEnter(): AnimationSpec<Float> = spring(1f, 90f, GLOW)
    const val GLOW_ENTER_DELAY = 175
    fun glowReturn(): AnimationSpec<Float> = spring(1f, 222f, GLOW)

    /**
     * How far the cards behind and in front of the selected one blur at the height of their motion; the cards in front
     * stay sharp. They stay opaque all the way: the blur alone says they are moving, and it is gone once they stop. The
     * detail panel arrives solid as well; only its content fades in.
     */
    val backBlurRadius = 6.dp
    val frontBlurRadius = 0.dp

    /**
     * The cards behind the selected one recede as they fold, like a stack tipping back from the viewer. All three
     * grow with the fold, from nothing on the stack, so the stack itself is never changed.
     * - [BACK_DEPTH]: how much further away each card sits than the one in front of it, as a share of the viewing
     *   distance. Fully folded, the card `n` places behind is drawn at `1 / (1 + n * BACK_DEPTH)` of its size.
     * - [BACK_TILT]: how far, in degrees, a card's lip tips back about the top edge of the card in front of it, so
     *   its sides slant inwards towards its top.
     * - [BACK_CAMERA]: the viewing distance for that tilt, in the layer's camera units of 72dp once multiplied by the
     *   density. Closer slants the sides more for the same tilt.
     * Set [BACK_DEPTH] and [BACK_TILT] to 0 for flat cards.
     */
    const val BACK_DEPTH = .06f
    const val BACK_TILT = 40f
    const val BACK_CAMERA = 6f

    /** A card let go after a drag. It starts with the finger's speed, so a flick carries it past its slot and back. */
    fun release(): AnimationSpec<Float> = spring(.60f, 220f, .5f)
    /**
     * The other cards moving to their slots and opening the gap for a dragged card. Both parts use this spec, so
     * their sum moves exactly like one animated slot.
     */
    fun slot(): AnimationSpec<Float> = spring(.70f, 260f, .5f)
    /** The fastest a released card may start; a harder flick would throw it a long way past its slot. */
    val releaseSpeedLimit = 900.dp

    /**
     * Pulling the stack past its top or its bottom. The stack moves at most [stretchLimit], and the further the finger
     * goes the less each step moves it; the first step moves it [STRETCH_RESISTANCE] of the way. Past the top each
     * card drops [SPREAD] of the stretch further than the one above it, so the cards fan out.
     */
    val stretchLimit = 160.dp
    const val STRETCH_RESISTANCE = .55f
    const val SPREAD = .25f
    /** The fastest the stack may leave on a stretch, from a release or a fling that hits an end. */
    val stretchSpeedLimit = 1600.dp
    /** Back from a stretch; it never runs past the end. */
    fun stretchBack(): AnimationSpec<Float> = spring(1f, 300f, .5f)

    /**
     * Turning the card over either way, in degrees. It swings a few degrees past the face and back, so for a moment
     * the angle is above 180 or below 0; a card below 0 shows and counts as its front.
     */
    fun flip(): AnimationSpec<Float> = spring(.70f, 120f, .5f)
    /** Turning to the front before a return or after a failed save, with no swing: the card is about to move. */
    fun faceFront(): AnimationSpec<Float> = spring(1f, 300f, .5f)
    /** Opening a collapsed detail header. It drives a layout height, so it never runs past its end. */
    fun headerExpand(): AnimationSpec<Float> = spring(1f, 380f, .005f)

    /** The copy notice grows from a little smaller than its size, runs just past it and settles. */
    fun noticeIn(): EnterTransition = fadeIn(tween(180)) + scaleIn(spring(.55f, 300f, .001f), initialScale = .88f)
    fun noticeOut(): ExitTransition = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = .96f)
}

/**
 * Waits [millis] on the frame clock. Springs take no start delay, and a plain delay() would ignore the system's
 * animation duration scale, so slowed-down animations would run their stages out of order.
 */
internal suspend fun walletMotionDelay(millis: Int) {
    if (millis > 0) animate(0f, 1f, animationSpec = tween(millis, easing = LinearEasing)) { _, _ -> }
}

/**
 * How much of a tilted back card, measured down from its top edge after scaling, shows as a lip [lip] pixels tall on
 * the screen. The card turns by [tilt] degrees about the lip's lower edge, its top going away from a camera [camera]
 * pixels off, so the lip is drawn both foreshortened and smaller the further up it goes; this undoes the two, and
 * the lip's top and lower edges stay on the screen where they are without the tilt.
 */
internal fun walletTiltedLip(lip: Float, tilt: Float, camera: Float): Float {
    val angle = Math.toRadians(tilt.toDouble())
    val reach = camera * cos(angle) - lip * sin(angle)
    return if (lip <= 0f || reach <= 0.0) lip.coerceAtLeast(0f) else (lip * camera / reach).toFloat()
}

/**
 * What the card scene draws at one moment, from the four channels (0 is the stack, 1 is the detail).
 * - [backFold]: how far the cards behind the selected one have folded towards the detail; never past either end.
 * - [lipExtra]: how far a returning card has run past its slot, as a share of its travel; the card right behind it
 *   shows that much more lip, so no gap opens between them.
 * - [frontOffset]: the cards in front, as a share of their way off the screen; slightly below 0 when they come back
 *   past their slots.
 * - [panelOffset]: the detail panel, as a share of the viewport below its place.
 * - [glow]: the detail card's glow.
 * - [backBlur], [frontBlur]: how blurred the back and front cards are, 0 when they are still or out of sight.
 * - [contentAlpha]: the panel's content, which fades in as the panel arrives.
 * - [reveal]: how visible a returning detail card stays even when its header was collapsed.
 */
internal data class WalletSceneFrame(val backFold: Float, val lipExtra: Float, val frontOffset: Float,
    val panelOffset: Float, val glow: Float, val backBlur: Float, val frontBlur: Float, val contentAlpha: Float,
    val reveal: Float) {
    companion object {
        /** The stack with nothing selected. */
        val Rest = walletSceneFrame(0f, 0f, 0f, 0f)
    }
}

/** Clamps every channel the same way in both directions, so stopping a motion half way never makes a value jump. */
internal fun walletSceneFrame(card: Float, front: Float, panel: Float, glow: Float): WalletSceneFrame {
    fun smooth(value: Float) = value.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
    val fold = card.coerceIn(0f, 1f)
    val ahead = front.coerceAtLeast(0f)
    return WalletSceneFrame(
        backFold = fold,
        lipExtra = (-card).coerceIn(0f, .2f),
        frontOffset = front.coerceIn(-.1f, 1f),
        panelOffset = (1f - panel).coerceIn(0f, 1f),
        glow = glow.coerceIn(0f, 1f),
        // Folded all the way, the back cards are hidden; gone off the screen, the front ones are.
        backBlur = if (fold > 0f && fold < 1f) smooth(fold) else 0f,
        frontBlur = if (ahead < .999f) smooth(ahead / .5f) else 0f,
        contentAlpha = smooth((panel - .4f) / .6f),
        reveal = ((1f - card) * 4f).coerceIn(0f, 1f))
}

/**
 * The card scene's four channels. Opening runs them from the stack to the detail, returning runs them back. With
 * [reduced] motion both jump to their end at once.
 *
 * [ready] tells the detail's controls that the card can be used. Opening sets it once the card is within 1% of its
 * place and nearly still and the panel has arrived, a little before the springs' tails end, and it then stays set;
 * returning clears it until every channel is back on the stack, so the cards in front never jump at the end.
 */
@Stable
internal class WalletSceneState(open: Boolean, private val reduced: Boolean = false) {
    private val start = if (open) 1f else 0f
    val card = Animatable(start)
    val front = Animatable(start)
    val panel = Animatable(start)
    val glow = Animatable(start)
    var ready by mutableStateOf(true)
        private set

    val frame: WalletSceneFrame get() = walletSceneFrame(card.value, front.value, panel.value, glow.value)
    /**
     * [frame] as the cards behind the selected one draw it, read from the card channel alone so the other channels'
     * frames do not redraw them. Only [WalletSceneFrame.backFold], [WalletSceneFrame.lipExtra] and
     * [WalletSceneFrame.backBlur] hold; the other fields are not this moment's.
     */
    val backFrame: WalletSceneFrame get() = walletSceneFrame(card.value, 0f, 0f, 0f)
    /** As [backFrame], for the cards in front: only [WalletSceneFrame.frontOffset] and [WalletSceneFrame.frontBlur] hold. */
    val frontFrame: WalletSceneFrame get() = walletSceneFrame(0f, front.value, 0f, 0f)

    /**
     * Each channel's speed at its last frame. An Animatable forgets its speed when its animation is cancelled, which is
     * how an opening ends when going back interrupts it; the return then starts from this speed instead of from rest.
     */
    private val speeds = HashMap<Animatable<Float, AnimationVector1D>, Float>()

    private suspend fun Animatable<Float, AnimationVector1D>.run(target: Float, spec: AnimationSpec<Float>,
        onFrame: () -> Unit = {}) {
        animateTo(target, spec, initialVelocity = speeds[this] ?: 0f) { speeds[this] = velocity; onFrame() }
        speeds[this] = 0f
    }

    suspend fun enter() {
        if (reduced) return snap(open = true)
        ready = false
        speeds.clear()
        for (channel in listOf(card, front, panel, glow)) channel.snapTo(0f)
        coroutineScope {
            launch { card.run(1f, WalletMotion.cardEnter(WalletMotion.FRACTION), ::arrive) }
            launch { front.run(1f, WalletMotion.frontEnter()) }
            launch {
                walletMotionDelay(WalletMotion.PANEL_ENTER_DELAY)
                panel.run(1f, WalletMotion.panelEnter(), ::arrive)
            }
            launch { walletMotionDelay(WalletMotion.GLOW_ENTER_DELAY); glow.run(1f, WalletMotion.glowEnter()) }
        }
        ready = true
    }

    private fun arrive() {
        if (!ready && abs(card.value - 1f) < .01f && abs(card.velocity) < .2f && panel.value > .98f) ready = true
    }

    suspend fun leave() {
        if (reduced) return snap(open = false)
        ready = false
        coroutineScope {
            launch { card.run(0f, WalletMotion.cardReturn(WalletMotion.FRACTION)) }
            launch {
                if (front.value > .98f) walletMotionDelay(WalletMotion.FRONT_RETURN_DELAY)
                front.run(0f, WalletMotion.frontReturn())
            }
            launch { panel.run(0f, WalletMotion.panelReturn()) }
            launch { glow.run(0f, WalletMotion.glowReturn()) }
        }
        ready = true
    }

    suspend fun snap(open: Boolean) {
        val target = if (open) 1f else 0f
        speeds.clear()
        for (channel in listOf(card, front, panel, glow)) channel.snapTo(target)
        ready = true
    }
}
