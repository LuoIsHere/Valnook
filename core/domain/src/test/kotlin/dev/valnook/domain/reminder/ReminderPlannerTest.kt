package dev.valnook.domain.reminder

import dev.valnook.domain.calendar.CalendarScheduledEvent
import dev.valnook.domain.model.Currency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderPlannerTest {
    private val cny = Currency.of("CNY")
    private val today = 20_440L

    private val allEnabled = ReminderSettings(
        enabled = true,
        hideDetails = true,
        creditDueEnabled = true,
        creditStatementEnabled = true,
        creditTempLimitEnabled = true,
        recurringEnabled = true,
        depositEnabled = true,
    )

    @Test fun disabled_master_switch_returns_no_reminders() {
        val events = listOf(
            CalendarScheduledEvent.RecurringDue(1L, 0, "Sub", cny, 1_500L, today),
        )
        assertTrue(ReminderPlanner.planForDay(today, events, allEnabled.copy(enabled = false)).isEmpty())
        assertTrue(ReminderPlanner.planWindow(today, events, allEnabled.copy(enabled = false)).isEmpty())
    }

    @Test fun credit_due_skips_unbilled_and_paid_off_and_masks_details() {
        val events = listOf(
            CalendarScheduledEvent.CreditDue(10L, "Card A", cny, today + 1, billed = true, remainingMinor = 50_000L),
            CalendarScheduledEvent.CreditDue(11L, "Card B", cny, today + 1, billed = true, remainingMinor = 0L),
            CalendarScheduledEvent.CreditDue(12L, "Card C", cny, today + 1, billed = false, remainingMinor = 10_000L),
            CalendarScheduledEvent.CreditDue(13L, "Card D", cny, today + 2, billed = true, remainingMinor = 10_000L),
        )
        val masked = ReminderPlanner.planForDay(today, events, allEnabled)
        assertEquals(1, masked.size)
        assertEquals("credit_due:10:${today + 1}:1", masked.single().dedupKey)
        assertNull(masked.single().amountMinor)
        assertTrue(masked.single().hideDetails)

        val detailed = ReminderPlanner.planForDay(today, events, allEnabled.copy(hideDetails = false))
        assertEquals(50_000L, detailed.single().amountMinor)

        val includePaid = ReminderPlanner.planForDay(today, events, allEnabled.copy(creditDueSkipPaidOff = false))
        assertEquals(listOf("credit_due:10:${today + 1}:1", "credit_due:11:${today + 1}:1"),
            includePaid.map { it.dedupKey })
    }

    @Test fun credit_statement_reports_same_day_only_and_skips_zero_spending() {
        val events = listOf(
            CalendarScheduledEvent.CreditStatement(20L, "Card S1", cny, today, netSpentMinor = 12_300L),
            CalendarScheduledEvent.CreditStatement(21L, "Card S2", cny, today, netSpentMinor = 0L),
            CalendarScheduledEvent.CreditStatement(22L, "Card S3", cny, today + 1, netSpentMinor = 5_000L),
        )
        val planned = ReminderPlanner.planForDay(today, events, allEnabled.copy(hideDetails = false))
        assertEquals(1, planned.size)
        assertEquals("credit_stmt:20:$today", planned.single().dedupKey)
        assertEquals(12_300L, planned.single().amountMinor)
    }

    @Test fun temp_limit_recurring_and_deposit_keys_match_contract() {
        val events = listOf(
            CalendarScheduledEvent.CreditTempLimitEnd(3L, "Root", cny, today + 1, 1_000_000L),
            CalendarScheduledEvent.RecurringDue(7L, 4, "Rent", cny, 300_000L, today),
            CalendarScheduledEvent.DepositMaturing(9L, "Term", cny, 500_000L, 12_000L, today + 3),
        )
        val planned = ReminderPlanner.planForDay(today, events, allEnabled)
        assertEquals(
            listOf(
                "credit_temp_limit:3:${today + 1}:1",
                "recurring:7:4:0",
                "deposit:9:${today + 3}:3",
            ),
            planned.map { it.dedupKey },
        )
    }

    @Test fun plan_window_respects_horizon_and_max_entries() {
        val events = (0L..40L).map { offset ->
            CalendarScheduledEvent.RecurringDue(offset + 1, 0, "Bill $offset", cny, 100L, today + offset)
        }
        val capped = ReminderPlanner.planWindow(today, events, allEnabled, horizonDays = 30, maxEntries = 5)
        assertEquals(5, capped.size)
    }
}
