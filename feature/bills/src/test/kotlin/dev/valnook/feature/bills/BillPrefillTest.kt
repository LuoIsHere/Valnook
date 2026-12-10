package dev.valnook.feature.bills

import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillPrefillFields
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneId

/** A form filled in elsewhere saves exactly as the bill page would, or is left for the page when it could not. */
class BillPrefillTest {
    private fun account(id: Long, currency: String) = BillAccountChoice(id, 1, "Synthetic Bank", "S$id", Currency.of(currency),
        0, false, null, false, 0, true, 0, id, "bank", null)
    private val accounts = listOf(account(1, "CNY"), account(2, "CNY"), account(3, "USD"))
    private val settings = AppSettings(Currency.of("CNY"), listOf(FxRate(Currency.of("USD"), Currency.of("CNY"), BigDecimal("7.2"))))
    private val zone = ZoneId.of("Asia/Shanghai")
    private val time = LocalDateTime.of(2026, 11, 14, 8, 30, 15)

    private fun draft(form: BillForm) = BillPrefill.draft(form, accounts, settings, FxContext(), emptyMap(), zone)

    @Test fun an_expense_to_be_paid_back_is_kept_out_of_the_totals_like_on_the_page() {
        val form = BillPrefill.form(BillType.EXPENSE, 6800, "CNY", time, accounts, "CNY", discountMinor = 300,
            cashAccountId = 1, categoryId = 10, subCategoryId = 11, note = "Lunch", counterparty = "Team", reimbursable = true)
        assertNull(form.currencyCode)
        assertEquals(LocalDateTime.of(2026, 11, 14, 8, 30), form.occurredAt)
        val bill = draft(form)!!
        assertEquals(BillType.EXPENSE, bill.type)
        assertEquals(6800L to 300L, bill.amountMinor to bill.discountMinor)
        assertEquals(6500L, bill.accountAmountMinor)
        assertEquals(10L to 11L, bill.categoryId to bill.subCategoryId)
        assertTrue(bill.reimbursable)
        assertFalse(bill.countInStats)
        assertEquals("Team", bill.counterparty)
        assertEquals(time.withSecond(0).atZone(zone).toInstant().toEpochMilli(), bill.occurredAtMs)
        // Unmarked on the page it counts again, as a bill marked there would.
        assertEquals(true, form.countedBeforeReimbursable)
    }

    @Test fun another_currency_is_converted_at_the_suggested_rate() {
        val form = BillPrefill.form(BillType.EXPENSE, 1000, "USD", time, accounts, "CNY", cashAccountId = 1, categoryId = 10)
        assertEquals("USD", form.currencyCode)
        val bill = draft(form)!!
        assertEquals("USD", bill.currencyCode)
        assertEquals(7200L, bill.accountAmountMinor)
        // Without a rate the page has to ask for one.
        assertNull(BillPrefill.draft(form, accounts, AppSettings(Currency.of("CNY")), FxContext(), emptyMap(), zone))
    }

    @Test fun a_rate_or_charged_amount_given_is_used_for_this_bill_only() {
        val rated = BillPrefill.form(BillType.EXPENSE, 1000, "USD", time, accounts, "CNY", cashAccountId = 1, categoryId = 10,
            rate = BigDecimal("7"))
        assertEquals("7", rated.rate)
        val bill = draft(rated)!!
        assertEquals(7000L, bill.accountAmountMinor)
        assertEquals(BillRateSource.ONE_TIME, bill.rateSource)
        // What the account was charged: the rate is worked out from it.
        val charged = draft(BillPrefill.form(BillType.EXPENSE, 1000, "USD", time, accounts, "CNY", cashAccountId = 1,
            categoryId = 10, rate = BigDecimal("7"), accountAmountMinor = 7100))!!
        assertEquals(7100L, charged.accountAmountMinor)
        assertEquals(BillRateSource.DERIVED, charged.rateSource)
        // Saved even with no rate of the app's own.
        assertNotNull(BillPrefill.draft(rated, accounts, AppSettings(Currency.of("CNY")), FxContext(), emptyMap(), zone))
        // In the account's own currency there is nothing to convert.
        assertNull(BillPrefill.form(BillType.EXPENSE, 1000, "CNY", time, accounts, "CNY", cashAccountId = 1, rate = BigDecimal("7")).rate)
        // A transfer between currencies at the rate given, or by both amounts.
        val transfer = draft(BillPrefill.form(BillType.TRANSFER, 7000, "CNY", time, accounts, "CNY", cashAccountId = 1,
            toCashAccountId = 3, rate = BigDecimal("0.14")))!!
        assertEquals(980L, transfer.toAmountMinor)
        assertEquals(BillRateSource.ONE_TIME, transfer.rateSource)
        val both = draft(BillPrefill.form(BillType.TRANSFER, 7000, "CNY", time, accounts, "CNY", cashAccountId = 1,
            toCashAccountId = 3, toAmountMinor = 990, rate = BigDecimal("0.14")))!!
        assertEquals(7000L to 990L, both.amountMinor to both.toAmountMinor)
        assertEquals(BillRateSource.DERIVED, both.rateSource)
    }

    @Test fun an_empty_or_zero_amount_is_missing_the_amount_not_the_rate() {
        val empty = BillPrefill.form(BillType.EXPENSE, null, "USD", time, accounts, "CNY", cashAccountId = 1, categoryId = 10)
        val forms = listOf(empty, empty.copy(amount = BillExpression("0")), empty.copy(amount = BillExpression("0.00")),
            // An account amount typed before the amount: there is nothing yet to work a rate out from.
            empty.copy(accountAmount = BillExpression("72")))
        forms.forEach { form ->
            val preview = BillEditorViewModel.preview(form, accounts, settings, FxContext(), emptyMap())
            assertTrue(preview.crossCurrency)
            assertFalse(preview.missingRate)
            assertEquals(0, BigDecimal("7.2").compareTo(preview.rate))
            assertEquals(BillRateSource.MANUAL, preview.rateSource)
            assertNull(preview.convertedMinor)
            assertEquals(BillProblem.AMOUNT, preview.problem)
        }
        // A rate typed for this bill shows before the amount is there.
        val typed = BillEditorViewModel.preview(empty.copy(rate = "7.1"), accounts, settings, FxContext(), emptyMap())
        assertEquals(0, BigDecimal("7.1").compareTo(typed.rate))
        assertFalse(typed.missingRate)
        // A draft from elsewhere (an AI card) with an amount of 0 reads the same.
        val figures = BillPrefill.figures(BillPrefillFields(BillType.EXPENSE, 0, "USD", time, cashAccountId = 1, categoryId = 10),
            accounts, settings, FxContext(), emptyMap())
        assertFalse(figures.missingRate)
        assertNull(figures.convertedMinor)
        // Only when there is no rate at all is it missing, amount or not.
        val noRates = AppSettings(Currency.of("CNY"))
        assertTrue(BillEditorViewModel.preview(empty, accounts, noRates, FxContext(), emptyMap()).missingRate)
        // In one currency an empty amount converts to nothing and needs no rate.
        val same = BillEditorViewModel.preview(BillPrefill.form(BillType.EXPENSE, null, "CNY", time, accounts, "CNY",
            cashAccountId = 1, categoryId = 10), accounts, noRates, FxContext(), emptyMap())
        assertFalse(same.missingRate)
        assertNull(same.convertedMinor)
        assertEquals(BillProblem.AMOUNT, same.problem)
    }

    @Test fun a_negative_fee_saves_while_the_amount_still_outweighs_it() {
        val form = BillPrefill.form(BillType.TRANSFER, 10_000, "CNY", time, accounts, "CNY", cashAccountId = 1, toCashAccountId = 2)
        assertEquals(-500L, draft(form.copy(fee = BillExpression("−5")))!!.feeMinor)
        val preview = { fee: String -> BillEditorViewModel.preview(form.copy(fee = BillExpression(fee)), accounts, settings,
            FxContext(), emptyMap()).problem }
        assertNull(preview("−99.99"))
        assertEquals(BillProblem.FEE, preview("−100"))
        assertEquals(BillProblem.FEE, preview("−100.01"))
    }

    @Test fun a_transfer_to_a_credit_card_notes_itself_a_repayment_until_it_is_not_one() {
        val card = account(4, "CNY").copy(isCredit = true)
        val all = accounts + card
        val note = creditRepaymentNote()
        // A draft (from an AI reply) to the card without a note gets one, and saves with it.
        val form = BillPrefill.form(BillType.TRANSFER, 10_000, "CNY", time, all, "CNY", cashAccountId = 1, toCashAccountId = 4)
        assertEquals(note to note, form.note to form.autoNote)
        assertEquals(note, BillPrefill.draft(form, all, settings, FxContext(), emptyMap(), zone)!!.note)
        assertEquals("Mine", BillPrefill.form(BillType.TRANSFER, 10_000, "CNY", time, all, "CNY", cashAccountId = 1,
            toCashAccountId = 4, note = "Mine").note)
        // Another receiving account, or another kind of bill, takes it out again; a note changed by hand stays.
        assertEquals("" to null, form.copy(toCashAccountId = 2).withRepaymentNote(all).let { it.note to it.autoNote })
        assertEquals("", form.copy(toCashAccountId = null, toExternal = true).withRepaymentNote(all).note)
        val expense = form.copy(tab = BillTab.EXPENSE).withRepaymentNote(all)
        assertEquals("", expense.note)
        assertEquals(note, expense.copy(tab = BillTab.TRANSFER).withRepaymentNote(all).note)
        assertEquals("Paid early" to null, form.copy(note = "Paid early", toCashAccountId = 2).withRepaymentNote(all)
            .let { it.note to it.autoNote })
        // A note the bill had when its edit began is never taken out.
        val edited = form.copy(autoNote = null)
        assertEquals(note, edited.copy(toCashAccountId = 2).withRepaymentNote(all).note)
    }

    @Test fun rates_read_with_six_significant_digits() {
        assertEquals("0.848896", shortRate(BigDecimal("0.848896434635")))
        assertEquals("7.1", shortRate(BigDecimal("7.10000")))
        assertEquals("0.000123457", shortRate(BigDecimal("0.000123456789")))
        assertEquals("150.124", shortRate(BigDecimal("150.1235")))
    }

    @Test fun incomplete_forms_are_left_for_the_page() {
        assertNull(draft(BillPrefill.form(BillType.EXPENSE, null, "CNY", time, accounts, "CNY", categoryId = 10)))
        assertNull(draft(BillPrefill.form(BillType.EXPENSE, 100, "CNY", time, accounts, "CNY")))
        assertNull(draft(BillPrefill.form(BillType.TRANSFER, 100, "CNY", time, accounts, "CNY")))
        // An account no longer there is not kept: the bill goes on no account, as the page would show it.
        val gone = BillPrefill.form(BillType.INCOME, 100, "CNY", time, accounts, "CNY", cashAccountId = 99, categoryId = 20)
        assertNull(gone.cashAccountId)
        assertEquals(BillType.INCOME, draft(gone)!!.type)
    }

    @Test fun transfers_inside_outside_and_between_currencies() {
        val inside = draft(BillPrefill.form(BillType.TRANSFER, 500, "CNY", time, accounts, "CNY", cashAccountId = 1, toCashAccountId = 2))!!
        assertEquals(TransferKind.INTERNAL, inside.transferKind)
        assertEquals(500L, inside.toAmountMinor)
        val out = draft(BillPrefill.form(BillType.TRANSFER, 500, "CNY", time, accounts, "CNY", cashAccountId = 1, counterparty = "Landlord"))!!
        assertEquals(TransferKind.TO_EXTERNAL, out.transferKind)
        assertEquals("Landlord", out.counterparty)
        val into = draft(BillPrefill.form(BillType.TRANSFER, 500, "CNY", time, accounts, "CNY", toCashAccountId = 3))!!
        assertEquals(TransferKind.FROM_EXTERNAL, into.transferKind)
        assertEquals("USD", into.currencyCode)
        val cross = draft(BillPrefill.form(BillType.TRANSFER, 7200, "CNY", time, accounts, "CNY", cashAccountId = 1, toCashAccountId = 3))!!
        assertEquals(1000L, cross.toAmountMinor)
        // Said by what arrived: what left follows at the same rate.
        val received = draft(BillPrefill.form(BillType.TRANSFER, null, "CNY", time, accounts, "CNY", cashAccountId = 1,
            toCashAccountId = 3, toAmountMinor = 1000))!!
        assertEquals(7200L to 1000L, received.amountMinor to received.toAmountMinor)
        // Without a rate both sides cannot be known: the page asks.
        assertNull(BillPrefill.draft(BillPrefill.form(BillType.TRANSFER, null, "CNY", time, accounts, "CNY", cashAccountId = 1,
            toCashAccountId = 3, toAmountMinor = 1000), accounts, AppSettings(Currency.of("CNY")), FxContext(), emptyMap(), zone))
    }

    @Test fun pictures_brought_along_are_new_to_the_bill() {
        // The page lets go of them if it closes unsaved. (The form's encoding needs Android; the UI tests open it.)
        val form = BillPrefill.form(BillType.EXPENSE, 1250, "USD", time, accounts, "CNY", cashAccountId = 1, categoryId = 10,
            note = "Book", images = listOf(BillImage("a".repeat(64), 10, 2, 2)))
        assertEquals(listOf("a".repeat(64)), form.addedImages)
    }

    @Test fun fields_from_another_feature_open_figure_and_save_as_the_same_form() {
        val fields = BillPrefillFields(BillType.EXPENSE, 1000, "USD", time, cashAccountId = 1, categoryId = 10,
            note = "Taxi")
        val form = BillPrefill.form(BillType.EXPENSE, 1000, "USD", time, accounts, "CNY", cashAccountId = 1,
            categoryId = 10, note = "Taxi")
        assertEquals(form, BillPrefill.form(fields, accounts, "CNY"))
        assertEquals(draft(form), BillPrefill.draft(fields, accounts, settings, FxContext(), emptyMap(), zone))
        val figures = BillPrefill.figures(fields, accounts, settings, FxContext(), emptyMap())
        assertTrue(figures.crossCurrency)
        assertFalse(figures.missingRate)
        assertEquals("USD" to "CNY", figures.currency?.code to figures.accountCurrency?.code)
        assertEquals(1000L to 7200L, figures.amountMinor to figures.convertedMinor)
        assertEquals(BillRateSource.MANUAL, figures.rateSource)
        // With no rate the figures say so, as the page would.
        val noRates = AppSettings(Currency.of("CNY"))
        assertTrue(BillPrefill.figures(fields, accounts, noRates, FxContext(), emptyMap()).missingRate)
    }
}
