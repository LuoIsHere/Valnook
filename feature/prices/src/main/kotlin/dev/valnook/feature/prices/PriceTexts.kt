package dev.valnook.feature.prices

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.providerName
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncStatus

/** The settings entry's line: which keys are saved and whether daily updates are on. */
@Composable
fun priceSummaryText(status: QuoteSyncStatus): String {
    val names = QuoteProviderId.entries.filter { it in status.savedKeys }.map { providerName(it) }
        .joinToString(stringResource(R.string.prices_summary_separator))
    return when {
        names.isEmpty() -> stringResource(R.string.prices_summary_none)
        status.autoEnabled && QuoteProviderId.FINNHUB in status.savedKeys -> stringResource(R.string.prices_summary_auto, names)
        else -> names
    }
}
