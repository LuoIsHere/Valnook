package dev.valnook.data.recurring

import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class RecurringBillRunnerTest {
    @Test fun operation_id_is_deterministic_valid_uuid_per_uid_and_index() {
        val id1 = RecurringBillRunner.operationId("abc-uid", 0)
        val id2 = RecurringBillRunner.operationId("abc-uid", 0)
        val id3 = RecurringBillRunner.operationId("abc-uid", 1)
        val id4 = RecurringBillRunner.operationId("other-uid", 0)
        assertEquals(id1, id2)
        assertNotEquals(id1, id3)
        assertNotEquals(id1, id4)
        UUID.fromString(id1)
        UUID.fromString(id3)
    }

    @Test fun occurrence_time_handles_dst_spring_forward_gap() {
        val ny = ZoneId.of("America/New_York")
        // 2026-03-08 02:30 does not exist in America/New_York; pushes forward to 03:30 EDT.
        val day = LocalDate.of(2026, 3, 8).toEpochDay()
        val ms = RecurringBillRunner.occurrenceTimeMs(day, 2 * 60 + 30, ny)
        val zoned = Instant.ofEpochMilli(ms).atZone(ny)
        assertEquals(3, zoned.hour)
        assertEquals(30, zoned.minute)
        assertEquals(-4 * 3600, zoned.offset.totalSeconds)
    }

    @Test fun waiting_rate_and_issue_counts_distinguish_user_pause_and_errors() {
        val today = LocalDate.of(2026, 12, 20).toEpochDay()
        val waitingItem = sample(id = 1, state = RecurringState.ACTIVE, nextDue = today - 1)
        val userPaused = sample(id = 2, state = RecurringState.PAUSED, reason = RecurringPauseReason.USER, nextDue = today - 2)
        val accountDeleted = sample(id = 3, state = RecurringState.PAUSED, reason = RecurringPauseReason.ACCOUNT_DELETED, nextDue = today + 5)
        val healthy = sample(id = 4, state = RecurringState.ACTIVE, nextDue = today + 3)
        val ended = sample(id = 5, state = RecurringState.ENDED, nextDue = null)
        val all = listOf(waitingItem, userPaused, accountDeleted, healthy, ended)

        assertEquals(1, RecurringBillRunner.waitingRateCount(all, today))
        assertEquals(2, RecurringBillRunner.issueCount(all, today))
        assertNull(RecurringBillRunner.nextDueAtMs(userPaused, ZoneId.of("UTC")))
        assertNull(RecurringBillRunner.nextDueAtMs(ended, ZoneId.of("UTC")))
    }

    private fun sample(
        id: Long,
        state: RecurringState,
        reason: RecurringPauseReason? = null,
        nextDue: Long?,
    ) = RecurringBill(
        id = id,
        uid = "uid-$id",
        name = "Item $id",
        type = BillType.EXPENSE,
        amountMinor = 1000,
        currency = Currency.of("USD"),
        cashAccountId = 1,
        toCashAccountId = null,
        transferKind = null,
        counterparty = "",
        categoryId = 1,
        subCategoryId = null,
        note = "",
        countInStats = true,
        reimbursable = false,
        rule = RepeatRule(RepeatUnit.MONTH, 1, nextDue ?: 0L),
        nextIndex = 0,
        nextDueEpochDay = nextDue,
        state = state,
        pauseReason = reason,
        lastError = null,
        revision = 1,
        createdAtMs = 0,
        updatedAtMs = 0,
    )
}
