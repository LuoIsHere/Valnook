package dev.valnook.domain

import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditBillingFocus
import dev.valnook.domain.calculation.CreditLimitCalculator
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class CreditAccountsTest {
    private val cny = Currency.of("CNY")

    private val usd = Currency.of("USD")
    private val jpy = Currency.of("JPY")

    private fun credit(id: Long, balance: Long, limit: Long? = 20_000, source: Long? = null,
        parentId: Long = 1, currency: Currency = cny, ratioE8: Long? = null) =
        CashAccount(parentId, currency, balance, 1, id, "Card $id", creditProfile = CreditAccountProfile(
            limit, 12, CreditDueRule.AfterStatementDays(20), source, limitRatioE8 = ratioE8))

    @Test fun creditLimitSumsDebtsAndAddsOverpaymentsToWhatIsAvailable() {
        val accounts = listOf(credit(1, -12_000), credit(2, -3_000, null, 1), credit(3, 3_000, null, 1))
        val result = CreditLimitCalculator.calculate(3, accounts)
        assertEquals(BigDecimal("15000"), result.usedLimitMinor)
        assertEquals(BigDecimal("8000"), result.availableLimitMinor)
        assertEquals(BigDecimal("3000"), result.ownOverpaymentMinor)
    }

    @Test fun anOverpaymentIsAvailableOnAZeroLimit() {
        val result = CreditLimitCalculator.calculate(1, listOf(credit(1, 4_500, limit = 0)))
        assertEquals(BigDecimal("4500"), result.availableLimitMinor)
        assertEquals(0, result.overLimitMinor.signum())
    }

    @Test fun anOverpaymentOnAnotherCardOffsetsTheExcess() {
        val accounts = listOf(credit(1, -21_000), credit(2, 600, null, 1))
        val covered = CreditLimitCalculator.calculate(1, accounts)
        assertEquals(BigDecimal("-400"), covered.availableLimitMinor)
        assertEquals(BigDecimal("400"), covered.overLimitMinor)
        val cleared = CreditLimitCalculator.calculate(1, listOf(credit(1, -21_000), credit(2, 1_000, null, 1)))
        assertEquals(0, cleared.availableLimitMinor.signum())
        assertEquals(0, cleared.overLimitMinor.signum())
    }

    @Test fun overLimitAndSharedRootAreDerived() {
        val accounts = listOf(credit(1, -12_000), credit(2, -8_320, null, 1))
        val result = CreditLimitCalculator.calculate(2, accounts)
        assertEquals(1, result.rootAccountId)
        assertEquals(BigDecimal("320"), result.overLimitMinor)
    }

    @Test fun sharedLimitWorksAcrossMainAccounts() {
        val accounts = listOf(credit(1, -12_000), credit(2, -3_000, null, 1, parentId = 2))
        val member = CreditLimitCalculator.calculate(2, accounts)
        val root = CreditLimitCalculator.calculate(1, accounts)
        assertEquals(BigDecimal("5000"), member.availableLimitMinor)
        assertEquals(BigDecimal("15000"), root.usedLimitMinor)
        assertEquals(1, root.sharedWithCount)
        assertEquals(emptyList<CreditLimitConversion>(), root.conversions)
    }

    @Test fun anotherCurrencyIsWorkedOutInTheRootsCurrencyThroughItsRatio() {
        // 100,000.00 CNY shared by a USD card at 1 USD = 7 CNY; 1,000.00 CNY and 100.00 USD owed.
        val accounts = listOf(credit(1, -100_000, limit = 10_000_000),
            credit(2, -10_000, null, 1, parentId = 2, currency = usd, ratioE8 = 700_000_000))
        val root = CreditLimitCalculator.calculate(1, accounts)
        assertEquals(BigDecimal("170000"), root.usedLimitMinor)
        assertEquals(BigDecimal("9830000"), root.availableLimitMinor)
        assertEquals(listOf(CreditLimitConversion(usd, 700_000_000)), root.conversions)
        assertEquals("CNY", root.rootCurrency.code)
        val member = CreditLimitCalculator.calculate(2, accounts)
        assertEquals(BigDecimal("1428571"), member.totalLimitMinor)
        assertEquals(BigDecimal("24286"), member.usedLimitMinor)
        assertEquals(BigDecimal("1404285"), member.availableLimitMinor)
        assertEquals(BigDecimal("10000"), member.ownDebtMinor)
        assertEquals(700_000_000L, member.ratioE8)
    }

    @Test fun zeroDigitCurrenciesConvertAtTheirOwnDigits() {
        // A JPY card on a CNY limit at 1 JPY = 0.05 CNY, and a CNY card on a JPY limit at 1 CNY = 20 JPY.
        val onCny = listOf(credit(1, -1, limit = 1_000_000),
            credit(2, 0, null, 1, currency = jpy, ratioE8 = 5_000_000))
        val jpyCard = CreditLimitCalculator.calculate(2, onCny)
        assertEquals(BigDecimal("200000"), jpyCard.totalLimitMinor)
        assertEquals(BigDecimal("1"), jpyCard.usedLimitMinor)
        assertEquals(BigDecimal("199999"), jpyCard.availableLimitMinor)
        val onJpy = listOf(credit(1, 0, limit = 100_000, currency = jpy),
            credit(2, -3, null, 1, currency = cny, ratioE8 = 2_000_000_000))
        val root = CreditLimitCalculator.calculate(1, onJpy)
        assertEquals(BigDecimal("1"), root.usedLimitMinor)
        assertEquals(BigDecimal("99999"), root.availableLimitMinor)
        assertEquals(BigDecimal("500000"), CreditLimitCalculator.calculate(2, onJpy).totalLimitMinor)
    }

    @Test fun anOverpaymentInAnotherCurrencyAddsThroughItsRatio() {
        val accounts = listOf(credit(1, 0, limit = 0),
            credit(2, 1_000, null, 1, currency = usd, ratioE8 = 700_000_000))
        assertEquals(BigDecimal("7000"), CreditLimitCalculator.calculate(1, accounts).availableLimitMinor)
        val member = CreditLimitCalculator.calculate(2, accounts)
        assertEquals(BigDecimal("1000"), member.availableLimitMinor)
        assertEquals(BigDecimal("1000"), member.ownOverpaymentMinor)
    }

    @Test fun usedRoundsUpAndLimitAndAvailableRoundDown() {
        // 0.01 USD at 7.1 uses 0.071 CNY of a 100.00 CNY limit.
        val accounts = listOf(credit(1, 0, limit = 10_000),
            credit(2, -1, null, 1, currency = usd, ratioE8 = 710_000_000))
        val root = CreditLimitCalculator.calculate(1, accounts)
        assertEquals(BigDecimal("8"), root.usedLimitMinor)
        assertEquals(BigDecimal("9992"), root.availableLimitMinor)
        val member = CreditLimitCalculator.calculate(2, accounts)
        assertEquals(BigDecimal("1408"), member.totalLimitMinor)
        assertEquals(BigDecimal("1"), member.usedLimitMinor)
        assertEquals(BigDecimal("1407"), member.availableLimitMinor)
        val over = CreditLimitCalculator.calculate(1, listOf(credit(1, 0, limit = 0),
            credit(2, -1, null, 1, currency = usd, ratioE8 = 710_000_000)))
        assertEquals(BigDecimal("-8"), over.availableLimitMinor)
        assertEquals(BigDecimal("8"), over.overLimitMinor)
    }

    @Test fun aRatioIsNeededInAnotherCurrencyAndRefusedInTheSame() {
        fun code(accounts: List<CashAccount>, id: Long) = assertThrows(DomainException::class.java) {
            CreditLimitCalculator.calculate(id, accounts)
        }.code
        val missing = listOf(credit(1, 0), credit(2, 0, null, 1, currency = usd))
        assertEquals(ErrorCode.CREDIT_SOURCE_CURRENCY, code(missing, 2))
        assertEquals(ErrorCode.CREDIT_SOURCE_CURRENCY, code(missing, 1))
        val sameCurrency = listOf(credit(1, 0), credit(2, 0, null, 1, ratioE8 = 100_000_000))
        assertEquals(ErrorCode.CREDIT_SOURCE_CURRENCY, code(sameCurrency, 2))
        val zero = listOf(credit(1, 0), credit(2, 0, null, 1, currency = usd, ratioE8 = 0))
        assertEquals(ErrorCode.CREDIT_SOURCE_CURRENCY, code(zero, 2))
        val chain = listOf(credit(1, 0), credit(2, 0, null, 1, parentId = 2), credit(3, 0, null, 2, parentId = 3))
        assertEquals(ErrorCode.CREDIT_SOURCE_CHAIN, code(chain, 3))
    }

    @Test fun aRatioFromTwoLimitsGivesBackTheLimitTyped() {
        // 50,000.00 CNY over 7,000.00 USD: 7.142857142857..., rounded down to 8 decimals.
        val ratio = CreditLimitRatio.fromLimits(5_000_000, cny, 700_000, usd)
        assertEquals(714_285_714L, ratio)
        assertEquals(700_000L, CreditLimitRatio.limitFor(5_000_000, cny, usd, ratio))
        assertEquals(5_000_000L, CreditLimitRatio.fromLimits(1_000_000, cny, 200_000, jpy))
        assertEquals(200_000L, CreditLimitRatio.limitFor(1_000_000, cny, jpy, 5_000_000))
        // Eight decimals cannot give back 7,000,000.00 CNY from 1,000,000.00 USD: rounded up, it shows less.
        val wide = CreditLimitRatio.fromLimits(100_000_000, usd, 700_000_000, cny)
        assertEquals(14_285_715L, wide)
        assertTrue(CreditLimitRatio.limitFor(100_000_000, usd, cny, wide) < 700_000_000)
        assertEquals(100_000L, CreditLimitRatio.limitFor(100_000, cny, cny, null))
        assertEquals("7.1", CreditLimitRatio.format(710_000_000))
        assertThrows(DomainException::class.java) { CreditLimitRatio.fromLimits(0, cny, 100, usd) }
    }

    @Test fun billingRulesClampMonthsAndCrossYears() {
        assertEquals(LocalDate.of(2028, 2, 29), CreditBillingCalendar.calculate(
            LocalDate.of(2028, 2, 29), 31, CreditDueRule.AfterStatementDays(20)).latestStatement)
        assertEquals(LocalDate.of(2027, 3, 5), CreditBillingCalendar.dueDate(
            LocalDate.of(2027, 2, 28), CreditDueRule.FixedDayOfMonth(5)))
        assertEquals(LocalDate.of(2027, 1, 5), CreditBillingCalendar.dueDate(
            LocalDate.of(2026, 12, 12), CreditDueRule.FixedDayOfMonth(5)))
        assertEquals(LocalDate.of(2027, 2, 28), CreditBillingCalendar.dueDate(
            LocalDate.of(2027, 2, 5), CreditDueRule.FixedDayOfMonth(31)))
        assertEquals(LocalDate.of(2026, 10, 20), CreditBillingCalendar.dueDate(
            LocalDate.of(2026, 10, 5), CreditDueRule.FixedDayOfMonth(20)))
        assertEquals(LocalDate.of(2026, 11, 14), CreditBillingCalendar.dueDate(
            LocalDate.of(2026, 10, 25), CreditDueRule.AfterStatementDays(20)))
    }

    @Test fun billingFocusHandlesDueAndStatementToday() {
        val due = CreditBillingCalendar.calculate(LocalDate.of(2026, 10, 20), 12,
            CreditDueRule.AfterStatementDays(20))
        assertEquals(CreditBillingFocus.DUE, due.focus)
        assertEquals(12, due.daysRemaining)
        val statement = CreditBillingCalendar.calculate(LocalDate.of(2026, 10, 12), 12,
            CreditDueRule.FixedDayOfMonth(5))
        assertEquals(CreditBillingFocus.STATEMENT, statement.focus)
        assertEquals(0, statement.daysRemaining)
        val dueToday = CreditBillingCalendar.calculate(LocalDate.of(2026, 11, 14), 25,
            CreditDueRule.AfterStatementDays(20))
        assertEquals(CreditBillingFocus.DUE, dueToday.focus)
        assertEquals(0, dueToday.daysRemaining)
    }

    @Test fun invalidBillingRulesAreRejected() {
        assertThrows(DomainException::class.java) {
            CreditBillingCalendar.calculate(LocalDate.of(2026, 1, 1), 0,
                CreditDueRule.AfterStatementDays(20))
        }
        assertThrows(DomainException::class.java) {
            CreditBillingCalendar.calculate(LocalDate.of(2026, 1, 1), 1,
                CreditDueRule.AfterStatementDays(366))
        }
    }

    @Test fun temporaryLimitAppliesThroughEndDayAndSharesThroughRatio() {
        val endDay = LocalDate.of(2026, 12, 31).toEpochDay()
        val root = CashAccount(
            1, cny, -100_000, 1, 1, "Root",
            creditProfile = CreditAccountProfile(
                1_000_000, 12, CreditDueRule.AfterStatementDays(20), null,
                tempLimitDeltaMinor = 500_000, tempLimitEndEpochDay = endDay,
            ),
        )
        val childUsd = CashAccount(
            2, usd, -10_000, 1, 2, "USD Card",
            creditProfile = CreditAccountProfile(
                null, 12, CreditDueRule.AfterStatementDays(20), 1, limitRatioE8 = 700_000_000,
            ),
        )
        val accounts = listOf(root, childUsd)
        val activeRoot = CreditLimitCalculator.calculate(1, accounts, endDay)
        assertEquals(BigDecimal("1500000"), activeRoot.totalLimitMinor)
        assertEquals(500_000L, activeRoot.tempLimitDeltaMinor)
        assertEquals(endDay, activeRoot.tempLimitEndEpochDay)
        val activeChild = CreditLimitCalculator.calculate(2, accounts, endDay)
        assertEquals(BigDecimal("214285"), activeChild.totalLimitMinor)
        assertEquals(71_428L, activeChild.tempLimitDeltaMinor)
        assertEquals(endDay, activeChild.tempLimitEndEpochDay)
        val expiredRoot = CreditLimitCalculator.calculate(1, accounts, endDay + 1)
        assertEquals(BigDecimal("1000000"), expiredRoot.totalLimitMinor)
        assertEquals(0L, expiredRoot.tempLimitDeltaMinor)
        assertEquals(null, expiredRoot.tempLimitEndEpochDay)
        val expiredChild = CreditLimitCalculator.calculate(2, accounts, endDay + 1)
        assertEquals(BigDecimal("142857"), expiredChild.totalLimitMinor)
        assertEquals(0L, expiredChild.tempLimitDeltaMinor)
    }

    @Test fun temporaryLimitIgnoresWithoutTodayOrInvalidDelta() {
        val endDay = LocalDate.of(2026, 12, 31).toEpochDay()
        val root = CashAccount(
            1, cny, 0, 1, 1, "Root",
            creditProfile = CreditAccountProfile(
                1_000_000, 12, CreditDueRule.AfterStatementDays(20), null,
                tempLimitDeltaMinor = 500_000, tempLimitEndEpochDay = endDay,
            ),
        )
        assertEquals(BigDecimal("1000000"), CreditLimitCalculator.calculate(1, listOf(root)).totalLimitMinor)
        val zeroDelta = root.copy(creditProfile = root.creditProfile!!.copy(tempLimitDeltaMinor = 0))
        assertEquals(BigDecimal("1000000"), CreditLimitCalculator.calculate(1, listOf(zeroDelta), endDay).totalLimitMinor)
    }
}
