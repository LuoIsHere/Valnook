package dev.valnook.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector4D
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

internal val capsuleBoundsConverter = TwoWayConverter<Rect, AnimationVector4D>(
    convertToVector = { AnimationVector4D(it.left, it.top, it.right, it.bottom) },
    convertFromVector = { Rect(it.v1, it.v2, it.v3, it.v4) },
)

/**
 * One moving indicator; option hit areas and accessibility selection stay stationary. The indicator springs to the
 * chosen option. With [draggable] the finger can also take it: held, it follows sideways within the row, ticks as it
 * passes the middle of an option, and when let go lands on the nearest option, which is then chosen. On liquid glass
 * it swells a little while held and stretches with its speed, like a drop. With animations turned off it goes
 * straight to its place and does not swell.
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
    val liquid = LocalOnLiquidGlass.current
    val reduced = rememberReducedMotion()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val motion = remember { IndicatorMotion(scope) }
    // Let go, it goes to the choice as well: the one it was dropped on, or back to the old one if that was not taken.
    if (target != null) LaunchedEffect(target, geometry, motion.held) { motion.settle(target, geometry, reduced) }
    val latestOptions by rememberUpdatedState(options)
    val latestSelected by rememberUpdatedState(selectedOption)
    val latestOnSelected by rememberUpdatedState(onOptionSelected)
    val drag = if (draggable && enabled) Modifier.pointerInput(liquid, reduced) {
        with(motion) {
            hold(liquid && !reduced, reduced, inset, haptics, ::slot,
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
            Box(Modifier.align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset(motion.position.value.left.roundToInt(), motion.position.value.top.roundToInt()) }
                .layout { measurable, _ ->
                    val rect = motion.position.value
                    val placeable = measurable.measure(Constraints.fixed(
                        rect.width.roundToInt().coerceAtLeast(0), rect.height.roundToInt().coerceAtLeast(0)))
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }
                .graphicsLayer {
                    scaleX = motion.swell.value + motion.stretch.value
                    scaleY = motion.swell.value - motion.stretch.value / 2
                }
                .background(GlassContent.pane, capsuleShape)
                .testTag("capsule-indicator"))
        }
        Row(Modifier.fillMaxSize().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
            options.forEach { option -> key(option) {
                val isSelected = option == selectedOption
                val shownColor = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else GlassContent.quiet
                val contentColor by animateColorAsState(if (enabled) shownColor else shownColor.copy(alpha = .45f),
                    tween(120), label = "capsule-content")
                Box(Modifier.weight(optionWeight(option)).fillMaxHeight()
                    .onGloballyPositioned { coordinates ->
                        val origin = coordinates.positionInParent()
                        bounds[option] = Rect(origin.x, origin.y,
                            origin.x + coordinates.size.width, origin.y + coordinates.size.height)
                    }
                    .then(optionModifier(option)).clip(capsuleShape)
                    .selectable(selected = isSelected, enabled = enabled, onClick = { onOptionSelected(option) }, role = Role.Tab),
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

/**
 * Where a row's indicator is and how it moves. Held by the finger it is where the finger puts it, not where the choice
 * is; let go, it goes to the choice. On liquid glass a held indicator swells a little and stretches with its speed,
 * like a drop.
 */
private class IndicatorMotion(private val scope: CoroutineScope) {
    val position = Animatable(Rect.Zero, capsuleBoundsConverter)
    val swell = Animatable(1f)
    val stretch = Animatable(0f)
    var held by mutableStateOf(false)
        private set
    private var placed: Any? = null

    /**
     * Goes to [target]: at once for a new [layout] (first shown, resized, options changed) or without animations,
     * else springing there from where it is at the speed it has. Not while held.
     */
    suspend fun settle(target: Rect, layout: Any, reduced: Boolean) {
        if (held) return
        if (placed != layout || reduced) {
            placed = layout
            position.snapTo(target)
        } else position.animateTo(target, MotionSprings.indicator())
    }

    /**
     * Each gesture on the row that starts on the indicator: past the touch slop sideways the indicator follows the
     * finger within the row ([inset] from its ends), ticking as it passes from one option to another ([optionAt]);
     * let go, it is thrown to the nearest option's [slot], which is [choose]n unless it is the [chosen] one already.
     * A [drop] swells while held and stretches with speed.
     */
    suspend fun <T> PointerInputScope.hold(drop: Boolean, reduced: Boolean, inset: Float, haptics: HapticFeedback,
        slot: (T) -> Rect?, optionAt: (Float) -> T?, chosen: () -> T, choose: (T) -> Unit) = awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val grabbed = position.value
        if (!grabbed.contains(down.position)) return@awaitEachGesture
        if (drop) scope.launch { swell.animateTo(INDICATOR_SWELL, MotionSprings.press()) }
        // However the gesture ends, let go of the indicator: it is cancelled when the row stops being draggable under
        // the finger, such as when the bar folds.
        try {
            val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            held = true
            val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
            val half = grabbed.width / 2
            var centre = grabbed.center.x + (start.position.x - down.position.x)
            var over = optionAt(centre)
            fun follow() {
                centre = centre.coerceIn(half + inset, size.width - half - inset)
                val rect = Rect(centre - half, grabbed.top, centre + half, grabbed.bottom)
                scope.launch { position.snapTo(rect) }
                val now = optionAt(centre)
                if (now != over) {
                    over = now
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                }
            }
            follow()
            horizontalDrag(start.id) { change ->
                centre += change.positionChange().x
                tracker.addPosition(change.uptimeMillis, change.position)
                change.consume()
                if (drop) {
                    val speed = abs(tracker.calculateVelocity().x)
                    scope.launch { stretch.snapTo((speed / STRETCH_SPEED).coerceAtMost(MAX_STRETCH)) }
                }
                follow()
            }
            val velocity = tracker.calculateVelocity().x
            val landing = optionAt(centre) ?: chosen()
            slot(landing)?.let { rect ->
                scope.launch {
                    if (reduced) position.snapTo(rect)
                    else position.animateTo(rect, MotionSprings.indicator(), Rect(velocity, 0f, velocity, 0f))
                }
            }
            if (landing != chosen()) choose(landing)
        } finally {
            held = false
            if (drop) scope.launch {
                launch { stretch.animateTo(0f, MotionSprings.release()) }
                swell.animateTo(1f, MotionSprings.release())
            }
        }
    }
}

/** How far a held indicator swells on liquid glass. */
private const val INDICATOR_SWELL = 1.10f

/** The finger speed, in pixels a second, at which a dragged indicator is stretched by one whole of its size. */
private const val STRETCH_SPEED = 8000f

/** No more than this is added across, and half of it taken off the height. */
private const val MAX_STRETCH = 0.10f
