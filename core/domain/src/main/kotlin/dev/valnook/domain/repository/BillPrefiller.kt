package dev.valnook.domain.repository

import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillRateSource
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * A new bill filled in outside the bill page (an AI draft, something shared). [currencyCode] is what was paid in. A
 * transfer without [cashAccountId] comes from outside and one without [toCashAccountId] goes outside; without either
 * it waits for an account.
 */
data class BillPrefillFields(
    val type: BillType,
    val amountMinor: Long?,
    val currencyCode: String?,
    val occurredAt: LocalDateTime,
    val discountMinor: Long = 0,
    val cashAccountId: Long? = null,
    val toCashAccountId: Long? = null,
    val categoryId: Long? = null,
    val subCategoryId: Long? = null,
    val note: String = "",
    val counterparty: String = "",
    val reimbursable: Boolean = false,
    val images: List<BillImage> = emptyList(),
    /** A transfer between currencies said by what arrived, in the receiving account's currency. */
    val toAmountMinor: Long? = null,
    /**
     * Between currencies, a rate given for this bill: 1 paid (or leaving) unit in the account's (arriving) currency.
     */
    val rate: BigDecimal? = null,
    /** Between currencies, what the account was actually charged or credited, in its currency (expense and income). */
    val accountAmountMinor: Long? = null,
    val tagIds: List<Long> = emptyList(),
)

/**
 * The figures the bill page shows for prefilled fields. [convertedMinor] is what the own account moves (expense and
 * income) or what arrives (transfer); [missingRate] when the currencies differ and no rate is known.
 */
data class BillPrefillFigures(
    val currency: Currency?,
    val accountCurrency: Currency?,
    val toCurrency: Currency?,
    val amountMinor: Long?,
    val discountMinor: Long,
    val convertedMinor: Long?,
    val rate: BigDecimal?,
    val rateSource: BillRateSource?,
    val crossCurrency: Boolean,
    val missingRate: Boolean,
)

/**
 * The bill page's own handling of prefilled fields, so another feature can fill a bill in, show it, or save it exactly
 * as that page would, without depending on the page itself. [accounts] are the bill account picker's choices.
 */
interface BillPrefiller {
    /** The bill page's navigation argument that opens it with [fields] filled in. */
    fun encode(fields: BillPrefillFields, accounts: List<BillAccountChoice>, baseCurrency: String?): String

    /**
     * What the page shows for [fields]. A transfer between currencies given only one side gets the other at the
     * suggested rate; [dayRates] are that day's stored rates (1 base = value).
     */
    fun figures(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings, fx: FxContext,
        dayRates: Map<String, BigDecimal>): BillPrefillFigures

    /**
     * The bill [fields] save as, worked out as the page saves it; null when the page would not save it yet (no amount,
     * no category, no rate between currencies...), so it has to be opened there instead.
     */
    fun draft(fields: BillPrefillFields, accounts: List<BillAccountChoice>, settings: AppSettings, fx: FxContext,
        dayRates: Map<String, BigDecimal>, zone: ZoneId): BillDraft?
}
