package dev.valnook.domain.model

import java.math.BigDecimal

enum class BalanceAccountType { SAVINGS, CREDIT }

const val MAX_CREDIT_DUE_OFFSET_DAYS = 365

sealed interface CreditDueRule {
    val value: Int

    data class AfterStatementDays(val days: Int) : CreditDueRule {
        override val value: Int get() = days
    }

    data class FixedDayOfMonth(val day: Int) : CreditDueRule {
        override val value: Int get() = day
    }
}

/**
 * [statementDayIncluded]: whether spending on the statement day itself goes on that day's statement (on) or on the
 * next one (off); banks differ. [limitRatioE8]: for a card sharing the limit of [limitSourceAccountId] in another
 * currency, how many units of the source card's currency one unit of this card's currency uses, times 1e8; null for a
 * card with its own limit or sharing in the same currency. The source may be in any main account. Only the ratio is
 * stored, so this card's limit follows the source's; see CreditLimitCalculator.
 */
data class CreditAccountProfile(
    val creditLimitMinor: Long?,
    val statementDay: Int,
    val dueRule: CreditDueRule,
    val limitSourceAccountId: Long?,
    val statementDayIncluded: Boolean = true,
    val limitRatioE8: Long? = null,
    val tempLimitDeltaMinor: Long? = null,
    val tempLimitEndEpochDay: Long? = null
)

/**
 * [limitRatioE8] as in CreditAccountProfile. Left null for a card that keeps the same source, the stored ratio stays,
 * so a caller that does not know about ratios cannot drop one.
 */
data class CreditAccountInput(
    val creditLimitMinor: Long?,
    val statementDay: Int,
    val dueRule: CreditDueRule,
    val limitSourceAccountId: Long?,
    val statementDayIncluded: Boolean = true,
    val limitRatioE8: Long? = null,
    val tempLimitDeltaMinor: Long? = null,
    val tempLimitEndEpochDay: Long? = null
)

/**
 * A card's share of its limit, all whole minor units of the card's own currency. [rootCurrency] is the currency the
 * shared limit is kept in; [ratioE8] is this card's ratio to it (null in the same currency); [conversions] are the
 * members in other currencies than the root, each currency and ratio once.
 */
data class CreditLimitSummary(
    val accountId: Long,
    val rootAccountId: Long,
    val memberAccountIds: List<Long>,
    val ownDebtMinor: BigDecimal,
    val ownOverpaymentMinor: BigDecimal,
    val totalLimitMinor: BigDecimal,
    val usedLimitMinor: BigDecimal,
    val availableLimitMinor: BigDecimal,
    val overLimitMinor: BigDecimal,
    val rootCurrency: Currency,
    val ratioE8: Long?,
    val conversions: List<CreditLimitConversion>,
    val tempLimitDeltaMinor: Long = 0L,
    val tempLimitEndEpochDay: Long? = null
) {
    /** How many other cards share this limit. */
    val sharedWithCount: Int get() = memberAccountIds.size - 1
}

/** A member in another currency than the root: one unit of [currency] uses [ratioE8] / 1e8 units of the root's. */
data class CreditLimitConversion(val currency: Currency, val ratioE8: Long)

/**
 * A billing cycle's bills on one credit sub-account, in its currency's minor units, each as a positive amount: what
 * left it ([spentMinor], expenses and transfers out with their fees), what came back as refunds or reimbursements, and
 * what else came in ([repaidMinor], transfers in and income). Balance edits made by hand are not bills and are left out.
 */
data class CreditCycleTotals(val spentMinor: Long, val refundedMinor: Long, val repaidMinor: Long) {
    /** Spending less refunds: what the cycle adds to the statement. */
    val netSpentMinor: Long get() = Math.subtractExact(spentMinor, refundedMinor)
}
