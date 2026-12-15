package dev.valnook.feature.prices

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.providerName
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncStatus

/** The settings entry's line: what keeps daily updates from running, or which keys are saved and whether they are on. */
@Composable
fun priceSummaryText(status: QuoteSyncStatus): String {
    val names = QuoteProviderId.entries.filter { it in status.savedKeys }.map { providerName(it) }
        .joinToString(stringResource(R.string.prices_summary_separator))
    return when {
        status.autoEnabled && QuoteProviderId.FINNHUB !in status.savedKeys -> stringResource(R.string.prices_summary_no_key)
        status.autoEnabled && status.lastError == QuoteSyncError.KEY_INVALID ->
            stringResource(R.string.prices_summary_key_refused)
        status.autoEnabled && status.lastError != null -> stringResource(R.string.prices_summary_failed)
        names.isEmpty() -> stringResource(R.string.prices_summary_none)
        status.autoEnabled -> stringResource(R.string.prices_summary_auto, names)
        else -> names
    }
}
