package dev.valnook.feature.investments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.EodhdConfirmDialog
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.LocalLedgerZone
import dev.valnook.designsystem.deviceZone
import dev.valnook.designsystem.QuoteResultDialog
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.eodhdFailureText
import dev.valnook.designsystem.eodhdResultText
import dev.valnook.designsystem.priceSourceLine
import dev.valnook.designsystem.providerName
import dev.valnook.designsystem.providerOf
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.designsystem.rememberClockFormatter
import dev.valnook.designsystem.shortDateText
import dev.valnook.domain.model.Instrument
import dev.valnook.domain.model.InstrumentPricePoint
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSyncStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** True for a close a service gave, not a price typed by hand or set from a trade. */
internal fun PriceSource.quoted(): Boolean = this == PriceSource.EODHD || this == PriceSource.FINNHUB

/** "Price data from …" under a list of holdings, when any of their prices came from a service; see [priceSourceLine]. */
@Composable internal fun PriceSourceNote(sources: Collection<PriceSource>, keys: Set<QuoteProviderId>,
    modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    val line = priceSourceLine(sources, keys) ?: return
    Text(line, modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align)
}

/**
 * A linked instrument's price sources: its codes, whether its daily update runs and why not, the latest close and
 * the days missing. The clock beside the title gets every past close EODHD has, after confirming; [history] is where
 * that stands. [onSettings] opens the settings where keys, the switch and missing days are dealt with.
 */
@Composable internal fun InstrumentQuoteCard(instrument: Instrument, status: QuoteSyncStatus, latest: InstrumentPricePoint?,
    missingDays: Int, history: HistoryStep, onHistory: () -> Unit, onSettings: () -> Unit) {
    val link = instrument.quoteLink ?: return
    val own = status.instruments[instrument.id]
    val hasEodhdKey = QuoteProviderId.EODHD in status.savedKeys
    // Also while a request sent before this page was opened is still out.
    val fetching = history == HistoryStep.Running || instrument.id in status.fetching
    GlassCard(Modifier.padding(top = Space.md).testTag("instrument-quote")) {
        // The icon's touch area reaches into the card's inset, so the icon lines up with the text's edges.
        val hasHistory = link.eodhdSymbol != null
        Column(Modifier.fillMaxWidth().padding(Space.cardInset, if (hasHistory) Space.xs else Space.cardInset,
            Space.cardInset, Space.cardInset), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.instrument_quote_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall)
                if (hasHistory) {
                    val label = stringResource(R.string.instrument_history_action)
                    IconButton(onHistory, Modifier.offset(x = 14.dp).testTag("instrument-history")
                        .semantics { contentDescription = label },
                        enabled = hasEodhdKey && !fetching && history == HistoryStep.Idle) {
                        FaIcon(FaIcons.clockRotateLeft, null, Modifier.size(18.dp))
                    }
                }
            }
            Line(listOfNotNull(link.finnhubSymbol?.let { providerName(QuoteProviderId.FINNHUB) + " " + it },
                link.eodhdSymbol?.let { providerName(QuoteProviderId.EODHD) + " " + it }).joinToString(" · "),
                "instrument-quote-codes")
            val state = quoteState(instrument.id, link, status)
            Line(state.text, "instrument-quote-status", state.problem)
            providerOf(latest?.source ?: PriceSource.MANUAL)?.let { provider ->
                Line(stringResource(R.string.instrument_quote_last, shortDateText(latest?.atMs ?: 0L,
                    LocalConfiguration.current.locales[0], LocalLedgerZone.current), providerName(provider)), "instrument-quote-last")
            }
            own?.lastCheckedAtMs?.let { Line(stringResource(R.string.instrument_quote_checked, momentText(it)),
                "instrument-quote-checked") }
            if (state.running) Line(stringResource(R.string.instrument_quote_next,
                momentText(QuoteRules.nextCloseAt(System.currentTimeMillis()))), "instrument-quote-next")
            if (missingDays > 0) Line(pluralStringResource(R.plurals.instrument_quote_missing, missingDays, missingDays),
                "instrument-quote-missing")
            if (hasHistory && !hasEodhdKey) Line(stringResource(R.string.instrument_history_needs_key),
                "instrument-history-needs-key")
            if (fetching || history == HistoryStep.Checking) Text(stringResource(if (fetching) R.string.instrument_history_running
                else R.string.instrument_history_checking), Modifier.testTag("instrument-history-progress")
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary)
            if (state.inSettings || missingDays > 0) ValnookTextButton(stringResource(R.string.instrument_quote_settings),
                onSettings, Modifier.align(Alignment.End).testTag("instrument-quote-settings"))
        }
    }
}

/**
 * What the card says of the daily update. [problem] shows as an error; a switch the user turned off, the instrument's
 * or the settings' one for all, is none.
 * [running] when the next close will be fetched, [inSettings] when the settings are where it can be put right.
 */
private class QuoteState(val text: String, val problem: Boolean = false, val running: Boolean = false,
    val inSettings: Boolean = false)

@Composable private fun quoteState(id: Long, link: InstrumentQuoteLink, status: QuoteSyncStatus): QuoteState {
    val own = status.instruments[id]?.lastError
    val run = status.lastError
    val daily = link.autoUpdate && status.autoEnabled
    return when {
        !daily && own != null -> QuoteState(stringResource(R.string.instrument_quote_failed, quoteErrorText(own)),
            problem = true)
        !daily -> QuoteState(stringResource(if (link.eodhdSymbol != null) R.string.instrument_quote_manual
            else R.string.instrument_quote_manual_only))
        QuoteProviderId.FINNHUB !in status.savedKeys -> QuoteState(stringResource(R.string.instrument_quote_no_key),
            problem = true, inSettings = true)
        own != null -> QuoteState(stringResource(R.string.instrument_quote_failed, quoteErrorText(own)), problem = true,
            running = true)
        // The whole update stopped before or at this instrument, which has no error of its own.
        run != null -> QuoteState(stringResource(R.string.instrument_quote_run_failed, quoteErrorText(run)), problem = true,
            inSettings = true)
        else -> QuoteState(stringResource(R.string.instrument_quote_auto), running = true)
    }
}

@Composable private fun Line(text: String, tag: String, problem: Boolean = false) =
    Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.bodySmall,
        color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

/** "06:05" today, "Dec 11 06:05" on another day, in this device's time. */
@Composable private fun momentText(atMs: Long): String {
    val zone = deviceZone()
    val moment = Instant.ofEpochMilli(atMs).atZone(zone)
    val time = moment.format(rememberClockFormatter())
    return if (moment.toLocalDate() == LocalDate.now(zone)) time
        else shortDateText(atMs, LocalConfiguration.current.locales[0], zone) + " " + time
}

/** The confirmation before getting the past closes, and what came of it. */
@Composable internal fun HistoryDialogs(vm: InstrumentDetailViewModel, instrument: Instrument) {
    val step by vm.history.collectAsStateWithLifecycle()
    val title = stringResource(R.string.instrument_history_title)
    when (val current = step) {
        is HistoryStep.Confirm -> EodhdConfirmDialog(1, current.account, stringResource(R.string.instrument_history_detail,
            instrument.quoteLink?.eodhdSymbol.orEmpty()), vm::dismissHistory, vm::confirmHistory)
        is HistoryStep.Done -> QuoteResultDialog(title, eodhdResultText(current.result), vm::dismissHistory)
        is HistoryStep.Failed -> QuoteResultDialog(title, eodhdFailureText(current.error), vm::dismissHistory)
        HistoryStep.Idle, HistoryStep.Checking, HistoryStep.Running -> Unit
    }
}
