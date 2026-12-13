package dev.valnook.feature.investments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.EodhdConfirmDialog
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.QuoteResultDialog
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.eodhdFailureText
import dev.valnook.designsystem.eodhdResultText
import dev.valnook.designsystem.priceSourceLine
import dev.valnook.designsystem.providerName
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.designsystem.rememberClockFormatter
import dev.valnook.designsystem.shortDateText
import dev.valnook.domain.model.Instrument
import dev.valnook.domain.model.InstrumentPricePoint
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSyncStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** True for a close a service gave, not a price typed by hand or set from a trade. */
internal fun PriceSource.quoted(): Boolean = this == PriceSource.EODHD || this == PriceSource.FINNHUB

/** "Price data from …" under a chart or a list, when any of its prices came from a service. */
@Composable internal fun PriceSourceNote(sources: Collection<PriceSource>, modifier: Modifier = Modifier,
    align: TextAlign = TextAlign.Start) {
    val line = priceSourceLine(sources) ?: return
    Text(line, modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align)
}

/**
 * A linked instrument's price data: its codes, whether its daily update runs and how the last one went, and
 * "Update from EODHD" when it has an EODHD code.
 */
@Composable internal fun InstrumentQuoteCard(instrument: Instrument, status: QuoteSyncStatus, updating: Boolean,
    onEodhdUpdate: () -> Unit) {
    val link = instrument.quoteLink ?: return
    val own = status.instruments[instrument.id]
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    GlassCard(Modifier.padding(top = Space.md).testTag("instrument-quote")) {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.instrument_quote_title), style = MaterialTheme.typography.titleSmall)
            Text(listOfNotNull(link.finnhubSymbol?.let { providerName(QuoteProviderId.FINNHUB) + " " + it },
                link.eodhdSymbol?.let { providerName(QuoteProviderId.EODHD) + " " + it }).joinToString(" · "),
                Modifier.testTag("instrument-quote-codes"), style = MaterialTheme.typography.bodySmall, color = muted)
            val error = own?.lastError
            val (line, problem) = when {
                !link.autoUpdate -> stringResource(R.string.instrument_quote_manual) to false
                QuoteProviderId.FINNHUB !in status.savedKeys -> stringResource(R.string.instrument_quote_no_key) to true
                !status.autoEnabled -> stringResource(R.string.instrument_quote_auto_off) to true
                error != null -> stringResource(R.string.instrument_quote_failed, quoteErrorText(error)) to true
                else -> stringResource(R.string.instrument_quote_auto) to false
            }
            Text(line, Modifier.testTag("instrument-quote-status"), style = MaterialTheme.typography.bodySmall,
                color = if (problem) MaterialTheme.colorScheme.error else muted)
            if (link.autoUpdate) own?.lastCheckedAtMs?.let { at ->
                Text(stringResource(R.string.instrument_quote_checked, momentText(at)),
                    Modifier.testTag("instrument-quote-checked"), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            if (link.eodhdSymbol != null) {
                val hasKey = QuoteProviderId.EODHD in status.savedKeys
                SecondaryButton(stringResource(R.string.instrument_eodhd_update), onEodhdUpdate,
                    Modifier.fillMaxWidth().padding(top = 4.dp).testTag("instrument-eodhd-update"),
                    enabled = hasKey && !updating)
                if (!hasKey) Text(stringResource(R.string.instrument_eodhd_needs_key), style = MaterialTheme.typography.bodySmall,
                    color = muted)
            }
        }
    }
}

/** "06:05" today, "Dec 11 06:05" on another day, in this device's time. */
@Composable private fun momentText(atMs: Long): String {
    val zone = ZoneId.systemDefault()
    val moment = Instant.ofEpochMilli(atMs).atZone(zone)
    val time = moment.format(rememberClockFormatter())
    return if (moment.toLocalDate() == LocalDate.now(zone)) time
        else shortDateText(atMs, LocalConfiguration.current.locales[0], zone) + " " + time
}

/** The confirmation and the result of "Update from EODHD". [prices] are newest first. */
@Composable internal fun EodhdUpdateDialogs(vm: InstrumentDetailViewModel, prices: List<InstrumentPricePoint>) {
    val step by vm.eodhdUpdate.collectAsStateWithLifecycle()
    val title = stringResource(R.string.instrument_eodhd_update)
    when (val current = step) {
        is EodhdUpdateStep.Confirm -> {
            val latest = prices.firstOrNull { it.source.quoted() }
            val detail = if (latest == null) stringResource(R.string.instrument_eodhd_update_all)
                else stringResource(R.string.instrument_eodhd_update_after,
                    shortDateText(latest.atMs, LocalConfiguration.current.locales[0]))
            EodhdConfirmDialog(1, current.account, detail, vm::dismissEodhdUpdate, vm::confirmEodhdUpdate)
        }
        is EodhdUpdateStep.Done -> QuoteResultDialog(title, eodhdResultText(current.result), vm::dismissEodhdUpdate)
        is EodhdUpdateStep.Failed -> QuoteResultDialog(title, eodhdFailureText(current.error), vm::dismissEodhdUpdate)
        else -> Unit
    }
}
