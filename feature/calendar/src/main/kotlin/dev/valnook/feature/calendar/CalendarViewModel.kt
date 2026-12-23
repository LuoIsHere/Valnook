package dev.valnook.feature.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.calendar.CalendarDayDetail
import dev.valnook.domain.calendar.CalendarLayerFilter
import dev.valnook.domain.calendar.CalendarMonthData
import dev.valnook.domain.calendar.CalendarRepository
import dev.valnook.domain.time.CivilDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

data class CalendarMonthKey(val year: Long, val month: Int) {
    fun plusMonths(delta: Int): CalendarMonthKey {
        val total = year * 12L + (month - 1).toLong() + delta.toLong()
        return CalendarMonthKey(total.floorDiv(12L), total.mod(12L).toInt() + 1)
    }

    fun monthsUntil(other: CalendarMonthKey): Int =
        ((other.year - year) * 12L + (other.month - month).toLong()).toInt()

    companion object {
        fun ofEpochDay(epochDay: Long): CalendarMonthKey {
            val d = CivilDate.of(epochDay)
            return CalendarMonthKey(d.year, d.month)
        }
    }
}

data class CalendarToolbarState(
    val showToday: Boolean,
    val filter: CalendarLayerFilter,
    val onToday: () -> Unit,
    val onFilter: (CalendarLayerFilter) -> Unit,
)

sealed interface CalendarContentState {
    data object Loading : CalendarContentState
    data object Failed : CalendarContentState
    data class Ready(val month: CalendarMonthData) : CalendarContentState
}

data class CalendarUiState(
    val todayEpochDay: Long,
    val displayedMonth: CalendarMonthKey,
    val selectedEpochDay: Long,
    val filter: CalendarLayerFilter,
    val expanded: Boolean,
    val content: CalendarContentState,
    val monthCache: Map<CalendarMonthKey, CalendarMonthData> = emptyMap(),
) {
    val todayMonth: CalendarMonthKey get() = CalendarMonthKey.ofEpochDay(todayEpochDay)
    val showTodayAction: Boolean get() = selectedEpochDay != todayEpochDay || displayedMonth != todayMonth
    val selectedDetail: CalendarDayDetail?
        get() = (content as? CalendarContentState.Ready)?.month?.dayDetails?.get(selectedEpochDay)
}

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModel(
    private val repository: CalendarRepository,
    private val todayProvider: () -> Long,
    initialEpochDay: Long? = null,
) : ViewModel() {
    private val initialToday = todayProvider()
    private val initialSelected = initialEpochDay ?: initialToday

    private data class Selection(
        val month: CalendarMonthKey,
        val selectedDay: Long,
        val filter: CalendarLayerFilter = CalendarLayerFilter.ALL,
        val expanded: Boolean = true,
        val reloadToken: Int = 0,
    )

    private data class WindowResult(
        val content: CalendarContentState,
        val cache: Map<CalendarMonthKey, CalendarMonthData>,
    )

    private val selection = MutableStateFlow(
        Selection(CalendarMonthKey.ofEpochDay(initialSelected), initialSelected),
    )

    private val cachedMonths = linkedMapOf<CalendarMonthKey, CalendarMonthData>()

    private val windowFlow = selection
        .map { it.month to it.reloadToken }
        .distinctUntilChanged()
        .flatMapLatest { (center, _) ->
            val prev = center.plusMonths(-1)
            val next = center.plusMonths(1)
            val prevFlow = repository.observeMonth(prev.year, prev.month)
                .map<CalendarMonthData, CalendarMonthData?> { it }
                .onStart { emit(cachedMonths[prev]) }
                .catch { emit(cachedMonths[prev]) }
            val currentFlow = repository.observeMonth(center.year, center.month)
                .map<CalendarMonthData, CalendarContentState> { CalendarContentState.Ready(it) }
                .onStart { cachedMonths[center]?.let { emit(CalendarContentState.Ready(it)) } }
                .catch { emit(cachedMonths[center]?.let { CalendarContentState.Ready(it) } ?: CalendarContentState.Failed) }
            val nextFlow = repository.observeMonth(next.year, next.month)
                .map<CalendarMonthData, CalendarMonthData?> { it }
                .onStart { emit(cachedMonths[next]) }
                .catch { emit(cachedMonths[next]) }
            combine(prevFlow, currentFlow, nextFlow) { prevData, currentState, nextData ->
                prevData?.let { cachedMonths[prev] = it }
                (currentState as? CalendarContentState.Ready)?.month?.let { cachedMonths[center] = it }
                nextData?.let { cachedMonths[next] = it }
                // Keep a small bounded window of nearby months so paging never flashes empty frames.
                while (cachedMonths.size > MAX_CACHED_MONTHS) {
                    val farthest = cachedMonths.keys.maxByOrNull { kotlin.math.abs(center.monthsUntil(it)) }
                    if (farthest != null && farthest != center) cachedMonths.remove(farthest) else break
                }
                WindowResult(currentState, cachedMonths.toMap())
            }
        }

    val state: StateFlow<CalendarUiState> = combine(selection, windowFlow) { sel, window ->
        CalendarUiState(
            todayEpochDay = todayProvider(),
            displayedMonth = sel.month,
            selectedEpochDay = sel.selectedDay,
            filter = sel.filter,
            expanded = sel.expanded,
            content = window.content,
            monthCache = window.cache,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        CalendarUiState(
            todayEpochDay = initialToday,
            displayedMonth = CalendarMonthKey.ofEpochDay(initialSelected),
            selectedEpochDay = initialSelected,
            filter = CalendarLayerFilter.ALL,
            expanded = true,
            content = CalendarContentState.Loading,
        ),
    )

    fun selectDay(epochDay: Long) {
        selection.update { it.copy(month = CalendarMonthKey.ofEpochDay(epochDay), selectedDay = epochDay) }
    }

    fun showMonth(month: CalendarMonthKey) {
        selection.update { current ->
            if (current.month == month) {
                current
            } else {
                val maxDay = CivilDate.daysInMonth(month.year, month.month)
                val preferredDay = CivilDate.of(current.selectedDay).day.coerceAtMost(maxDay)
                val target = CivilDate(month.year, month.month, preferredDay).epochDay()
                current.copy(month = month, selectedDay = target)
            }
        }
    }

    fun setFilter(filter: CalendarLayerFilter) {
        selection.update { it.copy(filter = filter) }
    }

    fun setExpanded(expanded: Boolean) {
        selection.update { it.copy(expanded = expanded) }
    }

    fun jumpToToday() {
        val today = todayProvider()
        selection.update {
            it.copy(month = CalendarMonthKey.ofEpochDay(today), selectedDay = today, expanded = true)
        }
    }

    fun retry() {
        selection.update { it.copy(reloadToken = it.reloadToken + 1) }
    }

    private companion object {
        const val MAX_CACHED_MONTHS = 7
    }
}
