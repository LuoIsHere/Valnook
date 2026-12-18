package dev.valnook.feature.bills

import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.BillAccountChoice
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Tags picked from the note, found by name, and saved with every kind of bill. */
class BillTagNoteTest {
    private fun tag(id: Long, name: String, hidden: Boolean = false) = BillTag(id, name, "blue", id, hidden, 1)
    private val tags = listOf(tag(1, "Trip"), tag(2, "Ｗork  Trip"), tag(3, "Old", hidden = true))

    @Test fun only_a_hash_at_the_end_of_the_note_asks_for_a_tag() {
        assertEquals("", tagQuery("#"))
        assertEquals("tr", tagQuery("Lunch #tr"))
        assertEquals("tr", tagQuery("Lunch \uFF03tr"))
        // A "#" inside a word, or followed by a space, is part of the note.
        assertNull(tagQuery("Room#12"))
        assertNull(tagQuery("Lunch #tr "))
        assertNull(tagQuery("Lunch"))
        assertNull(tagQuery("Lunch #" + "x".repeat(BillTagRules.MAX_NAME_LENGTH + 1)))
    }

    @Test fun picking_a_tag_takes_the_hash_and_what_follows_out_of_the_note() {
        assertEquals("Lunch", noteWithoutTagQuery("Lunch  #tr"))
        assertEquals("", noteWithoutTagQuery("#tr"))
        assertEquals("Room#12", noteWithoutTagQuery("Room#12"))
    }

    @Test fun tags_are_found_with_widths_case_and_spaces_ignored() {
        assertEquals(listOf(1L, 2L), matchingTags(tags, "TRIP").map { it.id })
        assertEquals(listOf(2L), matchingTags(tags, "work trip").map { it.id })
        // Hidden tags are only offered where the bill already has them.
        assertEquals(emptyList<Long>(), matchingTags(tags, "old").map { it.id })
        assertEquals(listOf(3L), matchingTags(tags, "old", withHidden = true).map { it.id })
        assertFalse(canCreateTag(tags, "trip"))
        assertFalse(canCreateTag(tags, "OLD"))
        assertFalse(canCreateTag(tags, "a,b"))
        assertTrue(canCreateTag(tags, "Food"))
    }

    private fun account(id: Long) = BillAccountChoice(id, 1, "Synthetic Bank", "S$id", Currency.of("CNY"),
        0, false, null, false, 0, true, 0, id, "bank", null)
    private val accounts = listOf(account(1), account(2))
    private val time = LocalDateTime.of(2026, 11, 14, 8, 30, 15)

    @Test fun expenses_and_transfers_save_their_tags() {
        val settings = AppSettings(Currency.of("CNY"))
        fun draft(form: BillForm) = BillPrefill.draft(form.copy(tagIds = listOf(2, 1)), accounts, settings, FxContext(),
            emptyMap(), ZoneId.of("Asia/Shanghai"))!!
        assertEquals(listOf(2L, 1L), draft(BillPrefill.form(BillType.EXPENSE, 500, "CNY", time, accounts, "CNY",
            cashAccountId = 1, categoryId = 10)).tagIds)
        assertEquals(listOf(2L, 1L), draft(BillPrefill.form(BillType.TRANSFER, 500, "CNY", time, accounts, "CNY",
            cashAccountId = 1, toCashAccountId = 2)).tagIds)
    }
}
