package dev.valnook.designsystem

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.Color
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs

/**
 * A row of [ReorderList]. Rows only swap with neighbours of the same [section]; a [header] row is drawn by
 * the list's headerContent and never moves.
 */
data class ReorderItem(val key: String, val title: String, val subtitle: String = "",
    val section: String = "", val header: Boolean = false)

@Composable
fun SortIcon(modifier: Modifier = Modifier) {
    FaIcon(FaIcons.sort, null, modifier.size(22.dp))
}

/**
 * Stable keys and a fixed screen-space drag position prevent animated neighbours from pulling the row.
 * Header rows span the full width; the drag strip is cut away over them, so their trailing actions stay tappable.
 * [listHeader] comes before the rows and scrolls with them, such as a note about the list under a glass title bar.
 * A row dragged near the edge of what [contentPadding] leaves clear scrolls the list, before it goes under a bar.
 */
@Composable
fun ReorderList(items: List<ReorderItem>, onReorder: (List<String>) -> Unit,
    reorderLabel: String, moveUpLabel: String, moveDownLabel: String,
    modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    leadingContent: (@Composable (ReorderItem) -> Unit)? = null,
    headerContent: (@Composable (ReorderItem) -> Unit)? = null,
    /** Rows take the colour of what holds them (a page, card, dialog or sheet) unless given one. */
    rowColor: Color = Color.Transparent,
    /** The row being dragged: lighter, rounded and raised, so it reads over its neighbours anywhere. */
    draggedColor: Color = Color.Unspecified,
    dividerInset: Dp = 0.dp,
    listHeader: (@Composable () -> Unit)? = null) {
    val listState = rememberLazyListState()
    // The rows' places in the list come after the header's.
    val firstRow = if (listHeader != null) 1 else 0
    val latestItems by rememberUpdatedState(items)
    val latestReorder by rememberUpdatedState(onReorder)
    var order by remember { mutableStateOf(items.map { it.key }) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var pressedKey by remember { mutableStateOf<String?>(null) }
    var pressedY by remember { mutableFloatStateOf(0f) }
    var startOffset by remember { mutableFloatStateOf(0f) }
    var distance by remember { mutableFloatStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val threshold = with(density) { 4.dp.toPx() }
    val edgeMargin = with(density) { 48.dp.toPx() }
    val scrollSpeed = with(density) { 240.dp.toPx() }
    val byKey = items.associateBy { it.key }

    LaunchedEffect(items.map { it.key }, dragged) {
        if (dragged == null) order = items.map { it.key }
    }
    /** Whether [key] may trade places with [neighbour]: both movable rows of one section. */
    fun swappable(key: String, neighbour: String?): Boolean {
        val rows = latestItems.associateBy { it.key }
        val other = neighbour?.let(rows::get) ?: return false
        return !other.header && other.section == rows[key]?.section
    }
    fun reorderAtPointer() {
        val key = dragged ?: return
        val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val from = order.indexOf(key)
        if (from < 0 || info.index != from + firstRow) return // Wait for the preceding swap to be measured.
        val center = startOffset + distance + info.size / 2f
        val previous = order.getOrNull(from - 1)?.takeIf { swappable(key, it) }
            ?.let { id -> listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } }
        val next = order.getOrNull(from + 1)?.takeIf { swappable(key, it) }
            ?.let { id -> listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } }
        val target = when {
            previous != null && center < previous.offset + previous.size / 2f - threshold -> from - 1
            next != null && center > next.offset + next.size / 2f + threshold -> from + 1
            else -> from
        }
        if (target != from) {
            // Keep the viewport fixed: retaining the first visible key would scroll with a dragged first row.
            listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
            order = order.toMutableList().apply { add(target, removeAt(from)) }
        }
    }
    fun finish(commit: Boolean) {
        if (commit && dragged != null) latestReorder(order)
        else order = latestItems.map { it.key }
        dragged = null
        distance = 0f
    }
    LaunchedEffect(dragged) {
        if (dragged == null) return@LaunchedEffect
        var previousFrame = withFrameNanos { it }
        while (dragged != null) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - previousFrame) / 1_000_000_000f).coerceIn(0f, .05f)
            previousFrame = frame
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == dragged } ?: continue
            val layout = listState.layoutInfo
            val center = startOffset + distance + info.size / 2f
            val margin = edgeMargin.coerceAtMost(info.size.toFloat())
            // Offsets start where the top padding ends; what lies in the padding is under a bar.
            val delta = when {
                center < margin -> -scrollSpeed * seconds
                center > layout.viewportEndOffset - layout.afterContentPadding - margin -> scrollSpeed * seconds
                else -> 0f
            }
            if (abs(delta) > 0 && listState.scrollBy(delta) != 0f) reorderAtPointer()
        }
    }
    Box(modifier) {
        LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = contentPadding) {
            if (listHeader != null) item(key = LIST_HEADER_KEY) { listHeader() }
            items(order, key = { it }) { key ->
                val item = byKey[key] ?: return@items
                if (item.header) {
                    Box(Modifier.fillMaxWidth().animateItem(fadeInSpec = null, placementSpec = tween(140), fadeOutSpec = null)) {
                        headerContent?.invoke(item)
                    }
                    return@items
                }
                val dragging = dragged == key
                val index = order.indexOf(key)
                val canMoveUp = enabled && swappable(key, order.getOrNull(index - 1))
                val canMoveDown = enabled && swappable(key, order.getOrNull(index + 1))
                Column(Modifier.fillMaxWidth()
                    .animateItem(fadeInSpec = null, placementSpec = if (dragging) null else tween(140), fadeOutSpec = null)
                    .graphicsLayer {
                        val offset = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.offset ?: 0
                        translationY = if (dragging) startOffset + distance - offset else 0f
                    }.zIndex(if (dragging) 1f else 0f)) {
                    Surface(color = if (dragging) draggedColor.takeOrElse { MaterialTheme.colorScheme.surfaceContainerHighest }
                        else rowColor.takeOrElse { Color.Transparent },
                        shape = if (dragging) RoundedCornerShape(12.dp) else RectangleShape,
                        shadowElevation = if (dragging) 6.dp else 0.dp) {
                        Row(Modifier.fillMaxWidth().testTag("sort-row-$key").padding(start = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (leadingContent != null) { leadingContent(item); Spacer(Modifier.width(8.dp)) }
                            Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                                Text(item.title, style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (item.subtitle.isNotBlank()) Text(item.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val handleColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
                            FaIcon(FaIcons.gripLines, null, Modifier.size(48.dp).testTag("sort-handle-$key").semantics {
                                contentDescription = reorderLabel
                                customActions = listOf(
                                    CustomAccessibilityAction(moveUpLabel) {
                                        if (canMoveUp) latestReorder(order.toMutableList().apply { add(index - 1, removeAt(index)) })
                                        canMoveUp
                                    },
                                    CustomAccessibilityAction(moveDownLabel) {
                                        if (canMoveDown) latestReorder(order.toMutableList().apply { add(index + 1, removeAt(index)) })
                                        canMoveDown
                                    })
                                if (!enabled) disabled()
                            }.padding(14.dp), handleColor)
                        }
                    }
                    HorizontalDivider(Modifier.padding(start = dividerInset), color = MaterialTheme.colorScheme.surfaceContainer)
                }
            }
        }
        // Keep the gesture owner outside lazy items: scrolling can dispose a moving row's pointer node. The strip
        // starts where the list does, the rows' offsets where its top padding ends: a row lies in the strip at its
        // offset less the viewport's start, which is minus that padding.
        Box(Modifier.align(Alignment.CenterEnd).width(48.dp).fillMaxHeight().graphicsLayer {
            // A clipped layer is not hit outside its shape, so touches on header rows, and on the list's header,
            // reach what is there.
            val headers = latestItems.filter { it.header }.map { it.key }.toSet() + LIST_HEADER_KEY
            val start = listState.layoutInfo.viewportStartOffset
            val gaps = listState.layoutInfo.visibleItemsInfo.filter { it.key in headers }
                .map { (it.offset - start).toFloat()..(it.offset + it.size - start).toFloat() }
            clip = gaps.isNotEmpty()
            shape = StripWithout(gaps)
        }.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressedY = down.position.y
                val y = down.position.y + listState.layoutInfo.viewportStartOffset
                pressedKey = listState.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }
                    ?.key as? String
            }
        }.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            detectVerticalDragGestures(onDragStart = {
                // Only a row moves: not a section's header, nor the list's.
                if (latestItems.none { it.key == pressedKey && !it.header }) return@detectVerticalDragGestures
                listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == pressedKey }?.let { info ->
                    dragged = pressedKey
                    startOffset = info.offset.toFloat()
                    distance = it.y - pressedY
                }
            }, onDragEnd = { finish(true) }, onDragCancel = { finish(false) },
                onVerticalDrag = { change, _ ->
                    change.consume()
                    if (dragged != null) { distance = change.position.y - pressedY; reorderAtPointer() }
                })
        })
    }
}

/** The drag strip minus the vertical [gaps] (in the strip's own coordinates). */
private class StripWithout(private val gaps: List<ClosedFloatingPointRange<Float>>) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            gaps.forEach { addRect(Rect(0f, it.start.coerceIn(0f, size.height), size.width, it.endInclusive.coerceIn(0f, size.height))) }
        }
        return Outline.Generic(path)
    }
}

/** The header's key, kept apart from the rows' keys, which are the callers' ids. */
private const val LIST_HEADER_KEY = "reorder-list-header"
