package dev.valnook.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.valnook.core.designsystem.R
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.CreditLimitSummary
import dev.valnook.domain.model.Currency
import dev.valnook.domain.money.DecimalRules
import java.time.LocalDate
import java.time.format.TextStyle

/** "1 USD uses 7.1 CNY of limit": a card's fixed ratio to the card whose limit it shares in another currency. */
@Composable fun creditLimitRatioText(currency: Currency, ratioE8: Long, sourceCurrency: Currency): String =
    stringResource(R.string.credit_limit_ratio_value, currency.code, CreditLimitRatio.format(ratioE8), sourceCurrency.code)

/** "Shared with 2 cards" for a card whose limit others share; null when none do or the card shares another's. */
@Composable fun creditLimitSharedText(summary: CreditLimitSummary): String? =
    if (summary.accountId != summary.rootAccountId || summary.sharedWithCount <= 0) null
    else pluralStringResource(R.plurals.credit_limit_shared_with, summary.sharedWithCount, summary.sharedWithCount)

/** "Incl. +500.00 temp limit until Dec 31" when a temporary limit is active on [todayEpochDay]; null otherwise. */
@Composable fun creditTempLimitText(
    summary: CreditLimitSummary,
    currency: Currency,
    todayEpochDay: Long,
): String? {
    val endDay = summary.tempLimitEndEpochDay ?: return null
    if (summary.tempLimitDeltaMinor <= 0L) return null
    val locale = LocalConfiguration.current.locales[0]
    val endDate = LocalDate.ofEpochDay(endDay)
    val today = LocalDate.ofEpochDay(todayEpochDay)
    val delta = DecimalRules.format_display(summary.tempLimitDeltaMinor, currency.fraction_digits)
    val dateText = if (locale.language == "zh") {
        if (endDate.year == today.year) "${endDate.monthValue}月${endDate.dayOfMonth}日"
        else "${endDate.year}年${endDate.monthValue}月${endDate.dayOfMonth}日"
    } else {
        val month = endDate.month.getDisplayName(TextStyle.SHORT, locale)
        if (endDate.year == today.year) "$month ${endDate.dayOfMonth}"
        else "$month ${endDate.dayOfMonth}, ${endDate.year}"
    }
    return stringResource(R.string.credit_temp_limit_active, delta, dateText)
}

/**
 * How the used limit of a card in the shared limit's own currency counts cards in other currencies, e.g. "Used
 * includes USD cards at 1:7"; null when there are none, or for a card in another currency, which shows its ratio.
 */
@Composable fun creditLimitConversionNote(summary: CreditLimitSummary): String? {
    if (summary.ratioE8 != null || summary.conversions.isEmpty()) return null
    val parts = summary.conversions.map {
        stringResource(R.string.credit_limit_conversion_part, it.currency.code, CreditLimitRatio.format(it.ratioE8))
    }
    return stringResource(R.string.credit_limit_conversion_note,
        parts.joinToString(stringResource(R.string.credit_limit_conversion_separator)))
}
