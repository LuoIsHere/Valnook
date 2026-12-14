package dev.valnook.feature.bills

import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.BillAccountChoice
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDateTime

/** The figures of a refund or reimbursement as it is typed. Synthetic data only. */
class BillSettleTest {
    private fun account(id: Long, currency: String) = BillAccountChoice(id, 1, "Synthetic Bank", "S$id", Currency.of(currency),
        0, false, null, false, 0, true, 0, id, "bank", null)
    private val accounts = listOf(account(1, "CNY"), account(3, "USD"))
    private val usd = Currency.of("USD")
    private val settings = AppSettings(Currency.of("CNY"), listOf(FxRate(usd, Currency.of("CNY"), BigDecimal("7.2"))))
    private val time = LocalDateTime.of(2026, 11, 14, 8, 30)

    /** 10.00 USD paid from the USD account, coming back to the CNY one. */
    private val parent = Bill(id = 1, type = BillType.EXPENSE, occurredAtMs = 0, amountMinor = 1000, currency = usd,
        discountMinor = 0, cashAccountId = 3, accountCurrency = usd, accountAmountMinor = 1000, rate = BigDecimal.ONE,
        rateSource = BillRateSource.SAME, transferKind = null, toCashAccountId = null, toCurrency = null, toAmountMinor = null,
        feeMinor = 0, counterparty = "", categoryId = 1, subCategoryId = null, countInStats = true, reimbursable = false,
        reimburseState = ReimburseState.NONE, parentId = null, note = "", revision = 1, createdAtMs = 0, updatedAtMs = 0)

    private fun settle(amount: String, rates: AppSettings = settings, type: BillType = BillType.REFUND) = BillSettleViewModel.compute(
        SettleState(type, loaded = true, parent = parent, accounts = accounts,
            form = SettleForm(BillExpression(amount), cashAccountId = 1, occurredAt = time)), rates, FxContext(), emptyMap())

    @Test fun an_empty_or_zero_amount_is_missing_the_amount_not_the_rate() {
        listOf("", "0", "0.00").forEach { amount ->
            val s = settle(amount)
            assertEquals(SettleProblem.AMOUNT, s.problem)
            assertEquals(0, BigDecimal("7.2").compareTo(s.rate))
            assertNull(s.receivedMinor)
        }
        val typed = settle("5")
        assertNull(typed.problem)
        assertEquals(3600L, typed.receivedMinor)
        // With no rate at all the rate is what is missing, whatever the amount.
        assertNull(settle("", AppSettings(Currency.of("CNY"))).rate)
        assertEquals(SettleProblem.RATE, settle("5", AppSettings(Currency.of("CNY"))).problem)
    }

    @Test fun a_reimbursement_may_go_beyond_what_is_left_and_a_refund_may_not() {
        // 10.00 left: a refund of 12.00 is too much, a reimbursement of 12.00 goes 2.00 beyond it.
        assertEquals(SettleProblem.OVER, settle("12").problem)
        assertEquals(0L, settle("12").beyondMinor)
        val back = settle("12", type = BillType.REIMBURSEMENT)
        assertNull(back.problem)
        assertEquals(200L, back.beyondMinor)
        assertEquals(8640L, back.receivedMinor)
        assertEquals(0L, settle("10", type = BillType.REIMBURSEMENT).beyondMinor)
    }
}
