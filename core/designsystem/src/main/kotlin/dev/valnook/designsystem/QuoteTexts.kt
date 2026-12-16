package dev.valnook.designsystem

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.valnook.core.designsystem.R
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncError
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * What went wrong with a price data action, in a sentence for the screen. Used-up EODHD calls name the hour they start
 * again on this device's clock, as the calls left elsewhere do.
 */
@Composable
fun quoteErrorText(error: QuoteSyncError): String = if (error == QuoteSyncError.QUOTA_EXCEEDED)
    stringResource(R.string.quote_error_quota, utcHourText(EODHD_RESET_UTC_HOUR))
else stringResource(when (error) {
    QuoteSyncError.NO_KEY -> R.string.quote_error_no_key
    QuoteSyncError.KEY_INVALID -> R.string.quote_error_key_invalid
    QuoteSyncError.QUOTA_EXCEEDED -> R.string.quote_error_quota
    QuoteSyncError.NOT_FOUND -> R.string.quote_error_not_found
    QuoteSyncError.NOT_COVERED -> R.string.quote_error_not_covered
    QuoteSyncError.RATE_LIMITED -> R.string.quote_error_rate_limited
    QuoteSyncError.NETWORK -> R.string.quote_error_network
    QuoteSyncError.TIMEOUT -> R.string.quote_error_timeout
    QuoteSyncError.SERVICE -> R.string.quote_error_service
    QuoteSyncError.PARSE -> R.string.quote_error_parse
    QuoteSyncError.STORAGE -> R.string.quote_error_storage
    QuoteSyncError.CURRENCY -> R.string.quote_error_currency
    QuoteSyncError.CHANGED -> R.string.quote_error_changed
})

/**
 * [hour]:00 UTC as this device's clock shows it today: 22:00 UTC, when a day's US close counts as final, is 06:00 in
 * Beijing; 00:00 UTC, when EODHD's daily calls start again, is 08:00.
 */
@Composable
fun utcHourText(hour: Int): String {
    val clock = rememberClockFormatter()
    return ZonedDateTime.of(LocalDate.now(ZoneOffset.UTC), LocalTime.of(hour, 0), ZoneOffset.UTC)
        .withZoneSameInstant(ZoneId.systemDefault()).format(clock)
}

/** The hour a day's US close counts as final, and the hour EODHD's daily calls start again, both UTC. */
const val CLOSE_FINAL_UTC_HOUR = 22
const val EODHD_RESET_UTC_HOUR = 0

/** The services' own names, the same in every language. */
fun providerName(provider: QuoteProviderId): String = when (provider) {
    QuoteProviderId.EODHD -> "EODHD"
    QuoteProviderId.FINNHUB -> "Finnhub"
}

/** The service a stored price came from, or null for one typed by hand or set from a trade. */
fun providerOf(source: PriceSource): QuoteProviderId? = when (source) {
    PriceSource.EODHD -> QuoteProviderId.EODHD
    PriceSource.FINNHUB -> QuoteProviderId.FINNHUB
    PriceSource.MANUAL, PriceSource.TRADE -> null
}

/**
 * "Price data from EODHD", "... from Finnhub" or "... from EODHD, Finnhub" for the services among [sources] and those
 * [keys] are saved for; null when no price came from a service, whatever keys there are. In English in every language,
 * as the services' terms name them.
 */
@Composable
fun priceSourceLine(sources: Collection<PriceSource>, keys: Set<QuoteProviderId> = emptySet()): String? {
    val used = sources.mapNotNullTo(mutableSetOf(), ::providerOf)
    if (used.isEmpty()) return null
    val eodhd = QuoteProviderId.EODHD in used || QuoteProviderId.EODHD in keys
    val finnhub = QuoteProviderId.FINNHUB in used || QuoteProviderId.FINNHUB in keys
    return when {
        eodhd && finnhub -> stringResource(R.string.quote_source_both)
        eodhd -> stringResource(R.string.quote_source_eodhd)
        finnhub -> stringResource(R.string.quote_source_finnhub)
        else -> null
    }
}

/**
 * The confirmation before spending EODHD calls: how many this takes and how many are left today, read from the account
 * just before (free). When the account could not be read the calls left are unknown, and the user may still go on.
 * [detail] says what will happen, such as typed prices being replaced.
 */
@Composable
fun EodhdConfirmDialog(calls: Int, account: QuoteAccount?, detail: String?, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val need = pluralStringResource(R.plurals.quote_eodhd_calls_needed, calls, calls)
    val today = if (account == null) stringResource(R.string.quote_eodhd_calls_unknown)
        else stringResource(R.string.quote_eodhd_calls_left, account.leftToday, utcHourText(EODHD_RESET_UTC_HOUR))
    // The extra calls are used once today's are gone and never come back, so they are not added to today's.
    val extra = account?.extraLeft?.takeIf { it > 0 }
    val left = if (extra == null) today
        else stringResource(R.string.quote_sentences, today, stringResource(R.string.quote_eodhd_calls_extra, extra))
    ValnookDialog(onCancel, modifier = Modifier.testTag("eodhd-confirm"),
        title = { Text(stringResource(R.string.quote_eodhd_confirm_title)) },
        text = {
            Text(listOfNotNull(detail, stringResource(R.string.quote_sentences, need, left)).joinToString("\n\n"),
                Modifier.testTag("eodhd-confirm-text"))
        },
        confirmButton = {
            ValnookTextButton(stringResource(R.string.quote_continue), onConfirm, Modifier.testTag("eodhd-confirm-ok"))
        },
        dismissButton = {
            ValnookTextButton(stringResource(R.string.cancel), onCancel, Modifier.testTag("eodhd-confirm-cancel"))
        })
}

/** What an EODHD fetch stored: how many closes over which days, and whether a free account left older days out. */
@Composable
fun eodhdResultText(result: QuoteFetchResult): String {
    val locale = LocalConfiguration.current.locales[0]
    val first = result.firstDay
    val last = result.lastDay
    val saved = if (result.stored == 0 || first == null || last == null) stringResource(R.string.quote_eodhd_nothing)
        else dayRangeTexts(first, last, locale).let { (from, to) ->
            pluralStringResource(R.plurals.quote_eodhd_saved, result.stored, result.stored, from, to)
        }
    return if (result.truncated) stringResource(R.string.quote_sentences, saved, stringResource(R.string.quote_eodhd_truncated))
        else saved
}

/** Why an EODHD action stored nothing. */
@Composable
fun eodhdFailureText(error: QuoteSyncError): String = stringResource(R.string.quote_eodhd_failed, quoteErrorText(error))

/** The outcome of an EODHD action, shown until the user closes it. */
@Composable
fun QuoteResultDialog(title: String, text: String, onDismiss: () -> Unit) {
    ValnookDialog(onDismiss, modifier = Modifier.testTag("quote-result"), title = { Text(title) },
        text = { Text(text, Modifier.testTag("quote-result-text")) },
        confirmButton = {
            ValnookTextButton(stringResource(R.string.confirm), onDismiss, Modifier.testTag("quote-result-ok"))
        })
}
