package dev.valnook.quote

import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSyncError
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a daily update runs: once per trading day, again after a wait for what is still open, at once when asked. */
class QuoteDueTest {
    private fun at(text: String): Long {
        val (date, time) = text.split('T')
        val (hour, minute) = time.split(':').map { it.toLong() }
        return QuoteRules.parseIsoDate(date)!! * QuoteRules.DAY_MS + (hour * 60 + minute) * 60_000
    }

    private fun state(checked: String? = null, run: String? = null, error: QuoteSyncError? = null) = QuoteLocalStateEntity(
        auto_enabled = true, last_checked_day = checked?.let(QuoteRules::parseIsoDate), last_run_at_ms = run?.let(::at),
        last_error = error?.name)

    private fun due(trigger: QuoteSyncTrigger, state: QuoteLocalStateEntity, now: String) =
        QuoteSyncCoordinator.due(trigger, state, QuoteRules.eligibleTradingDay(at(now)), at(now))

    @Test fun a_start_runs_once_per_trading_day() {
        assertTrue(due(QuoteSyncTrigger.START, state(), "2026-12-15T22:05"))
        val done = state(checked = "2026-12-15", run = "2026-12-15T22:05")
        assertFalse(due(QuoteSyncTrigger.START, done, "2026-12-16T21:59"))
        assertTrue(due(QuoteSyncTrigger.START, done, "2026-12-16T22:00"))
    }

    @Test fun a_day_left_open_is_tried_again_after_half_an_hour() {
        // Finished, but some instrument got no close for the 15th yet.
        val open = state(checked = "2026-12-14", run = "2026-12-15T22:05")
        assertFalse(due(QuoteSyncTrigger.START, open, "2026-12-15T22:34"))
        assertTrue(due(QuoteSyncTrigger.START, open, "2026-12-15T22:35"))
        // Run just before the new day's close was final: the new day does not wait for the old one's half hour.
        val before = state(checked = "2026-12-14", run = "2026-12-15T21:55")
        assertTrue(due(QuoteSyncTrigger.START, before, "2026-12-15T22:00"))
    }

    @Test fun a_failure_waits_half_an_hour_unless_the_clock_went_back() {
        val failed = state(run = "2026-12-15T22:05", error = QuoteSyncError.NETWORK)
        assertFalse(due(QuoteSyncTrigger.START, failed, "2026-12-15T22:10"))
        assertTrue(due(QuoteSyncTrigger.START, failed, "2026-12-15T22:35"))
        assertTrue(due(QuoteSyncTrigger.START, failed, "2026-12-15T21:00"))
    }

    @Test fun what_the_user_turns_on_runs_at_once_and_updates_asked_for_are_ten_seconds_apart() {
        val done = state(checked = "2026-12-15", run = "2026-12-15T22:05")
        assertTrue(due(QuoteSyncTrigger.ENABLED, done, "2026-12-15T22:05"))
        assertFalse(due(QuoteSyncTrigger.MANUAL, done, "2026-12-15T22:05"))
        assertTrue(due(QuoteSyncTrigger.MANUAL, done, "2026-12-15T22:06"))
    }
}
