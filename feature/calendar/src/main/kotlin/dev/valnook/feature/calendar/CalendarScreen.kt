package dev.valnook.feature.calendar

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.AccountAvatar
import dev.valnook.designsystem.CategoryIcon
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.LocalGainLossPalette
import dev.valnook.designsystem.LocalPageTopSpace
import dev.valnook.designsystem.LocalTagPalette
import dev.valnook.designsystem.MotionSprings
import dev.valnook.designsystem.PageFailure
import dev.valnook.designsystem.PageLoading
import dev.valnook.designsystem.RowChevron
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SyncTopBarScrolled
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookFilterChip
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.designsystem.rememberReducedMotion
import dev.valnook.domain.calendar.CalendarBillsSummary
import dev.valnook.domain.calendar.CalendarCreditEvent
import dev.valnook.domain.calendar.CalendarDayDetail
import dev.valnook.domain.calendar.CalendarDayReturn
import dev.valnook.domain.calendar.CalendarDaySummary
import dev.valnook.domain.calendar.CalendarDepositEvent
import dev.valnook.domain.calendar.CalendarDotKind
import dev.valnook.domain.calendar.CalendarInstrumentReturn
import dev.valnook.domain.calendar.CalendarLayerFilter
import dev.valnook.domain.calendar.CalendarMonthData
import dev.valnook.domain.calendar.CalendarRecurringEvent
import dev.valnook.domain.calendar.CreditCalendarEventKind
import dev.valnook.domain.calendar.RecurringCalendarStatus
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.time.CivilDate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.pow

private const val PAGER_CENTER = 1200
private const val PAGER_COUNT = 2401
private val CELL_HEIGHT = 54.dp
private val ROW_GAP = 2.dp
private val ROW_STRIDE = CELL_HEIGHT + ROW_GAP

private val DOT_CREDIT_LIGHT = Color(0xFFD6513E)
private val DOT_CREDIT_DARK = Color(0xFFFF8F7A)
private val DOT_RECURRING_LIGHT = Color(0xFF287A96)
private val DOT_RECURRING_DARK = Color(0xFF72C6E0)
private val DOT_DEPOSIT_LIGHT = Color(0xFF1A8463)
private val DOT_DEPOSIT_DARK = Color(0xFF6BD4B0)

@Composable
fun CalendarScreen(
    vm: CalendarViewModel,
    onToolbarChange: (CalendarToolbarState?) -> Unit,
    onOpenInstrument: (Long) -> Unit,
    onOpenCash: (accountId: Long, cashAccountId: Long) -> Unit,
    onOpenRecurring: (Long) -> Unit,
    onOpenBill: (Long) -> Unit,
    onOpenDeposit: (accountId: Long, depositId: Long) -> Unit,
    onOpenBillsDay: (Long) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val toolbar = remember(vm, state.showTodayAction, state.filter) {
        CalendarToolbarState(state.showTodayAction, state.filter, vm::jumpToToday, vm::setFilter)
    }
    SideEffect { onToolbarChange(toolbar) }
    DisposableEffect(onToolbarChange) { onDispose { onToolbarChange(null) } }

    val locale = LocalConfiguration.current.locales[0]
    val mondayFirst = locale.language == "zh"
    val anchorMonth = remember { CalendarMonthKey.ofEpochDay(state.todayEpochDay) }
    val pagerState = rememberPagerState(
        initialPage = PAGER_CENTER + anchorMonth.monthsUntil(state.displayedMonth),
        pageCount = { PAGER_COUNT },
    )
    LaunchedEffect(state.displayedMonth) {
        val target = (PAGER_CENTER + anchorMonth.monthsUntil(state.displayedMonth)).coerceIn(0, PAGER_COUNT - 1)
        if (pagerState.currentPage != target) pagerState.animateScrollToPage(target)
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.distinctUntilChanged().collect { page ->
            vm.showMonth(anchorMonth.plusMonths(page - PAGER_CENTER))
        }
    }

    val reducedMotion = rememberReducedMotion()
    val foldSpring = MotionSprings.current.fold<Float>()
    val scope = rememberCoroutineScope()
    val collapseProgress = remember { Animatable(if (state.expanded) 0f else 1f) }
    LaunchedEffect(state.expanded, reducedMotion) {
        val target = if (state.expanded) 0f else 1f
        if (collapseProgress.value != target) {
            if (reducedMotion) collapseProgress.snapTo(target)
            else collapseProgress.animateTo(target, foldSpring)
        }
    }

    val density = LocalDensity.current
    val gridRows = monthRowCount(state.displayedMonth, mondayFirst)
    val rangePx = with(density) { (ROW_STRIDE * (gridRows - 1).coerceAtLeast(0)).toPx() }.coerceAtLeast(1f)
    val nestedConnection = remember(collapseProgress, rangePx, reducedMotion, foldSpring) {
        CalendarCollapseConnection(
            progress = collapseProgress,
            rangePx = { rangePx },
            reducedMotion = { reducedMotion },
            foldSpring = { foldSpring },
            scope = scope,
            onTarget = { collapsed -> vm.setExpanded(!collapsed) },
        )
    }
    var monthPickerOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val padding = pageContentPadding()
    // The calendar card stays pinned under the top bar, so detail scrolling must not frost empty space above it.
    SyncTopBarScrolled { false }
    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).nestedScroll(nestedConnection)) {
        val monthData = (state.content as? CalendarContentState.Ready)?.month
        CalendarGridCard(
            state = state,
            anchorMonth = anchorMonth,
            pagerState = pagerState,
            collapseProgress = { collapseProgress.value },
            rangePx = rangePx,
            onDragDelta = { delta ->
                scope.launch { collapseProgress.snapTo((collapseProgress.value - delta / rangePx).coerceIn(0f, 1f)) }
            },
            onDragEnd = { velocity -> nestedConnection.settle(velocity) },
            mondayFirst = mondayFirst,
            locale = locale,
            onPickMonth = { monthPickerOpen = true },
            onStepMonth = { delta -> vm.showMonth(state.displayedMonth.plusMonths(delta)) },
            onSelectDay = vm::selectDay,
            onToggleExpanded = { vm.setExpanded(!state.expanded) },
        )
        if (monthData != null) MonthSummaryBar(monthData, state.filter, onClearFilter = { vm.setFilter(CalendarLayerFilter.ALL) })
        CalendarDetailArea(
            state = state,
            locale = locale,
            listState = listState,
            bottomPadding = padding.calculateBottomPadding(),
            onRetry = vm::retry,
            onOpenInstrument = onOpenInstrument,
            onOpenCash = onOpenCash,
            onOpenRecurring = onOpenRecurring,
            onOpenBill = onOpenBill,
            onOpenDeposit = onOpenDeposit,
            onOpenBillsDay = onOpenBillsDay,
        )
    }
    if (monthPickerOpen) {
        MonthYearPickerDialog(
            current = state.displayedMonth,
            locale = locale,
            onSelect = { month -> monthPickerOpen = false; vm.showMonth(month) },
            onDismiss = { monthPickerOpen = false },
        )
    }
}

@Composable
private fun CalendarDetailArea(
    state: CalendarUiState,
    locale: Locale,
    listState: androidx.compose.foundation.lazy.LazyListState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onRetry: () -> Unit,
    onOpenInstrument: (Long) -> Unit,
    onOpenCash: (Long, Long) -> Unit,
    onOpenRecurring: (Long) -> Unit,
    onOpenBill: (Long) -> Unit,
    onOpenDeposit: (Long, Long) -> Unit,
    onOpenBillsDay: (Long) -> Unit,
) {
    when (state.content) {
        CalendarContentState.Loading -> CompositionLocalProvider(LocalPageTopSpace provides 0.dp) {
            PageLoading()
        }
        CalendarContentState.Failed -> CompositionLocalProvider(LocalPageTopSpace provides 0.dp) {
            PageFailure(stringResource(R.string.calendar_load_failed), onRetry)
        }
        is CalendarContentState.Ready -> DayDetailList(
            state = state,
            detail = state.selectedDetail,
            locale = locale,
            listState = listState,
            bottomPadding = bottomPadding,
            onOpenInstrument = onOpenInstrument,
            onOpenCash = onOpenCash,
            onOpenRecurring = onOpenRecurring,
            onOpenBill = onOpenBill,
            onOpenDeposit = onOpenDeposit,
            onOpenBillsDay = onOpenBillsDay,
        )
    }
}

private class CalendarCollapseConnection(
    private val progress: Animatable<Float, *>,
    private val rangePx: () -> Float,
    private val reducedMotion: () -> Boolean,
    private val foldSpring: () -> androidx.compose.animation.core.SpringSpec<Float>,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val onTarget: (collapsed: Boolean) -> Unit,
) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y >= 0f || progress.value >= 1f) return Offset.Zero
        val range = rangePx()
        val next = (progress.value - available.y / range).coerceIn(0f, 1f)
        val consumedY = -(next - progress.value) * range
        scope.launch { progress.snapTo(next) }
        return Offset(0f, consumedY)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (available.y <= 0f || progress.value <= 0f) return Offset.Zero
        val range = rangePx()
        val next = (progress.value - available.y / range).coerceIn(0f, 1f)
        val consumedY = -(next - progress.value) * range
        scope.launch { progress.snapTo(next) }
        return Offset(0f, consumedY)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val current = progress.value
        if (current <= 0f || current >= 1f) return Velocity.Zero
        settle(available.y)
        return available
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        val current = progress.value
        if (current > 0f && current < 1f) settle(available.y)
        return Velocity.Zero
    }

    fun settle(velocityY: Float) {
        val collapse = when {
            velocityY < -400f -> true
            velocityY > 400f -> false
            else -> progress.value >= 0.5f
        }
        val target = if (collapse) 1f else 0f
        onTarget(collapse)
        scope.launch {
            if (reducedMotion()) progress.snapTo(target)
            else progress.animateTo(target, foldSpring())
        }
    }
}

@Composable
private fun CalendarGridCard(
    state: CalendarUiState,
    anchorMonth: CalendarMonthKey,
    pagerState: androidx.compose.foundation.pager.PagerState,
    collapseProgress: () -> Float,
    rangePx: Float,
    onDragDelta: (Float) -> Unit,
    onDragEnd: (Float) -> Unit,
    mondayFirst: Boolean,
    locale: Locale,
    onPickMonth: () -> Unit,
    onStepMonth: (Int) -> Unit,
    onSelectDay: (Long) -> Unit,
    onToggleExpanded: () -> Unit,
) {
    val dragDelta by rememberUpdatedState(onDragDelta)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val progress = collapseProgress()
    val density = LocalDensity.current
    val rows = monthRowCount(state.displayedMonth, mondayFirst)
    val gridHeight = lerp(ROW_STRIDE * rows - ROW_GAP, CELL_HEIGHT, progress)
    val rowStridePx = with(density) { ROW_STRIDE.toPx() }
    val expanded = progress < 0.5f
    GlassCard(
        Modifier.fillMaxWidth().padding(horizontal = Space.md).testTag("calendar-card")
            .draggable(
                orientation = Orientation.Vertical,
                state = rememberDraggableState { delta -> dragDelta(delta) },
                onDragStopped = { velocity -> dragEnd(velocity) },
            ),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            CalendarCardHeader(
                month = state.displayedMonth,
                locale = locale,
                expanded = expanded,
                progress = progress,
                onPickMonth = onPickMonth,
                onStepMonth = onStepMonth,
                onToggleExpanded = onToggleExpanded,
            )
            WeekdayHeader(mondayFirst, locale)
            Box(Modifier.fillMaxWidth().height(gridHeight).clipToBounds()) {
                HorizontalPager(pagerState, beyondViewportPageCount = 1) { page ->
                    val month = anchorMonth.plusMonths(page - PAGER_CENTER)
                    val pageData = state.monthCache[month]
                    val pageHasSynced = pageData?.hasSyncedHoldings
                        ?: (state.content as? CalendarContentState.Ready)?.month?.hasSyncedHoldings
                        ?: false
                    MonthGrid(
                        month = month,
                        todayDay = state.todayEpochDay,
                        selectedDay = state.selectedEpochDay,
                        filter = state.filter,
                        hasSynced = pageHasSynced,
                        summaries = pageData?.daySummaries.orEmpty(),
                        mondayFirst = mondayFirst,
                        collapseProgress = progress,
                        rowStridePx = rowStridePx,
                        onSelectDay = onSelectDay,
                    )
                }
            }
            if (rangePx > 0f && state.filter != CalendarLayerFilter.RETURNS) {
                CalendarDotLegend(Modifier.padding(top = 6.dp))
            }
        }
    }
}

@Composable
private fun CalendarCardHeader(
    month: CalendarMonthKey,
    locale: Locale,
    expanded: Boolean,
    progress: Float,
    onPickMonth: () -> Unit,
    onStepMonth: (Int) -> Unit,
    onToggleExpanded: () -> Unit,
) {
    val prevDesc = stringResource(R.string.calendar_prev_month)
    val nextDesc = stringResource(R.string.calendar_next_month)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ onStepMonth(-1) }, Modifier.size(32.dp).semantics { contentDescription = prevDesc }) {
            FaIcon(FaIcons.chevronLeft, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(
            Modifier.clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onPickMonth)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag("calendar-month-picker"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(monthTitle(month, locale), style = MaterialTheme.typography.titleMedium)
            FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton({ onStepMonth(1) }, Modifier.size(32.dp).semantics { contentDescription = nextDesc }) {
            FaIcon(FaIcons.chevronRight, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.weight(1f))
        Box(
            Modifier.clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onToggleExpanded)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag("calendar-collapse-toggle"),
        ) {
            FaIcon(
                FaIcons.chevronDown,
                stringResource(if (expanded) R.string.calendar_collapse else R.string.calendar_expand),
                Modifier.size(16.dp).graphicsLayer { rotationZ = -90f * progress },
            )
        }
    }
}

@Composable
private fun WeekdayHeader(mondayFirst: Boolean, locale: Locale) {
    val days = remember(mondayFirst) {
        if (mondayFirst) listOf(
            DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY,
        ) else listOf(
            DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY,
        )
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        days.forEach { day ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    day.getDisplayName(TextStyle.NARROW, locale),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun monthRowCount(month: CalendarMonthKey, mondayFirst: Boolean): Int {
    val firstDay = CivilDate(month.year, month.month, 1).epochDay()
    val lead = if (mondayFirst) CivilDate.dayOfWeek(firstDay) else (CivilDate.dayOfWeek(firstDay) + 1) % 7
    val daysInMonth = CivilDate.daysInMonth(month.year, month.month)
    return ((lead + daysInMonth + 6) / 7).coerceAtLeast(5)
}

@Composable
private fun MonthGrid(
    month: CalendarMonthKey,
    todayDay: Long,
    selectedDay: Long,
    filter: CalendarLayerFilter,
    hasSynced: Boolean,
    summaries: Map<Long, CalendarDaySummary>,
    mondayFirst: Boolean,
    collapseProgress: Float,
    rowStridePx: Float,
    onSelectDay: (Long) -> Unit,
) {
    val firstDay = CivilDate(month.year, month.month, 1).epochDay()
    val lead = if (mondayFirst) CivilDate.dayOfWeek(firstDay) else (CivilDate.dayOfWeek(firstDay) + 1) % 7
    val daysInMonth = CivilDate.daysInMonth(month.year, month.month)
    val rows = ((lead + daysInMonth + 6) / 7).coerceAtLeast(5)
    val startDay = firstDay - lead
    val selectedRow = if (selectedDay in startDay until (startDay + rows * 7L)) {
        ((selectedDay - startDay) / 7L).toInt()
    } else {
        0
    }
    Column(
        Modifier.fillMaxWidth().graphicsLayer { translationY = -selectedRow * rowStridePx * collapseProgress },
        verticalArrangement = Arrangement.spacedBy(ROW_GAP),
    ) {
        repeat(rows) { row ->
            val rowAlpha = if (row == selectedRow) 1f else (1f - collapseProgress * 1.6f).coerceIn(0f, 1f)
            Row(Modifier.fillMaxWidth().graphicsLayer { alpha = rowAlpha }) {
                repeat(7) { col ->
                    val epochDay = startDay + row * 7L + col
                    val inMonth = epochDay in firstDay until (firstDay + daysInMonth)
                    CalendarDayCell(
                        epochDay = epochDay,
                        inMonth = inMonth,
                        isToday = epochDay == todayDay,
                        isSelected = epochDay == selectedDay,
                        filter = filter,
                        hasSynced = hasSynced,
                        summary = summaries[epochDay],
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectDay(epochDay) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CalendarDotLegend(modifier: Modifier = Modifier) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val items = listOf(
        (if (dark) DOT_CREDIT_DARK else DOT_CREDIT_LIGHT) to R.string.calendar_legend_credit,
        (if (dark) DOT_RECURRING_DARK else DOT_RECURRING_LIGHT) to R.string.calendar_legend_recurring,
        (if (dark) DOT_DEPOSIT_DARK else DOT_DEPOSIT_LIGHT) to R.string.calendar_legend_deposits,
    )
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { (color, labelRes) ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
                Text(stringResource(labelRes), style = MaterialTheme.typography.labelSmall, color = muted)
            }
        }
    }
}

@Composable
private fun CalendarDayCell(
    epochDay: Long,
    inMonth: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    filter: CalendarLayerFilter,
    hasSynced: Boolean,
    summary: CalendarDaySummary?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalGainLossPalette.current
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val dayNumber = CivilDate.of(epochDay).day.toString()
    val alpha = if (inMonth) 1f else 0.35f
    val cellBorder = if (isSelected) colors.primary else Color.Transparent
    val cellBg = when {
        isSelected -> colors.primary.copy(alpha = if (dark) 0.16f else 0.08f)
        isToday -> colors.primary.copy(alpha = if (dark) 0.10f else 0.05f)
        else -> Color.Transparent
    }
    val badgeBg = when {
        isSelected -> colors.primary
        isToday -> colors.surfaceContainerHighest
        else -> Color.Transparent
    }
    val dayTextColor = when {
        isSelected -> colors.onPrimary
        isToday -> colors.primary
        else -> colors.onSurface.copy(alpha = alpha)
    }
    Column(
        modifier
            .height(CELL_HEIGHT)
            .clip(RoundedCornerShape(10.dp))
            .background(cellBg)
            .border(if (isSelected) 1.5.dp else 0.dp, cellBorder, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag("calendar-day-$epochDay")
            .padding(vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            Modifier.size(width = 24.dp, height = 18.dp).clip(RoundedCornerShape(50)).background(badgeBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                dayNumber,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (isToday || isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    fontFeatureSettings = "tnum",
                ),
                color = dayTextColor,
                maxLines = 1,
            )
        }
        val showReturns = hasSynced && filter != CalendarLayerFilter.EVENTS
        val pnl = summary?.returnMinor
        val summaryCurrency = summary?.returnCurrency
        if (showReturns && pnl != null && pnl != 0L && summaryCurrency != null) {
            val color = if (pnl > 0L) palette.gain else palette.loss
            Text(
                compactReturnText(pnl, summaryCurrency),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                color = color.copy(alpha = alpha),
                maxLines = 1,
                softWrap = false,
                autoSize = TextAutoSize.StepBased(8.sp, 10.sp, 0.5.sp),
            )
        } else {
            Box(Modifier.height(14.dp))
        }
        val showDots = filter != CalendarLayerFilter.RETURNS && summary?.dots?.isNotEmpty() == true
        if (showDots) {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                summary.dots.take(3).forEach { kind ->
                    val dotColor = when (kind) {
                        CalendarDotKind.CREDIT -> if (dark) DOT_CREDIT_DARK else DOT_CREDIT_LIGHT
                        CalendarDotKind.RECURRING -> if (dark) DOT_RECURRING_DARK else DOT_RECURRING_LIGHT
                        CalendarDotKind.DEPOSIT -> if (dark) DOT_DEPOSIT_DARK else DOT_DEPOSIT_LIGHT
                    }
                    Box(Modifier.size(4.dp).clip(CircleShape).background(dotColor.copy(alpha = alpha)))
                }
            }
        } else {
            Box(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun MonthSummaryBar(
    data: CalendarMonthData,
    filter: CalendarLayerFilter,
    onClearFilter: () -> Unit,
) {
    val palette = LocalGainLossPalette.current
    val showReturnsSummary = filter != CalendarLayerFilter.EVENTS && data.hasSyncedHoldings && data.baseCurrency != null
    val showDueSummary = filter != CalendarLayerFilter.RETURNS && data.remainingDueCount > 0
    val showFilterPill = filter != CalendarLayerFilter.ALL
    if (!showReturnsSummary && !showDueSummary && !showFilterPill) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.md, vertical = 8.dp).testTag("calendar-summary"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            val base = data.baseCurrency
            if (showReturnsSummary && base != null) {
                val total = data.monthReturnMinor
                if (total != null) {
                    val color = pnlColor(total, palette)
                    Text(
                        stringResource(R.string.calendar_month_return, signedAmount(total, base)),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        color = color,
                    )
                } else {
                    Text(
                        stringResource(R.string.calendar_month_return_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (data.monthReturnIncomplete) {
                    Text(
                        stringResource(R.string.calendar_month_incomplete),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (showDueSummary) {
            Text(
                pluralStringResource(R.plurals.calendar_remaining_due, data.remainingDueCount, data.remainingDueCount),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showFilterPill) {
            ValnookFilterChip(
                selected = true,
                onClick = onClearFilter,
                label = {
                    Text(
                        stringResource(
                            if (filter == CalendarLayerFilter.RETURNS) R.string.calendar_filter_chip_returns
                            else R.string.calendar_filter_chip_events,
                        ),
                        maxLines = 1,
                    )
                },
                trailingIcon = {
                    FaIcon(FaIcons.xmark, stringResource(R.string.calendar_clear_filter), Modifier.size(10.dp))
                },
                modifier = Modifier.testTag("calendar-filter-pill"),
            )
        }
    }
}

@Composable
private fun MonthYearPickerDialog(
    current: CalendarMonthKey,
    locale: Locale,
    onSelect: (CalendarMonthKey) -> Unit,
    onDismiss: () -> Unit,
) {
    var year by remember(current) { mutableIntStateOf(current.year.toInt()) }
    ValnookDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.calendar_pick_month)) },
        dismissButton = {
            TextButton(onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            TextButton({ onSelect(CalendarMonthKey(year.toLong(), current.month)) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton({ year -= 1 }) { FaIcon(FaIcons.chevronLeft, null, Modifier.size(14.dp)) }
                    Text(year.toString(), style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"))
                    IconButton({ year += 1 }) { FaIcon(FaIcons.chevronRight, null, Modifier.size(14.dp)) }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    (1..12).forEach { m ->
                        val label = LocalDate.of(year, m, 1).month.getDisplayName(TextStyle.SHORT, locale)
                        ValnookFilterChip(
                            selected = year.toLong() == current.year && m == current.month,
                            onClick = { onSelect(CalendarMonthKey(year.toLong(), m)) },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun DayDetailList(
    state: CalendarUiState,
    detail: CalendarDayDetail?,
    locale: Locale,
    listState: androidx.compose.foundation.lazy.LazyListState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onOpenInstrument: (Long) -> Unit,
    onOpenCash: (Long, Long) -> Unit,
    onOpenRecurring: (Long) -> Unit,
    onOpenBill: (Long) -> Unit,
    onOpenDeposit: (Long, Long) -> Unit,
    onOpenBillsDay: (Long) -> Unit,
) {
    val showReturns = state.filter != CalendarLayerFilter.EVENTS
    val showEvents = state.filter != CalendarLayerFilter.RETURNS
    val dayReturn = detail?.investmentReturn?.takeIf { showReturns }
    val creditEvents = if (showEvents) detail?.creditEvents.orEmpty() else emptyList()
    val recurringEvents = if (showEvents) detail?.recurringEvents.orEmpty() else emptyList()
    val depositEvents = if (showEvents) detail?.depositEvents.orEmpty() else emptyList()
    val billsSummary = detail?.billsSummary?.takeIf { showEvents }
    val nothing = dayReturn == null && creditEvents.isEmpty() && recurringEvents.isEmpty() &&
        depositEvents.isEmpty() && billsSummary == null

    LazyColumn(
        Modifier.fillMaxSize().testTag("calendar-detail-list"),
        state = listState,
        contentPadding = PaddingValues(start = Space.md, end = Space.md, top = 4.dp, bottom = bottomPadding + Space.md),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("day-title") {
            Text(
                dayHeaderTitle(state.selectedEpochDay, state.todayEpochDay, locale),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        if (nothing) {
            item("empty") { HintMessage(stringResource(R.string.calendar_empty_day)) }
        }
        if (dayReturn != null) {
            item("returns") { ReturnsSection(dayReturn, onOpenInstrument) }
        }
        if (creditEvents.isNotEmpty()) {
            item("credit") { CreditSection(creditEvents, onOpenCash) }
        }
        if (recurringEvents.isNotEmpty()) {
            item("recurring") { RecurringSection(recurringEvents, onOpenRecurring, onOpenBill) }
        }
        if (depositEvents.isNotEmpty()) {
            item("deposits") { DepositSection(depositEvents, onOpenDeposit) }
        }
        if (billsSummary != null) {
            item("bills") { BillsSummaryRow(billsSummary, onOpenBillsDay) }
        }
    }
}

@Composable
private fun ReturnsSection(dayReturn: CalendarDayReturn, onOpenInstrument: (Long) -> Unit) {
    val palette = LocalGainLossPalette.current
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.calendar_section_returns), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                dayReturn.totalPnlMinor?.let { pnl ->
                    val currency = dayReturn.summaryCurrency ?: return@let
                    Text(
                        signedAmount(pnl, currency),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                        color = pnlColor(pnl, palette),
                    )
                }
            }
            Text(
                stringResource(R.string.calendar_returns_scope),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            dayReturn.items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider()
                ReturnInstrumentRow(item, dayReturn.baseCurrency, onOpenInstrument)
            }
        }
    }
}

@Composable
private fun ReturnInstrumentRow(
    item: CalendarInstrumentReturn,
    baseCurrency: Currency?,
    onOpenInstrument: (Long) -> Unit,
) {
    val palette = LocalGainLossPalette.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val subtitle = listOf(item.symbol, item.currency.code).filter { it.isNotBlank() }.joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().clickable { onOpenInstrument(item.instrumentId) }.padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val nativePnl = item.nativePnlMinor
            when {
                item.missingClose || nativePnl == null -> Text(
                    stringResource(R.string.calendar_close_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                )
                else -> {
                    val amountStyle = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
                    Text(
                        signedAmount(nativePnl, item.currency),
                        style = amountStyle,
                        color = pnlColor(nativePnl, palette),
                        maxLines = 1,
                        textAlign = TextAlign.End,
                        autoSize = TextAutoSize.StepBased(10.sp, amountStyle.fontSize, 0.5.sp),
                    )
                    if (baseCurrency != null && baseCurrency.code != item.currency.code) {
                        val subStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
                        val converted = item.convertedPnlMinor
                        Text(
                            if (converted != null) {
                                stringResource(R.string.calendar_return_in_base, signedAmount(converted, baseCurrency))
                            } else {
                                stringResource(R.string.calendar_rate_missing)
                            },
                            style = subStyle,
                            color = muted,
                            maxLines = 1,
                            autoSize = TextAutoSize.StepBased(8.sp, subStyle.fontSize, 0.5.sp),
                        )
                    }
                }
            }
        }
    }
}

private fun pnlColor(pnl: Long, palette: dev.valnook.designsystem.GainLossPalette) = when {
    pnl > 0L -> palette.gain
    pnl < 0L -> palette.loss
    else -> palette.neutral
}

@Composable
private fun CreditSection(events: List<CalendarCreditEvent>, onOpenCash: (Long, Long) -> Unit) {
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.calendar_section_credit), style = MaterialTheme.typography.titleSmall)
            events.forEachIndexed { index, event ->
                if (index > 0) HorizontalDivider()
                CreditEventRow(event) { onOpenCash(event.accountId, event.cashAccountId) }
            }
        }
    }
}

@Composable
private fun CreditEventRow(event: CalendarCreditEvent, onClick: () -> Unit) {
    val positive = LocalTagPalette.current.positive.content
    val notice = LocalTagPalette.current.attention.content
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val label = when (event.kind) {
        CreditCalendarEventKind.STATEMENT -> stringResource(R.string.calendar_credit_statement)
        CreditCalendarEventKind.DUE -> stringResource(R.string.calendar_credit_due)
        CreditCalendarEventKind.TEMP_LIMIT_END -> stringResource(R.string.calendar_credit_temp_limit_end)
    }
    val remaining = event.previousRemainingMinor ?: 0L
    val spent = event.cycleNetSpentMinor ?: 0L
    val badgeColor = when (event.kind) {
        CreditCalendarEventKind.DUE -> when {
            !event.billed -> muted
            remaining <= 0L -> positive
            else -> notice
        }
        CreditCalendarEventKind.TEMP_LIMIT_END -> notice
        CreditCalendarEventKind.STATEMENT -> muted
    }
    val detailText = when (event.kind) {
        CreditCalendarEventKind.STATEMENT -> if (spent > 0L) {
            stringResource(R.string.calendar_credit_cycle_spending, formatMoney(spent, event.currency))
        } else {
            stringResource(R.string.calendar_credit_no_spending)
        }
        CreditCalendarEventKind.DUE -> when {
            !event.billed -> stringResource(R.string.calendar_credit_not_billed)
            remaining <= 0L -> stringResource(R.string.calendar_credit_paid_off)
            else -> stringResource(R.string.calendar_credit_due_remaining, formatMoney(remaining, event.currency))
        }
        CreditCalendarEventKind.TEMP_LIMIT_END -> stringResource(
            R.string.calendar_credit_temp_limit_restore,
            formatMoney(event.fixedLimitMinor ?: 0L, event.currency),
        )
    }
    val trailingAmount = when (event.kind) {
        CreditCalendarEventKind.DUE -> if (event.billed && remaining > 0L) formatMoney(remaining, event.currency) else null
        CreditCalendarEventKind.STATEMENT -> if (spent > 0L) formatMoney(spent, event.currency) else null
        CreditCalendarEventKind.TEMP_LIMIT_END -> event.fixedLimitMinor?.let { formatMoney(it, event.currency) }
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountAvatar(event.accountIcon.symbol, event.accountIcon.imageKey, size = 34.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(event.cardName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "$label · $detailText",
                style = MaterialTheme.typography.bodySmall,
                color = badgeColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailingAmount != null) {
            Text(
                trailingAmount,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                color = if (event.kind == CreditCalendarEventKind.DUE && event.billed && remaining > 0L) notice else muted,
                maxLines = 1,
            )
        }
        RowChevron()
    }
}

@Composable
private fun RecurringSection(
    events: List<CalendarRecurringEvent>,
    onOpenRecurring: (Long) -> Unit,
    onOpenBill: (Long) -> Unit,
) {
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.calendar_section_recurring), style = MaterialTheme.typography.titleSmall)
            events.forEachIndexed { index, event ->
                if (index > 0) HorizontalDivider()
                val click = {
                    val billId = event.recordedBillId
                    if (billId != null) onOpenBill(billId) else onOpenRecurring(event.recurringId)
                }
                RecurringEventRow(event, click)
            }
        }
    }
}

@Composable
private fun RecurringEventRow(event: CalendarRecurringEvent, onClick: () -> Unit) {
    val palette = LocalGainLossPalette.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val status = when (event.status) {
        RecurringCalendarStatus.PLANNED -> stringResource(R.string.calendar_recurring_planned)
        RecurringCalendarStatus.RECORDED -> stringResource(R.string.calendar_recurring_recorded)
        RecurringCalendarStatus.MISSING_RATE -> stringResource(R.string.calendar_recurring_missing_rate)
        RecurringCalendarStatus.PAUSED -> stringResource(R.string.calendar_recurring_paused)
    }
    val statusColor = when (event.status) {
        RecurringCalendarStatus.MISSING_RATE, RecurringCalendarStatus.PAUSED -> MaterialTheme.colorScheme.error
        RecurringCalendarStatus.RECORDED -> LocalTagPalette.current.positive.content
        RecurringCalendarStatus.PLANNED -> muted
    }
    val isTransfer = event.billType == BillType.TRANSFER
    val amountText = when (event.billType) {
        BillType.EXPENSE -> "-${formatMoney(event.amountMinor, event.currency)}"
        BillType.INCOME -> "+${formatMoney(event.amountMinor, event.currency)}"
        else -> formatMoney(event.amountMinor, event.currency)
    }
    val amountColor = when (event.billType) {
        BillType.EXPENSE -> palette.loss
        BillType.INCOME -> palette.gain
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CategoryIcon(
            if (isTransfer) "repeat" else event.categoryIconKey,
            if (isTransfer) "grey" else event.categoryColorKey,
            size = 34.dp,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(event.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOf(status, event.accountLabel).filter { it.isNotBlank() }.joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.bodySmall, color = statusColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            amountText,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = amountColor,
            maxLines = 1,
        )
        RowChevron()
    }
}

@Composable
private fun DepositSection(events: List<CalendarDepositEvent>, onOpenDeposit: (Long, Long) -> Unit) {
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.calendar_section_deposits), style = MaterialTheme.typography.titleSmall)
            events.forEachIndexed { index, event ->
                if (index > 0) HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenDeposit(event.accountId, event.depositId) }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AccountAvatar(event.accountIcon.symbol, event.accountIcon.imageKey, size = 34.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(event.accountName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(
                                R.string.calendar_deposit_detail,
                                formatMoney(event.principalMinor, event.currency),
                                formatMoney(event.expectedInterestMinor, event.currency),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        formatMoney(event.principalMinor, event.currency),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                    RowChevron()
                }
            }
        }
    }
}

@Composable
private fun BillsSummaryRow(summary: CalendarBillsSummary, onOpenBillsDay: (Long) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    GlassCard {
        Row(
            Modifier.fillMaxWidth()
                .clickable { onOpenBillsDay(summary.epochDay) }
                .padding(horizontal = Space.cardInset, vertical = 12.dp)
                .testTag("calendar-bills-summary"),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(34.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                FaIcon(FaIcons.receipt, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    pluralStringResource(R.plurals.calendar_bills_summary, summary.count, summary.count),
                    style = MaterialTheme.typography.bodyMedium,
                )
                val base = summary.baseCurrency
                val expense = summary.expenseMinor
                val income = summary.incomeMinor
                if (base != null && expense != null && income != null) {
                    Text(
                        stringResource(
                            R.string.calendar_bills_amounts,
                            formatMoney(expense, base),
                            formatMoney(income, base),
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = muted,
                    )
                }
                if (summary.incomplete) {
                    Text(
                        stringResource(R.string.calendar_bills_incomplete),
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTagPalette.current.attention.content,
                    )
                }
            }
            RowChevron()
        }
    }
}

private fun monthTitle(month: CalendarMonthKey, locale: Locale): String =
    if (locale.language == "zh") {
        "${month.year}年${month.month}月"
    } else {
        val date = LocalDate.of(month.year.toInt(), month.month, 1)
        "${date.month.getDisplayName(TextStyle.FULL, locale)} ${month.year}"
    }

@Composable
private fun dayHeaderTitle(epochDay: Long, todayDay: Long, locale: Locale): String {
    val date = LocalDate.ofEpochDay(epochDay)
    val weekday = date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
    val base = if (locale.language == "zh") {
        "${date.monthValue}月${date.dayOfMonth}日 $weekday"
    } else {
        "${date.month.getDisplayName(TextStyle.SHORT, locale)} ${date.dayOfMonth} · $weekday"
    }
    return if (epochDay == todayDay) "$base · ${stringResource(R.string.calendar_today_tag)}" else base
}

private fun formatMoney(minor: Long, currency: Currency): String =
    "${DecimalRules.format_display(minor, currency.fraction_digits)} ${currency.code}"

private fun signedAmount(minor: Long, currency: Currency): String {
    val prefix = if (minor > 0L) "+" else ""
    return "$prefix${DecimalRules.format_display(minor, currency.fraction_digits)} ${currency.code}"
}

internal fun compactReturnText(minor: Long, currency: Currency): String {
    val scale = 10.0.pow(currency.fraction_digits)
    val absUnits = kotlin.math.abs(minor) / scale
    val sign = if (minor > 0L) "+" else "-"
    return when {
        absUnits >= 100_000 -> "$sign${(absUnits / 1000.0).toInt()}k"
        absUnits >= 1_000 -> "$sign${((absUnits / 100.0).toInt() / 10.0)}k"
        else -> "$sign${absUnits.toInt()}"
    }
}
