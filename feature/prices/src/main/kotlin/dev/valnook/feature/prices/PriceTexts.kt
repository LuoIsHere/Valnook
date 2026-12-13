package dev.valnook.feature.prices

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.rememberClockFormatter
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncStatus
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** What went wrong, in a sentence for the screen. */
@Composable
fun quoteErrorText(error: QuoteSyncError): String = stringResource(when (error) {
    QuoteSyncError.NO_KEY -> R.string.prices_error_no_key
    QuoteSyncError.KEY_INVALID -> R.string.prices_error_key_invalid
    QuoteSyncError.QUOTA_EXCEEDED -> R.string.prices_error_quota
    QuoteSyncError.NOT_FOUND -> R.string.prices_error_not_found
    QuoteSyncError.NOT_COVERED -> R.string.prices_error_not_covered
    QuoteSyncError.RATE_LIMITED -> R.string.prices_error_rate_limited
    QuoteSyncError.NETWORK -> R.string.prices_error_network
    QuoteSyncError.TIMEOUT -> R.string.prices_error_timeout
    QuoteSyncError.SERVICE -> R.string.prices_error_service
    QuoteSyncError.PARSE -> R.string.prices_error_parse
    QuoteSyncError.STORAGE -> R.string.prices_error_storage
    QuoteSyncError.CHANGED -> R.string.prices_error_changed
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

/** The settings entry's line: which keys are saved and whether daily updates are on. */
@Composable
fun priceSummaryText(status: QuoteSyncStatus): String {
    val names = QuoteProviderId.entries.filter { it in status.savedKeys }.map { providerName(it) }
    return when {
        names.isEmpty() -> stringResource(R.string.prices_summary_none)
        status.autoEnabled && QuoteProviderId.FINNHUB in status.savedKeys ->
            stringResource(R.string.prices_summary_auto, names.joinToString(", "))
        else -> names.joinToString(", ")
    }
}

/** The services' own names, the same in every language. */
fun providerName(provider: QuoteProviderId): String = when (provider) {
    QuoteProviderId.EODHD -> "EODHD"
    QuoteProviderId.FINNHUB -> "Finnhub"
}

/**
 * "Price data from EODHD", "… from Finnhub" or "… from EODHD, Finnhub" for the services among [sources]; null when
 * none came from a service. In English in every language, as the services' terms name them.
 */
@Composable
fun priceSourceLine(sources: Collection<PriceSource>): String? {
    val eodhd = PriceSource.EODHD in sources
    val finnhub = PriceSource.FINNHUB in sources
    return when {
        eodhd && finnhub -> stringResource(R.string.prices_source_both)
        eodhd -> stringResource(R.string.prices_source_eodhd)
        finnhub -> stringResource(R.string.prices_source_finnhub)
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
    val need = pluralStringResource(R.plurals.prices_eodhd_calls_needed, calls, calls)
    val left = if (account == null) stringResource(R.string.prices_eodhd_calls_unknown)
        else stringResource(R.string.prices_eodhd_calls_left, account.remaining, utcHourText(EODHD_RESET_UTC_HOUR))
    ValnookDialog(onCancel, modifier = Modifier.testTag("eodhd-confirm"),
        title = { Text(stringResource(R.string.prices_eodhd_confirm_title)) },
        text = {
            Text(listOfNotNull(detail, "$need $left").joinToString("\n\n"), Modifier.testTag("eodhd-confirm-text"))
        },
        confirmButton = {
            ValnookTextButton(stringResource(R.string.prices_continue), onConfirm, Modifier.testTag("eodhd-confirm-ok"))
        },
        dismissButton = {
            ValnookTextButton(stringResource(R.string.prices_cancel), onCancel, Modifier.testTag("eodhd-confirm-cancel"))
        })
}
