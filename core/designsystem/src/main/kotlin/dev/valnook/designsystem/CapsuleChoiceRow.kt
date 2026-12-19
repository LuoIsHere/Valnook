package dev.valnook.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector4D
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

internal val capsuleBoundsConverter = TwoWayConverter<Rect, AnimationVector4D>(
    convertToVector = { AnimationVector4D(it.left, it.top, it.right, it.bottom) },
    convertFromVector = { Rect(it.v1, it.v2, it.v3, it.v4) },
)

/**
 * One moving indicator; option hit areas and accessibility selection stay stationary. The indicator springs to the
 * chosen option. With [draggable] the finger can also take it: held, it follows sideways within the row, ticks as it
 * passes the middle of an option, and when let go lands on the nearest option, which is then chosen. On liquid glass
 * it is a drop: it swells while held and lifts a little on its way to a tapped option, stretches with its speed and
 * wobbles back into shape when it stops, and its rim catches the light. With animations turned off it goes straight
 * to its place and keeps its shape.
 */
@Composable
fun <T> CapsuleChoiceRow(
    options: List<T>,
    selectedOption: T,
    onOptionSelected: (T) -> Unit,
    modifier: Modifier = Modifier,
    optionModifier: (T) -> Modifier = { Modifier },
    controlHeight: Dp = 38.dp,
    optionWeight: (T) -> Float = { 1f },
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    indicatorInset: Dp = 3.dp,
    spacing: Dp = 0.dp,
    enabled: Boolean = true,
    draggable: Boolean = false,
    label: @Composable RowScope.(T) -> Unit,
) {
    val capsuleShape = RoundedCornerShape(percent = 50)
    val density = LocalDensity.current
    val height = maxOf(controlHeight, 48.dp, (24f * density.fontScale + 16f).dp)
    val inset = with(density) { indicatorInset.toPx() }
    val bounds = remember { mutableStateMapOf<T, Rect>() }
    val geometry = options.map { it to bounds[it] }
    fun slot(option: T): Rect? =
        bounds[option]?.let { Rect(it.left + inset, it.top + inset, it.right - inset, it.bottom - inset) }
    val target = slot(selectedOption)?.takeIf { selectedOption in options }
    val onLiquidGlass = LocalOnLiquidGlass.current
    val liquidStyle = LocalGlassStyle.current == GlassStyle.Liquid
    // Only use the layer-based optical lens on floating glass surfaces, outside GlassPage's backdrop recording.
    val dropLens = if (onLiquidGlass && enabled) rememberDropLens() else null
    val liquid = onLiquidGlass || (liquidStyle && enabled)
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val reduced = rememberReducedMotion()
    val springs = MotionSprings.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val motion = remember { IndicatorMotion(scope) }
    val fullSpeed = with(density) { DROP_FULL_SPEED.toPx() }
    val overscroll = with(density) { DROP_OVERSCROLL.toPx() }
    val drop = if (liquid && !reduced) remember(springs, fullSpeed, overscroll) {
        Drop(springs.motion, fullSpeed, overscroll)
    } else null
    val edge = if (liquid && dropLens == null) rememberGlassEdge(GlassEdgeKind.Drop) else null
    val rowLayer = if (dropLens != null) rememberGraphicsLayer() else null
    val lensPad = with(density) { DROP_LAYER_PAD.toPx() }
    // Let go, it goes to the choice as well: the one it was dropped on, or back to the old one if that was not taken.
    if (target != null) LaunchedEffect(target, geometry, motion.held) {
        motion.settle(target, geometry, reduced, springs, drop)
    }
    val latestOptions by rememberUpdatedState(options)
    val latestSelected by rememberUpdatedState(selectedOption)
    val latestOnSelected by rememberUpdatedState(onOptionSelected)
    val drag = if (draggable && enabled) Modifier.pointerInput(springs, drop, reduced) {
        with(motion) {
            hold(drop, springs, reduced, inset, haptics, ::slot,
                // The option whose middle is nearest: the one under it, or in a gap the nearer side.
                { x -> latestOptions.minByOrNull { bounds[it]?.let { rect -> abs(rect.center.x - x) } ?: Float.MAX_VALUE } },
                { latestSelected }, { latestOnSelected(it) })
        }
    } else Modifier
    // A row the finger can take is not clipped: its held indicator swells a little past the row. Others are, so the
    // indicator's overshoot stays inside.
    Box(modifier.height(height).then(if (draggable) Modifier else Modifier.clip(capsuleShape))
        .background(containerColor, capsuleShape).then(drag)) {
        if (target != null && target.width > 0 && target.height > 0) {
            IndicatorAnchor(motion, capsuleShape, edge.takeIf { dropLens == null }, drawPane = dropLens == null)
        }
        val rowDraw = if (dropLens != null && rowLayer != null) {
            Modifier.drawWithContent {
                if (size.width <= 0f || size.height <= 0f) {
                    drawContent()
                    return@drawWithContent
                }
                val rect = motion.position.value
                val liveEnergy = if (reduced) 0f else {
                    val stretchShare = abs(motion.stretch) / max(drop?.motion?.stretch ?: DEFAULT_STRETCH, 0.01f)
                    max(motion.energy.value, stretchShare.coerceIn(0f, 1f))
                }
                val nextEffect = if (target != null && rect.width > 0f && rect.height > 0f) {
                    dropLens.effect(rect, motion.swell.value, motion.stretch, motion.pivot, liveEnergy, lensPad, density)
                } else null
                if (rowLayer.renderEffect !== nextEffect) rowLayer.renderEffect = nextEffect
                val layerSize = IntSize(ceil(size.width + lensPad * 2f).toInt(), ceil(size.height + lensPad * 2f).toInt())
                rowLayer.record(size = layerSize) {
                    translate(lensPad, lensPad) { this@drawWithContent.drawContent() }
                }
                translate(-lensPad, -lensPad) { drawLayer(rowLayer) }
            }
        } else Modifier
        Row(Modifier.fillMaxSize().then(rowDraw).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
            options.forEach { option -> key(option) {
                val isSelected = option == selectedOption
                val isActive = option == (motion.hovered ?: selectedOption)
                val shownColor = when {
                    dropLens != null -> GlassContent.quiet
                    isActive && liquidStyle -> dropAccentColor(dark)
                    isActive -> MaterialTheme.colorScheme.onSecondaryContainer
                    else -> GlassContent.quiet
                }
                val contentColor by animateColorAsState(if (enabled) shownColor else shownColor.copy(alpha = .45f),
                    tween(120), label = "capsule-content")
                Box(Modifier.weight(optionWeight(option)).fillMaxHeight()
                    .onGloballyPositioned { coordinates ->
                        val origin = coordinates.positionInParent()
                        bounds[option] = Rect(origin.x, origin.y,
                            origin.x + coordinates.size.width, origin.y + coordinates.size.height)
                    }
                    .then(optionModifier(option)).clip(capsuleShape)
                    // On liquid glass the drop and the light under the finger answer a tap; a ripple would be a third.
                    .selectable(selected = isSelected, interactionSource = null,
                        indication = if (liquid) null else LocalIndication.current, enabled = enabled, role = Role.Tab,
                        onClick = { onOptionSelected(option) }),
                    contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalContentColor provides contentColor) {
                        Row(Modifier.fillMaxSize().padding(horizontal = 3.dp),
                            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                            label(option)
                        }
                    }
                }
            } }
        }
    }
}

@Composable
private fun BoxScope.IndicatorAnchor(motion: IndicatorMotion, shape: RoundedCornerShape, edge: GlassEdge?,
    drawPane: Boolean) {
    Box(Modifier.align(AbsoluteAlignment.TopLeft)
        .absoluteOffset { IntOffset(motion.position.value.left.roundToInt(), motion.position.value.top.roundToInt()) }
        .layout { measurable, _ ->
            val rect = motion.position.value
            val placeable = measurable.measure(Constraints.fixed(
                rect.width.roundToInt().coerceAtLeast(0), rect.height.roundToInt().coerceAtLeast(0)))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
        .graphicsLayer {
            scaleX = motion.swell.value * (1f + motion.stretch)
            scaleY = motion.swell.value * (1f - motion.stretch / 2f)
            transformOrigin = TransformOrigin(motion.pivot, 0.5f)
        }
        .then(if (drawPane) Modifier.background(GlassContent.pane, shape) else Modifier)
        .then(if (edge != null) Modifier.drawBehind { with(edge) { draw(shape) } } else Modifier)
        .testTag("capsule-indicator"))
}

/**
 * Where a row's indicator is and how it moves. Held by the finger it is where the finger puts it, not where the choice
 * is; let go, it goes to the choice. As a [Drop] it swells while held, and its shape follows its speed.
 */
private class IndicatorMotion(private val scope: CoroutineScope) {
    val position = Animatable(Rect.Zero, capsuleBoundsConverter)
    val swell = Animatable(1f)
    val energy = Animatable(0f)

    /** How far the drop is stretched across, as a share of its width; below 0 it is squashed. */
    var stretch by mutableFloatStateOf(0f)
        private set

    /** Where it stretches from, 0 its left edge to 1 its right: behind its motion, so its front leads. */
    var pivot by mutableFloatStateOf(0.5f)
        private set
    var held by mutableStateOf(false)
        private set
    var hovered by mutableStateOf<Any?>(null)
        private set
    private var placed: Any? = null

    /** The place it is on its way to, so the same move is not started twice. */
    private var heading: Rect? = null
    private var shaping: Job? = null
    private var energyJob: Job? = null

    private fun animateEnergy(target: Float, springs: MotionSprings, press: Boolean) {
        energyJob?.cancel()
        energyJob = scope.launch { energy.animateTo(target, if (press) springs.press() else springs.release()) }
    }

    /**
     * Goes to [target]: at once for a new [layout] (first shown, resized, options changed) or without animations,
     * else springing there from where it is at the speed it has; a [drop] lifts a little on the way. Not while held.
     */
    suspend fun settle(target: Rect, layout: Any, reduced: Boolean, springs: MotionSprings, drop: Drop?) {
        if (held) return
        if (placed != layout || reduced) {
            placed = layout
            heading = target
            position.snapTo(target)
            if (reduced) energy.snapTo(0f)
            return
        }
        if (target == heading || position.value == target) return
        heading = target
        if (drop != null) {
            shape(drop)
            animateEnergy(1f, springs, press = true)
            scope.launch {
                swell.animateTo(1f + (drop.motion.holdScale - 1f) / 2f, springs.press())
                swell.animateTo(1f, springs.release())
            }
        }
        position.animateTo(target, springs.indicator())
        if (drop != null && !held) animateEnergy(0f, springs, press = false)
    }

    /**
     * Each gesture on the row that starts on the indicator: past the touch slop sideways the indicator follows the
     * finger within the row ([inset] from its ends), ticking as it passes from one option to another ([optionAt]);
     * let go, it goes on to the nearest option's [slot] with the speed it has, which is [choose]n unless it is the
     * [chosen] one already, and the device gives one tap.
     */
    suspend fun <T> PointerInputScope.hold(drop: Drop?, springs: MotionSprings, reduced: Boolean, inset: Float,
        haptics: HapticFeedback, slot: (T) -> Rect?, optionAt: (Float) -> T?, chosen: () -> T,
        choose: (T) -> Unit) = awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val grabbed = position.value
        if (!grabbed.contains(down.position)) return@awaitEachGesture
        if (drop != null) {
            animateEnergy(1f, springs, press = true)
            scope.launch { swell.animateTo(drop.motion.holdScale, springs.press()) }
        }
        // However the gesture ends, let go of the indicator: it is cancelled when the row stops being draggable under
        // the finger, such as when the bar folds.
        try {
            val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            held = true
            if (drop != null) shape(drop)
            val half = grabbed.width / 2
            val minCentre = half + inset
            val maxCentre = size.width - half - inset
            var centre = grabbed.center.x + (start.position.x - down.position.x)
            var over = optionAt(centre)
            hovered = over
            fun follow() {
                val clamped: Float
                val shown: Float
                if (drop != null && maxCentre >= minCentre) {
                    val limit = minOf(half * 0.12f, drop.overscroll)
                    val maxExcess = limit * 3f
                    centre = centre.coerceIn(minCentre - maxExcess, maxCentre + maxExcess)
                    clamped = centre.coerceIn(minCentre, maxCentre)
                    val excess = centre - clamped
                    shown = if (limit > 0f && excess != 0f) clamped + limit * tanh(excess / (limit * 2f)) else clamped
                } else {
                    centre = if (maxCentre >= minCentre) centre.coerceIn(minCentre, maxCentre) else size.width * 0.5f
                    clamped = centre
                    shown = centre
                }
                val rect = Rect(shown - half, grabbed.top, shown + half, grabbed.bottom)
                scope.launch { if (reduced) position.snapTo(rect) else position.animateTo(rect, springs.follow()) }
                val now = optionAt(clamped)
                if (now != over) {
                    over = now
                    hovered = now
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                }
            }
            follow()
            val lifted = horizontalDrag(start.id) { change ->
                centre += change.positionChange().x
                change.consume()
                follow()
            }
            val landingTarget = if (maxCentre >= minCentre) centre.coerceIn(minCentre, maxCentre) else centre
            val landing = optionAt(landingTarget) ?: chosen()
            slot(landing)?.let { rect ->
                heading = rect
                scope.launch { if (reduced) position.snapTo(rect) else position.animateTo(rect, springs.indicator()) }
            }
            if (lifted) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
            if (landing != chosen()) choose(landing)
        } finally {
            held = false
            hovered = null
            if (drop != null) {
                animateEnergy(0f, springs, press = false)
                scope.launch { swell.animateTo(1f, springs.release()) }
            }
        }
    }

    /**
     * Keeps the drop's shape following its speed, frame by frame, until it is at rest and back in shape. The shape is
     * a damped spring pulled towards a stretch that grows with the speed: a drop that stops at once overshoots into a
     * squash and wobbles back, at the tuned damping.
     */
    private fun shape(drop: Drop) {
        if (shaping?.isActive == true) return
        shaping = scope.launch {
            val stiffness = MotionSprings.DEFORM_STIFFNESS
            val friction = 2f * drop.motion.deformDamping * sqrt(stiffness)
            var rate = 0f
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val step = ((now - last) / NANOS_PER_SECOND).coerceIn(0f, MAX_STEP)
                last = now
                val speed = position.velocity.center.x
                val goal = drop.motion.stretch * (1f - exp(-abs(speed) / drop.fullSpeed))
                rate += (stiffness * (goal - stretch) - friction * rate) * step
                stretch += rate * step
                pivot = 0.5f - PIVOT_REACH * tanh(speed / drop.fullSpeed)
                if (!held && !position.isRunning && abs(stretch) < AT_REST && abs(rate) < AT_REST) break
            }
            stretch = 0f
            pivot = 0.5f
        }
    }
}

/** An indicator on liquid glass: [motion]'s numbers, stretch speed, and rubber-band overscroll in pixels. */
private class Drop(val motion: GlassMotion, val fullSpeed: Float, val overscroll: Float)

/** The speed, in dp a second, at which a drop is stretched most of the way (63%) to its most. */
private val DROP_FULL_SPEED = 1200.dp

/** Extra horizontal rubber-band travel past the first and last tab edges for a liquid drop. */
private val DROP_OVERSCROLL = 3.dp

/** Extra transparent space around the option row layer so the swollen drop and rim light are not clipped. */
private val DROP_LAYER_PAD = 28.dp
private const val DEFAULT_STRETCH = 0.22f

/** How far behind its middle a moving drop stretches from, as a share of its width. */
private const val PIVOT_REACH = 0.25f

/** A frame longer than this is taken as this long, so a stall does not throw the shape. */
private const val MAX_STEP = 1f / 30f
private const val NANOS_PER_SECOND = 1e9f
private const val AT_REST = 0.001f
