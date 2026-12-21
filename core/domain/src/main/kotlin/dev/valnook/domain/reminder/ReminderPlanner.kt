package dev.valnook.domain.reminder

import dev.valnook.domain.calendar.CalendarScheduledEvent

/**
 * Pure scheduling rules turning upcoming calendar events into concrete reminders with deterministic deduplication
 * keys. Supports single-day execution (Android AlarmManager/WorkManager) and multi-day window pre-planning (for
 * future local notification queues).
 */
object ReminderPlanner {
    const val DEFAULT_HORIZON_DAYS = 30
    const val DEFAULT_MAX_ENTRIES = 64

    fun planForDay(
        todayEpochDay: Long,
        events: List<CalendarScheduledEvent>,
        settings: ReminderSettings,
    ): List<PlannedReminder> {
        if (!settings.enabled) return emptyList()
        return events.mapNotNull { event ->
            val offset = (event.epochDay - todayEpochDay).toInt()
            if (offset < 0) return@mapNotNull null
            planEvent(todayEpochDay, offset, event, settings)
        }.sortedWith(compareBy({ it.channel.ordinal }, { it.targetEpochDay }, { it.dedupKey }))
    }

    fun planWindow(
        fromEpochDay: Long,
        events: List<CalendarScheduledEvent>,
        settings: ReminderSettings,
        horizonDays: Int = DEFAULT_HORIZON_DAYS,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
    ): List<PlannedReminder> {
        if (!settings.enabled || horizonDays <= 0 || maxEntries <= 0) return emptyList()
        val result = ArrayList<PlannedReminder>(minOf(maxEntries, 32))
        for (dayOffset in 0 until horizonDays) {
            if (result.size >= maxEntries) break
            val day = fromEpochDay + dayOffset
            for (item in planForDay(day, events, settings)) {
                result += item
                if (result.size >= maxEntries) break
            }
        }
        return result
    }

    private fun planEvent(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent,
        settings: ReminderSettings,
    ): PlannedReminder? = when (event) {
        is CalendarScheduledEvent.CreditDue -> planCreditDue(triggerDay, offset, event, settings)
        is CalendarScheduledEvent.CreditStatement -> planCreditStatement(triggerDay, offset, event, settings)
        is CalendarScheduledEvent.CreditTempLimitEnd -> planTempLimit(triggerDay, offset, event, settings)
        is CalendarScheduledEvent.RecurringDue -> planRecurring(triggerDay, offset, event, settings)
        is CalendarScheduledEvent.DepositMaturing -> planDeposit(triggerDay, offset, event, settings)
    }

    private fun planCreditDue(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent.CreditDue,
        settings: ReminderSettings,
    ): PlannedReminder? {
        if (!settings.creditDueEnabled || offset !in settings.creditDueOffsets) return null
        if (!event.billed) return null
        val remaining = event.remainingMinor ?: return null
        if (settings.creditDueSkipPaidOff && remaining <= 0L) return null
        return PlannedReminder(
            dedupKey = creditDueKey(event.cashAccountId, event.epochDay, offset),
            channel = ReminderChannel.CREDIT,
            kind = ReminderKind.CREDIT_DUE,
            triggerEpochDay = triggerDay,
            targetEpochDay = event.epochDay,
            offsetDays = offset,
            title = event.cardName,
            currency = event.currency,
            amountMinor = remaining.takeIf { !settings.hideDetails },
            hideDetails = settings.hideDetails,
        )
    }

    private fun planCreditStatement(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent.CreditStatement,
        settings: ReminderSettings,
    ): PlannedReminder? {
        if (!settings.creditStatementEnabled || offset != 0) return null
        if (event.netSpentMinor <= 0L) return null
        return PlannedReminder(
            dedupKey = creditStatementKey(event.cashAccountId, event.epochDay),
            channel = ReminderChannel.CREDIT,
            kind = ReminderKind.CREDIT_STATEMENT,
            triggerEpochDay = triggerDay,
            targetEpochDay = event.epochDay,
            offsetDays = 0,
            title = event.cardName,
            currency = event.currency,
            amountMinor = event.netSpentMinor.takeIf { !settings.hideDetails },
            hideDetails = settings.hideDetails,
        )
    }

    private fun planTempLimit(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent.CreditTempLimitEnd,
        settings: ReminderSettings,
    ): PlannedReminder? {
        if (!settings.creditTempLimitEnabled || offset !in settings.creditTempLimitOffsets) return null
        return PlannedReminder(
            dedupKey = creditTempLimitKey(event.cashAccountId, event.epochDay, offset),
            channel = ReminderChannel.CREDIT,
            kind = ReminderKind.CREDIT_TEMP_LIMIT,
            triggerEpochDay = triggerDay,
            targetEpochDay = event.epochDay,
            offsetDays = offset,
            title = event.cardName,
            currency = event.currency,
            amountMinor = event.fixedLimitMinor.takeIf { !settings.hideDetails },
            hideDetails = settings.hideDetails,
        )
    }

    private fun planRecurring(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent.RecurringDue,
        settings: ReminderSettings,
    ): PlannedReminder? {
        if (!settings.recurringEnabled || offset !in settings.recurringOffsets) return null
        return PlannedReminder(
            dedupKey = recurringKey(event.recurringId, event.index, offset),
            channel = ReminderChannel.RECURRING,
            kind = ReminderKind.RECURRING,
            triggerEpochDay = triggerDay,
            targetEpochDay = event.epochDay,
            offsetDays = offset,
            title = event.name,
            currency = event.currency,
            amountMinor = event.amountMinor.takeIf { !settings.hideDetails },
            hideDetails = settings.hideDetails,
        )
    }

    private fun planDeposit(
        triggerDay: Long,
        offset: Int,
        event: CalendarScheduledEvent.DepositMaturing,
        settings: ReminderSettings,
    ): PlannedReminder? {
        if (!settings.depositEnabled || offset !in settings.depositOffsets) return null
        return PlannedReminder(
            dedupKey = depositKey(event.depositId, event.epochDay, offset),
            channel = ReminderChannel.DEPOSIT,
            kind = ReminderKind.DEPOSIT,
            triggerEpochDay = triggerDay,
            targetEpochDay = event.epochDay,
            offsetDays = offset,
            title = event.accountName,
            currency = event.currency,
            amountMinor = event.principalMinor.takeIf { !settings.hideDetails },
            hideDetails = settings.hideDetails,
        )
    }

    fun creditDueKey(cashId: Long, dueDay: Long, offset: Int): String = "credit_due:$cashId:$dueDay:$offset"

    fun creditStatementKey(cashId: Long, statementDay: Long): String = "credit_stmt:$cashId:$statementDay"

    fun creditTempLimitKey(cashId: Long, endDay: Long, offset: Int): String =
        "credit_temp_limit:$cashId:$endDay:$offset"

    fun recurringKey(recurringId: Long, index: Int, offset: Int): String = "recurring:$recurringId:$index:$offset"

    fun depositKey(depositId: Long, endDay: Long, offset: Int): String = "deposit:$depositId:$endDay:$offset"
}
