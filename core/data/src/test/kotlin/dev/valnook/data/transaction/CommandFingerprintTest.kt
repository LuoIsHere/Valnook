package dev.valnook.data.transaction

import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillType
import dev.valnook.domain.repository.SaveBill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * A retried command is recognised by its fingerprint, so a save sent before an update must keep the one it had then.
 * The digests below were taken before bills had tags.
 */
class CommandFingerprintTest {
    private val draft = BillDraft(BillType.EXPENSE, 1_700_000_000_000, 1234, "CNY", 0, 7, 1234,
        counterparty = "Synthetic shop", categoryId = 3, note = "Synthetic lunch")

    private fun digest(draft: BillDraft) = CommandFingerprint.fingerprint(SaveBill("op", null, null, draft)).second

    @Test fun saves_that_leave_tags_alone_keep_their_earlier_fingerprints() {
        assertEquals("db1b7aab1cb418704b2dd7155dcfeabfcce90880f4202e359ee2795c8cf69017", digest(draft))
        assertEquals("326344ac7b2e10681a8726ce1a70d902425bb1b2c0d98561556dba37d3a20735",
            digest(draft.copy(images = listOf(BillImage("a".repeat(64), 1, 1, 1)))))
    }

    @Test fun tags_are_part_of_a_save_that_sets_them_in_any_order() {
        val cleared = digest(draft.copy(tagIds = emptyList()))
        assertNotEquals(digest(draft), cleared)
        assertNotEquals(cleared, digest(draft.copy(tagIds = listOf(1))))
        assertEquals(digest(draft.copy(tagIds = listOf(2, 1))), digest(draft.copy(tagIds = listOf(1, 2))))
    }

    @Test fun save_recurring_bill_resume_after_save_changes_fingerprint() {
        val recurringDraft = dev.valnook.domain.model.RecurringBillDraft(
            name = "Rent",
            type = BillType.EXPENSE,
            amountMinor = 10000,
            currencyCode = "CNY",
            cashAccountId = 1,
            categoryId = 2,
            rule = dev.valnook.domain.model.RepeatRule(dev.valnook.domain.model.RepeatUnit.MONTH, 1, 20000),
        )
        val plain = CommandFingerprint.fingerprint(
            dev.valnook.domain.repository.SaveRecurringBill("op", 1, 2, recurringDraft, 20000, resumeAfterSave = false),
        ).second
        val resumed = CommandFingerprint.fingerprint(
            dev.valnook.domain.repository.SaveRecurringBill("op", 1, 2, recurringDraft, 20000, resumeAfterSave = true),
        ).second
        assertNotEquals(plain, resumed)
    }
}
