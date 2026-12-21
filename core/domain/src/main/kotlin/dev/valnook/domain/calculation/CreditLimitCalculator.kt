package dev.valnook.domain.calculation

import dev.valnook.domain.model.CashAccount
import dev.valnook.domain.model.CreditLimitConversion
import dev.valnook.domain.model.CreditLimitSummary
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * One credit card as the shared-limit calculation reads it. [limitMinor] is its own limit, null when it shares the
 * limit of [sourceId]; [ratioE8] is how many units of the source's currency one unit of this card's currency uses,
 * times 1e8, null for a card with its own limit or sharing in the same currency.
 */
data class CreditLimitCard(
    val id: Long,
    val currency: Currency,
    val balanceMinor: Long,
    val limitMinor: Long?,
    val sourceId: Long?,
    val ratioE8: Long? = null,
    val tempLimitDeltaMinor: Long? = null,
    val tempLimitEndEpochDay: Long? = null
)

/**
 * The one place a credit limit is worked out, for every screen, the bill account picker, the web admin and exports.
 *
 * A shared limit is a root card with its own limit and the cards that point to it, in any main account. All of it is
 * worked out in the root's currency: every member's debt uses the limit up and every member's overpayment adds to it,
 * each times its ratio (1 in the same currency). Only then is the result taken into the card's own currency, through
 * its ratio and at its currency's fraction digits. Used is rounded up and limit and available down, so no card ever
 * shows more credit than there is. No exchange rate is involved: the ratio is a fixed number the user set.
 */
object CreditLimitCalculator {
    fun calculate(accountId: Long, accounts: List<CashAccount>, todayEpochDay: Long? = null): CreditLimitSummary {
        val account = accounts.firstOrNull { it.id == accountId } ?: throw DomainException(ErrorCode.NOT_FOUND)
        if (account.creditProfile == null) throw DomainException(ErrorCode.INVALID_ACCOUNT_TYPE)
        return calculateCards(accountId, accounts.mapNotNull { it.limitCard() }, todayEpochDay)
    }

    fun calculateCards(accountId: Long, cards: List<CreditLimitCard>, todayEpochDay: Long? = null): CreditLimitSummary {
        val card = cards.firstOrNull { it.id == accountId } ?: throw DomainException(ErrorCode.NOT_FOUND)
        val rootId = card.sourceId ?: card.id
        val root = cards.firstOrNull { it.id == rootId } ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
        if (root.sourceId != null) throw DomainException(ErrorCode.CREDIT_SOURCE_CHAIN)
        if (root.ratioE8 != null) throw DomainException(ErrorCode.CREDIT_SOURCE_CURRENCY)
        val baseLimit = root.limitMinor?.takeIf { it >= 0 } ?: throw DomainException(ErrorCode.INVALID_CREDIT_LIMIT)
        val activeTempDelta = activeTempDeltaMinor(root, todayEpochDay)
        val limit = try {
            Math.addExact(baseLimit, activeTempDelta)
        } catch (_: ArithmeticException) {
            throw DomainException(ErrorCode.OVERFLOW)
        }
        val activeTempEnd = root.tempLimitEndEpochDay.takeIf { activeTempDelta > 0L }
        val members = cards.filter { it.id == rootId || it.sourceId == rootId }
        var used = BigDecimal.ZERO
        var overpaid = BigDecimal.ZERO
        members.forEach { member ->
            CreditLimitRatio.check(root.currency, member.currency, member.ratioE8.takeIf { member.id != rootId })
            used += CreditLimitRatio.toSource(debt(member.balanceMinor), member.currency, root.currency, member.ratioE8)
            overpaid += CreditLimitRatio.toSource(overpayment(member.balanceMinor), member.currency, root.currency,
                member.ratioE8)
        }
        fun amount(value: Long) = BigDecimal.valueOf(value)
        // Money overpaid onto any card of the group can be spent like limit, so it adds to what is available.
        val available = amount(limit) - used + overpaid
        fun shown(value: BigDecimal, mode: RoundingMode) =
            CreditLimitRatio.fromSource(value, root.currency, card.currency, card.ratioE8, mode)
        val availableShown = shown(available, RoundingMode.FLOOR)
        val tempShown = if (activeTempDelta > 0L) shown(amount(activeTempDelta), RoundingMode.FLOOR).longValueExact() else 0L
        val conversions = members.filter { it.ratioE8 != null }
            .map { CreditLimitConversion(it.currency, requireNotNull(it.ratioE8)) }.distinct()
            .sortedWith(compareBy({ it.currency.code }, { it.ratioE8 }))
        return CreditLimitSummary(card.id, rootId, members.map { it.id }, debt(card.balanceMinor),
            overpayment(card.balanceMinor), shown(amount(limit), RoundingMode.FLOOR),
            shown(used, RoundingMode.CEILING), availableShown, availableShown.negate().max(BigDecimal.ZERO),
            root.currency, card.ratioE8, conversions, tempShown, activeTempEnd.takeIf { tempShown > 0L })
    }

    private fun activeTempDeltaMinor(root: CreditLimitCard, todayEpochDay: Long?): Long {
        if (todayEpochDay == null) return 0L
        val delta = root.tempLimitDeltaMinor ?: return 0L
        val endDay = root.tempLimitEndEpochDay ?: return 0L
        return if (delta > 0L && todayEpochDay <= endDay) delta else 0L
    }

    private fun debt(balanceMinor: Long): BigDecimal = BigDecimal.valueOf(balanceMinor)
        .negate().max(BigDecimal.ZERO)

    private fun overpayment(balanceMinor: Long): BigDecimal = BigDecimal.valueOf(balanceMinor).max(BigDecimal.ZERO)
}

/** A credit sub-account as the limit calculation reads it; null for savings. */
fun CashAccount.limitCard(): CreditLimitCard? = creditProfile?.let {
    CreditLimitCard(id, currency, balance_minor, it.creditLimitMinor, it.limitSourceAccountId, it.limitRatioE8,
        it.tempLimitDeltaMinor, it.tempLimitEndEpochDay)
}

/**
 * The fixed ratio between a card and the card whose limit it shares in another currency: how many units of the
 * source's currency one unit of the card's currency uses, stored times 1e8 like exchange rates.
 */
object CreditLimitRatio {
    private const val SCALE = 8

    /** Same currency takes no ratio; another currency needs one above zero. */
    fun check(sourceCurrency: Currency, currency: Currency, ratioE8: Long?) {
        val valid = if (sourceCurrency.code == currency.code) ratioE8 == null else ratioE8 != null && ratioE8 > 0
        if (!valid) throw DomainException(ErrorCode.CREDIT_SOURCE_CURRENCY)
    }

    /** [minor] of [currency] in minor units of [sourceCurrency], exact; [ratioE8] is null in the same currency. */
    fun toSource(minor: BigDecimal, currency: Currency, sourceCurrency: Currency, ratioE8: Long?): BigDecimal =
        if (ratioE8 == null) minor
        else minor.multiply(BigDecimal.valueOf(ratioE8, SCALE))
            .movePointRight(sourceCurrency.fraction_digits - currency.fraction_digits)

    /** [sourceMinor] of [sourceCurrency] in whole minor units of [currency], rounded with [mode]. */
    fun fromSource(sourceMinor: BigDecimal, sourceCurrency: Currency, currency: Currency, ratioE8: Long?,
        mode: RoundingMode): BigDecimal =
        if (ratioE8 == null) sourceMinor.setScale(0, mode)
        else sourceMinor.movePointRight(currency.fraction_digits - sourceCurrency.fraction_digits)
            .divide(BigDecimal.valueOf(ratioE8, SCALE), 0, mode)

    /** This card's limit from the source's, rounded down; what the card keeps when its source goes away. */
    fun limitFor(sourceLimitMinor: Long, sourceCurrency: Currency, currency: Currency, ratioE8: Long?): Long = try {
        fromSource(BigDecimal.valueOf(sourceLimitMinor), sourceCurrency, currency, ratioE8, RoundingMode.FLOOR)
            .longValueExact()
    } catch (_: ArithmeticException) {
        throw DomainException(ErrorCode.OVERFLOW)
    }

    /**
     * The ratio under which a source limit of [sourceLimitMinor] gives this card a limit of [limitMinor] through
     * [limitFor]. Rounded down to eight decimals it does whenever any ratio of eight decimals can; otherwise it is
     * rounded up, so the card shows a little less than [limitMinor], never more. Both limits must be above zero.
     */
    fun fromLimits(sourceLimitMinor: Long, sourceCurrency: Currency, limitMinor: Long, currency: Currency): Long {
        if (sourceLimitMinor <= 0 || limitMinor <= 0) throw DomainException(ErrorCode.CREDIT_SOURCE_CURRENCY)
        val exact = BigDecimal.valueOf(sourceLimitMinor).movePointLeft(sourceCurrency.fraction_digits)
            .divide(BigDecimal.valueOf(limitMinor).movePointLeft(currency.fraction_digits), MathContext.DECIMAL128)
        fun e8(mode: RoundingMode) = try {
            exact.setScale(SCALE, mode).unscaledValue().longValueExact()
        } catch (_: ArithmeticException) {
            throw DomainException(ErrorCode.OVERFLOW)
        }
        val down = e8(RoundingMode.FLOOR)
        return if (down > 0 && limitFor(sourceLimitMinor, sourceCurrency, currency, down) == limitMinor) down
            else e8(RoundingMode.CEILING)
    }

    /** "7.1" for 710000000: the ratio as typed, without trailing zeros. */
    fun format(ratioE8: Long): String = BigDecimal.valueOf(ratioE8, SCALE).stripTrailingZeros().toPlainString()
}
