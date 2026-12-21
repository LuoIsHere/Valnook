package dev.valnook.domain.calendar

import kotlinx.coroutines.flow.Flow

/** Read-only calendar aggregation source shared by the calendar screen, reminders, and widgets. */
interface CalendarRepository {
    fun observeMonth(year: Long, month: Int): Flow<CalendarMonthData>

    suspend fun upcomingEvents(fromEpochDay: Long, days: Int): List<CalendarScheduledEvent>
}
