package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiDraftFlag
import dev.valnook.domain.ai.AiSettings
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillType
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

/** A bad field is dropped and filled, never the whole bill; only what was sent can come back. */
class AiDraftReaderTest {
    private fun category(id: Long, parent: Long?, kind: BillCategoryKind = BillCategoryKind.EXPENSE, key: String? = null,
        hidden: Boolean = false, last: Long? = null) =
        BillCategory(id, kind, parent, key, "c$id", "icon", "grey", id, hidden, last, 1)

    private val categories = listOf(
        category(1, null, key = "food"), category(11, 1, last = 7), category(12, 1),
        category(2, null, key = "other"), category(21, 2, key = "other.uncategorized"),
        category(3, null, hidden = true), category(31, 3),
        category(5, null, BillCategoryKind.INCOME, key = "income.other"), category(6, null, BillCategoryKind.INCOME, last = 8),
    )
    private val all = listOf(AiAccountChoice(7, "Card", "CNY", true), AiAccountChoice(8, "Wallet", "USD", false, hidden = true),
        AiAccountChoice(9, "Yen", "JPY", false))
    private val sent = AiPrompt.sentAccounts(all)
    private val now = LocalDateTime.of(2026, 11, 14, 9, 30)

    private fun reader(settings: AiSettings = AiSettings()) = AiDraftReader(settings, categories, sent, all, now, "CNY")
    private fun one(bill: String, settings: AiSettings = AiSettings()) = reader(settings).read("""{"bills":[$bill]}""").drafts.single().second

    @Test fun a_full_bill_comes_through_as_written() {
        val call = reader().read("""{"message":"Two bills","bills":[{"draft_id":"d2","type":"EXPENSE","amount":"68.50",
            "currency":"cny","discount":"5","category_id":1,"sub_category_id":12,"account_id":7,
            "occurred_at":"2026-11-13T12:05","note":" Lunch ","counterparty":"Team","reimbursable":true}]}""")
        assertEquals("Two bills", call.message)
        val (label, draft) = call.drafts.single()
        assertEquals("d2", label)
        assertEquals(BillType.EXPENSE, draft.type)
        assertEquals(6850L, draft.amountMinor)
        assertEquals("CNY", draft.currencyCode)
        assertEquals(500L, draft.discountMinor)
        assertEquals(1L to 12L, draft.categoryId to draft.subCategoryId)
        assertEquals(7L, draft.cashAccountId)
        assertEquals(LocalDateTime.of(2026, 11, 13, 12, 5), draft.occurredAt)
        assertEquals("Lunch", draft.note)
        assertEquals("Team", draft.counterparty)
        assertTrue(draft.reimbursable)
        assertEquals(emptySet<AiDraftFlag>(), draft.flags)
    }

    @Test fun categories_must_be_shown_ones_of_the_right_kind() {
        // A subcategory alone brings its parent; a subcategory passed as the category too.
        assertEquals(1L to 11L, one("""{"type":"EXPENSE","amount":"1","sub_category_id":11}""").let { it.categoryId to it.subCategoryId })
        assertEquals(1L to 12L, one("""{"type":"EXPENSE","amount":"1","category_id":12}""").let { it.categoryId to it.subCategoryId })
        // A subcategory under another parent is dropped; the category stays.
        val mixed = one("""{"type":"EXPENSE","amount":"1","category_id":2,"sub_category_id":11}""")
        assertEquals(2L to null, mixed.categoryId to mixed.subCategoryId)
        assertTrue(AiDraftFlag.CATEGORY !in mixed.flags)
        // Hidden, unknown, of the other kind, or none: the default, flagged.
        for (bad in listOf("\"category_id\":3", "\"category_id\":31", "\"category_id\":99", "\"category_id\":5", "")) {
            val draft = one("""{"type":"EXPENSE","amount":"1"${if (bad.isEmpty()) "" else ",$bad"}}""")
            assertEquals(bad, 2L to 21L, draft.categoryId to draft.subCategoryId)
            assertTrue(bad, AiDraftFlag.CATEGORY in draft.flags)
        }
        assertEquals(5L, one("""{"type":"INCOME","amount":"1","category_id":1}""").categoryId)
        // The default from the settings comes first.
        assertEquals(1L to 12L, one("""{"type":"EXPENSE","amount":"1"}""", AiSettings(defaultExpenseCategoryId = 12))
            .let { it.categoryId to it.subCategoryId })
    }

    @Test fun accounts_fall_back_like_the_bill_form_then_to_the_default() {
        // Only sent accounts count: 8 exists but is hidden, so it was not sent.
        val unsent = one("""{"type":"EXPENSE","amount":"1","category_id":1,"account_id":8}""")
        assertNull(unsent.cashAccountId)
        assertTrue(AiDraftFlag.ACCOUNT in unsent.flags)
        // A subcategory's own last account, as the form does; not the parent's.
        assertEquals(7L, one("""{"type":"EXPENSE","amount":"1","category_id":1,"sub_category_id":11}""").cashAccountId)
        assertNull(one("""{"type":"EXPENSE","amount":"1","category_id":1,"sub_category_id":12}""").cashAccountId)
        val income = one("""{"type":"INCOME","amount":"1","category_id":6}""")
        assertEquals(8L, income.cashAccountId)
        assertEquals("USD", income.currencyCode)
        assertTrue(AiDraftFlag.ACCOUNT !in income.flags)
        val fallback = one("""{"type":"EXPENSE","amount":"1","category_id":1}""", AiSettings(defaultCashAccountId = 9))
        assertEquals(9L, fallback.cashAccountId)
        assertEquals("JPY", fallback.currencyCode)
        assertTrue(AiDraftFlag.ACCOUNT in fallback.flags)
    }

    @Test fun times_follow_the_rules() {
        assertEquals(LocalDateTime.of(2026, 11, 12, 12, 0), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12"}""").occurredAt)
        assertEquals(LocalDateTime.of(2026, 11, 12, 7, 30), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12"}""",
            AiSettings(defaultTimeMinutes = 450)).occurredAt)
        assertEquals(LocalDateTime.of(2026, 11, 12, 8, 1), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12 08:01:59"}""").occurredAt)
        val none = one("""{"type":"EXPENSE","amount":"1"}""")
        assertEquals(now, none.occurredAt)
        assertTrue(AiDraftFlag.TIME !in none.flags)
        for (bad in listOf("yesterday", "2024-01-01T10:00", "2028-01-01")) {
            val draft = one("""{"type":"EXPENSE","amount":"1","occurred_at":"$bad"}""")
            assertEquals(bad, now, draft.occurredAt)
            assertTrue(bad, AiDraftFlag.TIME in draft.flags)
        }
    }

    @Test fun a_day_alone_takes_the_time_of_day_of_now_only_when_chosen() {
        val current = AiSettings(defaultTimeMinutes = 450, defaultTimeNow = true)
        assertEquals(LocalDateTime.of(2026, 11, 12, 9, 30), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12"}""", current).occurredAt)
        assertEquals(LocalDateTime.of(2026, 11, 14, 9, 30), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-14"}""", current).occurredAt)
        // Seconds of now are dropped, as for every other time.
        val reader = AiDraftReader(current, categories, sent, all, now.withSecond(42), "CNY")
        assertEquals(LocalDateTime.of(2026, 11, 12, 9, 30), reader.read("""{"bills":[{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12"}]}""")
            .drafts.single().second.occurredAt)
        // Everything else is as with the fixed time.
        assertEquals(LocalDateTime.of(2026, 11, 12, 8, 1), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-12T08:01"}""", current).occurredAt)
        assertEquals(now, one("""{"type":"EXPENSE","amount":"1"}""", current).occurredAt)
        val bad = one("""{"type":"EXPENSE","amount":"1","occurred_at":"2028-01-01"}""", current)
        assertEquals(now, bad.occurredAt)
        assertTrue(AiDraftFlag.TIME in bad.flags)
        // The fixed time stays as set even when it is later today than now.
        assertEquals(LocalDateTime.of(2026, 11, 14, 12, 0), one("""{"type":"EXPENSE","amount":"1","occurred_at":"2026-11-14"}""").occurredAt)
    }

    @Test fun amounts_are_positive_and_in_the_currency_places() {
        for (bad in listOf("", ",\"amount\":\"0\"", ",\"amount\":\"-3\"", ",\"amount\":\"abc\"")) {
            val draft = one("""{"type":"EXPENSE"$bad}""")
            assertNull(bad, draft.amountMinor)
            assertTrue(bad, AiDraftFlag.AMOUNT in draft.flags)
        }
        assertEquals(1235L, one("""{"type":"EXPENSE","amount":"12.345"}""").amountMinor)
        assertEquals(123456L, one("""{"type":"EXPENSE","amount":"1,234.56"}""").amountMinor)
        assertEquals(1235L, one("""{"type":"EXPENSE","amount":1234.5,"currency":"JPY"}""").amountMinor)
        // An unknown currency follows the account, then the base currency.
        assertEquals("CNY", one("""{"type":"EXPENSE","amount":"1","currency":"XYZ"}""").currencyCode)
        // A discount must be less than the amount.
        assertEquals(0L, one("""{"type":"EXPENSE","amount":"10","discount":"10"}""").discountMinor)
        // Only an expense can be paid back.
        assertFalse(one("""{"type":"INCOME","amount":"10","reimbursable":true}""").reimbursable)
        assertTrue(one("""{"type":"EXPENSE","amount":"10","reimbursable":"true"}""").reimbursable)
    }

    @Test fun transfers_take_the_currency_of_their_account_and_need_one() {
        val transfer = one("""{"type":"TRANSFER","amount":"100","currency":"USD","account_id":9,"to_account_id":7,"category_id":1}""")
        assertEquals(9L to 7L, transfer.cashAccountId to transfer.toCashAccountId)
        assertEquals("JPY", transfer.currencyCode)
        assertEquals(100L, transfer.amountMinor)
        assertNull(transfer.categoryId)
        val outside = one("""{"type":"TRANSFER","amount":"5","to_account_id":7}""")
        assertNull(outside.cashAccountId)
        assertTrue(AiDraftFlag.ACCOUNT !in outside.flags)
        val nowhere = one("""{"type":"TRANSFER","amount":"5","account_id":7,"to_account_id":7}""")
        assertEquals(7L, nowhere.cashAccountId)
        assertNull(nowhere.toCashAccountId)
        assertTrue(AiDraftFlag.ACCOUNT in one("""{"type":"TRANSFER","amount":"5"}""").flags)
    }

    @Test fun a_transfer_said_by_what_arrived_keeps_that_amount() {
        // 1000 yen arrive in the yen account from the CNY card: what left is worked out at the app's rate.
        val received = one("""{"type":"TRANSFER","amount":"1000","currency":"JPY","account_id":7,"to_account_id":9}""")
        assertNull(received.amountMinor)
        assertEquals(1000L, received.toAmountMinor)
        assertEquals("CNY", received.currencyCode)
        assertTrue(received.hasAmount)
        assertTrue(AiDraftFlag.AMOUNT !in received.flags)
        // Said in the leaving account's currency, or in neither, it is what left.
        assertEquals(1000L, one("""{"type":"TRANSFER","amount":"10","currency":"CNY","account_id":7,"to_account_id":9}""").amountMinor)
        assertEquals(1000L, one("""{"type":"TRANSFER","amount":"10","currency":"USD","account_id":7,"to_account_id":9}""").amountMinor)
    }

    @Test fun a_share_without_a_readable_currency_is_flagged() {
        val share = AiDraftReader(AiSettings(), categories, sent, all, now, "CNY", currencyExpected = true)
        val read = share.read("""{"bills":[{"type":"EXPENSE","amount":"9.9","currency":"usd"},{"type":"EXPENSE","amount":"5","account_id":9}]}""").drafts
        assertEquals("USD", read[0].second.currencyCode)
        assertTrue(AiDraftFlag.CURRENCY !in read[0].second.flags)
        // Not read off the share: the account's currency, flagged to check.
        assertEquals("JPY", read[1].second.currencyCode)
        assertTrue(AiDraftFlag.CURRENCY in read[1].second.flags)
        // In a conversation no currency said is the usual case and not flagged.
        assertTrue(AiDraftFlag.CURRENCY !in one("""{"type":"EXPENSE","amount":"5"}""").flags)
    }

    @Test fun an_expense_keeps_the_currency_paid_on_an_account_in_another() {
        val abroad = one("""{"type":"EXPENSE","amount":"1200","currency":"JPY","category_id":1,"account_id":7}""")
        assertEquals("JPY" to 1200L, abroad.currencyCode to abroad.amountMinor)
        assertEquals(7L, abroad.cashAccountId)
        // Not said: the account's currency.
        assertEquals("JPY", one("""{"type":"EXPENSE","amount":"5","category_id":1,"account_id":9}""").currencyCode)
    }

    @Test fun a_rate_or_charged_amount_the_user_gave_is_kept_across_currencies() {
        // 3 USD on the CNY card at the rate the user gave.
        val rated = one("""{"type":"EXPENSE","amount":"3","currency":"USD","category_id":1,"account_id":7,"rate":"7.10"}""")
        assertEquals(java.math.BigDecimal("7.1"), rated.rate)
        assertNull(rated.accountAmountMinor)
        // What the card was charged wins over a rate, as on the bill page.
        val charged = one("""{"type":"EXPENSE","amount":"3","currency":"USD","category_id":1,"account_id":7,"rate":"7.1","account_amount":"21.35"}""")
        assertEquals(2135L, charged.accountAmountMinor)
        assertNull(charged.rate)
        // One currency, no account, or a rate that is not one: nothing is kept.
        val same = one("""{"type":"EXPENSE","amount":"3","category_id":1,"account_id":7,"rate":"7.1","account_amount":"5"}""")
        assertNull(same.rate); assertNull(same.accountAmountMinor)
        assertNull(one("""{"type":"EXPENSE","amount":"3","currency":"USD","category_id":1,"sub_category_id":12,"rate":"7.1"}""").rate)
        for (bad in listOf("\"-1\"", "\"0\"", "\"abc\"", "\"1e12\"")) assertNull(bad,
            one("""{"type":"EXPENSE","amount":"3","currency":"USD","category_id":1,"account_id":7,"rate":$bad}""").rate)
        // A transfer between currencies: what arrived wins, else the rate.
        val arrived = one("""{"type":"TRANSFER","amount":"100","account_id":7,"to_account_id":9,"account_amount":"2050","rate":"20"}""")
        assertEquals(10000L to 2050L, arrived.amountMinor to arrived.toAmountMinor)
        assertNull(arrived.rate)
        assertEquals(java.math.BigDecimal("20.5"),
            one("""{"type":"TRANSFER","amount":"100","account_id":7,"to_account_id":9,"rate":"20.5"}""").rate)
        // Said by what arrived, with the rate too.
        assertEquals(java.math.BigDecimal("20.5"),
            one("""{"type":"TRANSFER","amount":"2050","currency":"JPY","account_id":7,"to_account_id":9,"rate":"20.5"}""").rate)
    }

    @Test fun only_the_shape_of_the_call_can_fail_it() {
        assertEquals(1, reader().read("""{"bills":"[{\"type\":\"EXPENSE\",\"amount\":\"1\"}]"}""").drafts.size)
        assertTrue(reader().read("""{"message":"Nothing here"}""").drafts.isEmpty())
        assertTrue(reader().read("").drafts.isEmpty())
        // Items that are not objects are skipped; there is a limit to how many are read.
        assertEquals(1, reader().read("""{"bills":[1,{"type":"EXPENSE"}]}""").drafts.size)
        assertEquals(20, reader().read("""{"bills":[${List(30) { "{}" }.joinToString(",")}]}""").drafts.size)
        assertThrows(IllegalArgumentException::class.java) { reader().read("""{"bills":[{"type":""") }
        assertThrows(IllegalArgumentException::class.java) { reader().read("""[1]""") }
        assertThrows(IllegalArgumentException::class.java) { reader().read("""{"bills":{"type":"EXPENSE"}}""") }
    }

    @Test fun tags_come_through_only_when_listed_and_never_more_than_a_bill_takes() {
        val listed = (1L..12L).toSet()
        fun tagged(bill: String, tags: Set<Long> = listed) =
            AiDraftReader(AiSettings(autoTag = true), categories, sent, all, now, "CNY", tagIds = tags)
                .read("""{"bills":[$bill]}""").drafts.single().second.tagIds
        assertEquals(listOf(3L, 5L), tagged("""{"amount":"8","tag_ids":[3,99,5,3]}"""))
        // As text, as a string holding the array, or one id alone.
        assertEquals(listOf(4L), tagged("""{"amount":"8","tag_ids":["4"]}"""))
        assertEquals(listOf(2L, 6L), tagged("""{"amount":"8","tag_ids":"[2, 6]"}"""))
        assertEquals(listOf(7L), tagged("""{"amount":"8","tag_ids":7}"""))
        assertEquals((1L..10L).toList(), tagged("""{"amount":"8","tag_ids":[1,2,3,4,5,6,7,8,9,10,11,12]}"""))
        // A transfer takes them too.
        assertEquals(listOf(1L), tagged("""{"type":"TRANSFER","amount":"8","account_id":7,"tag_ids":[1]}"""))
        // With no list sent, nothing the model sends is kept.
        assertEquals(emptyList<Long>(), tagged("""{"amount":"8","tag_ids":[3]}""", emptySet()))
        assertEquals(emptyList<Long>(), one("""{"amount":"8","tag_ids":[3]}""").tagIds)
    }

    @Test fun account_candidates_block_fallback_and_filter_invalid_ids() {
        val extra = (10L..16L).map { AiAccountChoice(it, "Card $it", "CNY", false) }
        val pool = all + extra
        val sentPool = AiPrompt.sentAccounts(pool)
        val r = AiDraftReader(AiSettings(defaultCashAccountId = 9), categories, sentPool, pool, now, "CNY")
        // Multiple candidates keep cashAccountId null, skip category/default fallback, and flag ACCOUNT.
        val ambiguous = r.read("""{"bills":[{"type":"EXPENSE","amount":"10","category_id":1,"sub_category_id":11,
            "account_candidates":[7,8,9,9,10,11,12,13,14,99]}]}""").drafts.single().second
        assertNull(ambiguous.cashAccountId)
        assertEquals(listOf(7L, 9L, 10L, 11L, 12L, 13L), ambiguous.accountCandidates)
        assertTrue(AiDraftFlag.ACCOUNT in ambiguous.flags)
        assertTrue(ambiguous.needsAccountPick)

        // Single valid candidate after filtering is adopted directly.
        val lone = r.read("""{"bills":[{"type":"EXPENSE","amount":"10","account_candidates":[8,7,99]}]}""").drafts.single().second
        assertEquals(7L, lone.cashAccountId)
        assertEquals(emptyList<Long>(), lone.accountCandidates)
        assertFalse(lone.needsAccountPick)

        // Valid explicit account_id clears candidates.
        val explicit = r.read("""{"bills":[{"type":"EXPENSE","amount":"10","account_id":7,"account_candidates":[9,10]}]}""")
            .drafts.single().second
        assertEquals(7L, explicit.cashAccountId)
        assertEquals(emptyList<Long>(), explicit.accountCandidates)

        // Transfers support candidates on both sides and exclude an explicit source from destination candidates.
        val transfer = r.read("""{"bills":[{"type":"TRANSFER","amount":"50",
            "account_candidates":[7,9],"to_account_candidates":[10,11]}]}""").drafts.single().second
        assertNull(transfer.cashAccountId)
        assertNull(transfer.toCashAccountId)
        assertEquals(listOf(7L, 9L), transfer.accountCandidates)
        assertEquals(listOf(10L, 11L), transfer.toAccountCandidates)
        assertTrue(AiDraftFlag.ACCOUNT in transfer.flags)
        assertTrue(transfer.needsAccountPick)

        val fixedFrom = r.read("""{"bills":[{"type":"TRANSFER","amount":"50",
            "account_id":7,"to_account_candidates":[7,10]}]}""").drafts.single().second
        assertEquals(7L, fixedFrom.cashAccountId)
        assertEquals(10L, fixedFrom.toCashAccountId)
        assertEquals(emptyList<Long>(), fixedFrom.toAccountCandidates)
        assertFalse(fixedFrom.needsAccountPick)
    }

    @Test fun repeat_rules_are_parsed_validated_and_flagged_when_invalid_or_early() {
        val valid = one("""{"type":"EXPENSE","amount":"25","category_id":1,"account_id":7,"occurred_at":"2026-11-15",
            "repeat":{"unit":"MONTH","every":1,"last_day_of_month":false,"count":12,"name":"Streaming"}}""")
        assertNotNull(valid.repeat)
        assertEquals(dev.valnook.domain.model.RepeatUnit.MONTH, valid.repeat!!.unit)
        assertEquals(1, valid.repeat!!.every)
        assertEquals(12, valid.repeat!!.endCount)
        assertEquals("Streaming", valid.repeat!!.name)
        assertFalse(AiDraftFlag.REPEAT in valid.flags)
        assertFalse(AiDraftFlag.REPEAT_EARLY in valid.flags)

        // Invalid rules drop repeat and raise AiDraftFlag.REPEAT.
        for (badRepeat in listOf(
            """{"unit":"CENTURY"}""",
            """{"unit":"DAY","last_day_of_month":true}""",
            """{"unit":"MONTH","every":100}""",
            """{"unit":"MONTH","until":"2026-11-01","count":5}""",
            """{"unit":"MONTH","until":"2026-11-01"}""",
            """{"unit":"MONTH","count":1000}""",
            """"monthly"""",
        )) {
            val d = one("""{"type":"EXPENSE","amount":"25","occurred_at":"2026-11-14","repeat":$badRepeat}""")
            assertNull(badRepeat, d.repeat)
            assertTrue(badRepeat, AiDraftFlag.REPEAT in d.flags)
        }

        // First date more than one period before now raises REPEAT_EARLY.
        val early = one("""{"type":"EXPENSE","amount":"25","occurred_at":"2026-10-01","repeat":{"unit":"MONTH"}}""")
        assertNotNull(early.repeat)
        assertTrue(AiDraftFlag.REPEAT_EARLY in early.flags)
    }

    @Test fun account_currency_narrows_candidates_corrects_siblings_and_preserves_stated_settlement() {
        val pool = listOf(
            AiAccountChoice(10, "Alpha · CNY", "CNY", false, credit = true, mainId = 1, mainName = "Alpha"),
            AiAccountChoice(11, "Alpha · HKD", "HKD", false, credit = true, mainId = 1, mainName = "Alpha"),
            AiAccountChoice(12, "Beta · HKD", "HKD", false, credit = true, mainId = 2, mainName = "Beta"),
            AiAccountChoice(13, "Gamma · CNY", "CNY", false, credit = false, mainId = 3, mainName = "Gamma"),
            AiAccountChoice(14, "Gamma · USD", "USD", false, credit = false, mainId = 3, mainName = "Gamma"),
        )
        val r = AiDraftReader(AiSettings(defaultCashAccountId = 10), categories, pool, pool, now, "CNY")

        // [CNY, HKD] with account_currency=HKD auto-selects HKD and applies 16700L.
        val narrowedOne = r.read(
            """{"bills":[{"type":"EXPENSE","amount":"20.99","currency":"USD",
                "account_amount":"167","account_currency":"HKD","account_candidates":[10,11]}]}""",
        ).drafts.single().second
        assertEquals(11L, narrowedOne.cashAccountId)
        assertEquals(emptyList<Long>(), narrowedOne.accountCandidates)
        assertEquals(16700L, narrowedOne.accountAmountMinor)
        assertFalse(AiDraftFlag.ACCOUNT in narrowedOne.flags)

        // [CNY, HKD A, HKD B] narrows to the two HKD candidates and keeps stated settlement.
        val narrowedTwo = r.read(
            """{"bills":[{"type":"EXPENSE","amount":"20.99","currency":"USD",
                "account_amount":"167","account_currency":"HKD","account_candidates":[10,11,12]}]}""",
        ).drafts.single().second
        assertNull(narrowedTwo.cashAccountId)
        assertEquals(listOf(11L, 12L), narrowedTwo.accountCandidates)
        assertNull(narrowedTwo.accountAmountMinor)
        assertEquals("167", narrowedTwo.statedAccountAmount)
        assertEquals("HKD", narrowedTwo.statedAccountCurrency)
        assertTrue(AiDraftFlag.ACCOUNT in narrowedTwo.flags)

        // Explicit CNY sub-account under Alpha auto-corrects to Alpha's unique HKD sibling.
        val corrected = r.read(
            """{"bills":[{"type":"EXPENSE","amount":"20.99","currency":"USD",
                "account_amount":"167.00","account_currency":"HKD","account_id":10}]}""",
        ).drafts.single().second
        assertEquals(11L, corrected.cashAccountId)
        assertEquals(16700L, corrected.accountAmountMinor)

        // Without account_currency, pending candidates still preserve statedAccountAmount.
        val pendingNoCur = r.read(
            """{"bills":[{"type":"EXPENSE","amount":"20.99","currency":"USD",
                "account_amount":"167","account_candidates":[10,11]}]}""",
        ).drafts.single().second
        assertNull(pendingNoCur.cashAccountId)
        assertNull(pendingNoCur.accountAmountMinor)
        assertEquals("167", pendingNoCur.statedAccountAmount)
        assertNull(pendingNoCur.statedAccountCurrency)

        // No HKD sibling under Gamma: keeps CNY account and rejects misapplying 167 HKD as CNY.
        val mismatched = r.read(
            """{"bills":[{"type":"EXPENSE","amount":"20.99","currency":"USD",
                "account_amount":"167","account_currency":"HKD","account_id":13}]}""",
        ).drafts.single().second
        assertEquals(13L, mismatched.cashAccountId)
        assertNull(mismatched.accountAmountMinor)

        // Transfer to_account_candidates narrows by account_currency and preserves stated fields when still ambiguous.
        val transfer = r.read(
            """{"bills":[{"type":"TRANSFER","amount":"100","account_id":13,
                "account_amount":"108","account_currency":"HKD","to_account_candidates":[10,11,12]}]}""",
        ).drafts.single().second
        assertNull(transfer.toCashAccountId)
        assertEquals(listOf(11L, 12L), transfer.toAccountCandidates)
        assertNull(transfer.toAmountMinor)
        assertEquals("108", transfer.statedAccountAmount)
        assertEquals("HKD", transfer.statedAccountCurrency)
    }
}
