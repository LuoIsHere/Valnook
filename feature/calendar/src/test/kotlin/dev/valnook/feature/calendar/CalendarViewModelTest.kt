package dev.valnook.feature.calendar

import dev.valnook.domain.calendar.CalendarLayerFilter
import dev.valnook.domain.calendar.CalendarMonthData
import dev.valnook.domain.calendar.CalendarRepository
import dev.valnook.domain.calendar.CalendarScheduledEvent
import dev.valnook.domain.model.GainLossColorScheme
import dev.valnook.domain.time.CivilDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun selects_months_filters_and_jumps_back_to_today() = runTest(dispatcher) {
        val today = CivilDate(2026, 12, 22).epochDay()
        val repo = object : CalendarRepository {
            override fun observeMonth(year: Long, month: Int): Flow<CalendarMonthData> = flowOf(
                CalendarMonthData(
                    year = year,
                    month = month,
                    baseCurrency = null,
                    hasSyncedHoldings = false,
                    gainLossScheme = GainLossColorScheme.GREEN_GAIN,
                    monthReturnMinor = null,
                    monthReturnIncomplete = false,
                    remainingDueCount = 0,
                    daySummaries = emptyMap(),
                    dayDetails = emptyMap(),
                ),
            )

            override suspend fun upcomingEvents(fromEpochDay: Long, days: Int): List<CalendarScheduledEvent> = emptyList()
        }
        val vm = CalendarViewModel(repo, { today })
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        advanceUntilIdle()
        assertFalse(vm.state.value.showTodayAction)
        assertTrue(vm.state.value.monthCache.containsKey(CalendarMonthKey(2026, 11)))
        assertTrue(vm.state.value.monthCache.containsKey(CalendarMonthKey(2026, 12)))
        assertTrue(vm.state.value.monthCache.containsKey(CalendarMonthKey(2027, 1)))

        vm.showMonth(CalendarMonthKey(2026, 11))
        vm.setFilter(CalendarLayerFilter.EVENTS)
        vm.setExpanded(false)
        assertTrue(vm.state.value.content is CalendarContentState.Ready)
        advanceUntilIdle()
        assertTrue(vm.state.value.showTodayAction)
        assertEquals(CalendarMonthKey(2026, 11), vm.state.value.displayedMonth)
        assertEquals(CalendarLayerFilter.EVENTS, vm.state.value.filter)
        assertFalse(vm.state.value.expanded)
        assertTrue(vm.state.value.monthCache.containsKey(CalendarMonthKey(2026, 10)))

        vm.jumpToToday()
        advanceUntilIdle()
        assertEquals(today, vm.state.value.selectedEpochDay)
        assertTrue(vm.state.value.expanded)
        assertFalse(vm.state.value.showTodayAction)
        job.cancel()
    }
}
