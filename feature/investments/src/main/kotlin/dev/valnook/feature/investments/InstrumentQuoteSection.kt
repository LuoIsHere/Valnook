package dev.valnook.feature.investments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.EodhdConfirmDialog
import dev.valnook.designsystem.FilledField
import dev.valnook.designsystem.FormDivider
import dev.valnook.designsystem.FormSection
import dev.valnook.designsystem.LocalTagPalette
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.providerName
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.designsystem.shortDayText
import dev.valnook.domain.model.Currency
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSearchResult
import java.math.BigDecimal

/**
 * The instrument editor's price data section: the switch that links it, the search, the chosen result checked
 * against what is recorded, and the two options. Nothing is linked until the instrument is saved.
 */
@Composable internal fun InstrumentQuoteSection(editor: InstrumentQuoteEditor, q: QuoteEditState, currency: Currency,
    priceInput: String, editable: Boolean) {
    val keys = q.status.savedKeys
    FormSection(stringResource(R.string.instrument_quote_title)) {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SwitchRow(stringResource(R.string.instrument_quote_link), q.on, editor::setOn,
                Modifier.testTag("instrument-quote-on"),
                summary = stringResource(if (keys.isEmpty()) R.string.instrument_quote_link_needs_key
                    else R.string.instrument_quote_link_summary),
                enabled = editable && (keys.isNotEmpty() || q.on), contentPadding = PaddingValues(vertical = 4.dp))
            if (!q.on && q.original != null) Note(stringResource(R.string.instrument_quote_unlink), "instrument-quote-unlink")
            if (!q.on) return@Column
            val candidate = q.candidate
            when {
                candidate != null -> CandidateCard(editor, q, candidate, currency, priceInput, editable)
                q.original != null && !q.picking -> {
                    val link = q.original
                    Text(listOfNotNull(link.finnhubSymbol?.let { providerName(QuoteProviderId.FINNHUB) + " " + it },
                        link.eodhdSymbol?.let { providerName(QuoteProviderId.EODHD) + " " + it }).joinToString(" · "),
                        Modifier.testTag("instrument-quote-linked"), style = MaterialTheme.typography.bodyMedium)
                    ValnookTextButton(stringResource(R.string.instrument_quote_change), editor::searchAgain,
                        Modifier.testTag("instrument-quote-change"), enabled = editable)
                }
                else -> Search(editor, q, editable)
            }
            if (q.link != null) Options(editor, q, editable)
        }
    }
    when (val ask = q.ask) {
        is QuoteEodhdAsk.Search -> EodhdConfirmDialog(1, ask.account,
            stringResource(R.string.instrument_quote_search_detail, ask.query), editor::dismissAsk, editor::confirmAsk)
        else -> Unit
    }
}

@Composable private fun Search(editor: InstrumentQuoteEditor, q: QuoteEditState, editable: Boolean) {
    val keys = q.status.savedKeys
    FilledField(stringResource(R.string.instrument_quote_code), q.query, editor::setQuery,
        Modifier.testTag("instrument-quote-code"), enabled = editable && !q.searching)
    SecondaryButton(stringResource(R.string.instrument_quote_search), editor::search,
        Modifier.fillMaxWidth().testTag("instrument-quote-search"),
        enabled = editable && !q.searching && q.ask == null && q.query.isNotBlank())
    // Finnhub searched first, for free; other markets cost an EODHD call.
    if (QuoteProviderId.FINNHUB in keys && QuoteProviderId.EODHD in keys)
        ValnookTextButton(stringResource(R.string.instrument_quote_search_eodhd), editor::askSearchEodhd,
            Modifier.testTag("instrument-quote-search-eodhd"), enabled = editable && !q.searching && q.ask == null &&
                q.query.isNotBlank())
    when {
        q.searching -> Note(stringResource(R.string.instrument_quote_searching), "instrument-quote-searching")
        q.searchError != null -> Note(stringResource(R.string.instrument_quote_search_failed, quoteErrorText(q.searchError)),
            "instrument-quote-search-error", error = true)
        q.results?.isEmpty() == true -> Note(stringResource(R.string.instrument_quote_none), "instrument-quote-none")
    }
    q.results?.forEachIndexed { index, result -> ResultRow(result, index, editable) { editor.choose(result) } }
}

/** One match: the name over its code, type, exchange and currency. */
@Composable private fun ResultRow(result: QuoteSearchResult, index: Int, editable: Boolean, onChoose: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable(enabled = editable, role = Role.Button, onClick = onChoose)
        .testTag("instrument-quote-result-$index").padding(horizontal = 4.dp, vertical = 8.dp)) {
        Text(result.name, style = MaterialTheme.typography.bodyMedium)
        Text(listOf(result.code, result.type, result.exchange, result.currency.orEmpty()).filter { it.isNotBlank() }
            .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The chosen result against what is recorded: another currency stops the link; a far price only warns. */
@Composable private fun CandidateCard(editor: InstrumentQuoteEditor, q: QuoteEditState, candidate: QuoteCandidate,
    currency: Currency, priceInput: String, editable: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().testTag("instrument-quote-candidate"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(candidate.name, style = MaterialTheme.typography.bodyLarge)
        Text(listOf(candidate.code, candidate.exchange, candidate.currency.orEmpty()).filter { it.isNotBlank() }
            .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = muted)
        val close = candidate.close
        when {
            q.loadingClose -> Note(stringResource(R.string.instrument_quote_close_loading), "instrument-quote-close")
            q.closeError != null -> Note(stringResource(R.string.instrument_quote_close_failed, quoteErrorText(q.closeError)),
                "instrument-quote-close", error = true)
            close != null -> Note(stringResource(R.string.trade_last_close, priceText(close.priceE5),
                shortDayText(close.epochDay, locale)), "instrument-quote-close")
        }
        if (priceInput.isNotBlank()) Note(stringResource(R.string.instrument_quote_your_price, priceInput + " " + currency.code),
            "instrument-quote-your-price")
        q.currencyMismatch(currency)?.let { other ->
            Note(stringResource(R.string.instrument_quote_currency_mismatch, currency.code, other),
                "instrument-quote-currency-mismatch", error = true)
        }
        if (close != null && farFrom(close.priceE5, priceInput)) Warning(stringResource(R.string.instrument_quote_price_far),
            "instrument-quote-price-far")
        ValnookTextButton(stringResource(R.string.instrument_quote_change), editor::searchAgain,
            Modifier.testTag("instrument-quote-change"), enabled = editable)
    }
}

/** Daily updates and the history, each saying what it needs and what it replaces. */
@Composable private fun Options(editor: InstrumentQuoteEditor, q: QuoteEditState, editable: Boolean) {
    val keys = q.status.savedKeys
    FormDivider(inset = 0.dp)
    val finnhubCode = q.candidate?.finnhubSymbol ?: q.original?.finnhubSymbol.takeIf { q.candidate == null }
    // On without a key or a covered code: it can always be turned off, which unlocks the price.
    SwitchRow(stringResource(R.string.instrument_quote_auto_option), q.auto, editor::setAuto,
        Modifier.testTag("instrument-quote-auto"), summary = stringResource(when {
            finnhubCode == null || q.candidate?.dailyUpdates == false -> R.string.instrument_quote_auto_not_us
            QuoteProviderId.FINNHUB !in keys && q.auto -> R.string.instrument_quote_auto_paused
            QuoteProviderId.FINNHUB !in keys -> R.string.instrument_quote_auto_needs_key
            else -> R.string.instrument_quote_auto_option_summary
        }), enabled = editable && (q.autoAllowed || q.auto), contentPadding = PaddingValues(vertical = 4.dp))
    if (q.auto && q.autoAllowed && !q.status.autoEnabled)
        Warning(stringResource(R.string.instrument_quote_auto_all_off), "instrument-quote-auto-all-off")
    if (q.autoTurningOn) {
        Warning(stringResource(R.string.instrument_quote_overwrite), "instrument-quote-overwrite")
        if (q.typedPrices) Note(stringResource(R.string.instrument_quote_overwrite_typed), "instrument-quote-overwrite-typed")
    }
    SwitchRow(stringResource(R.string.instrument_quote_history_option), q.history && q.historyAllowed, editor::setHistory,
        Modifier.testTag("instrument-quote-history"), summary = stringResource(if (q.historyAllowed)
            R.string.instrument_quote_history_summary else R.string.instrument_eodhd_needs_key),
        enabled = editable && q.historyAllowed, contentPadding = PaddingValues(vertical = 4.dp))
}

/** Whether a close is more than half away from the typed price; nothing to compare when no price is typed. */
private fun farFrom(closeE5: Long, priceInput: String): Boolean {
    val typed = runCatching { DecimalRules.parse_units(priceInput.trim(), 5) }.getOrNull() ?: return false
    if (typed <= 0) return false
    return BigDecimal.valueOf(closeE5 - typed).abs().multiply(BigDecimal(2)) > BigDecimal.valueOf(typed)
}

@Composable private fun Note(text: String, tag: String, error: Boolean = false) {
    Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun Warning(text: String, tag: String) {
    val colors = LocalTagPalette.current.attention
    Text(text, Modifier.fillMaxWidth().background(colors.container, RoundedCornerShape(10.dp)).padding(10.dp).testTag(tag),
        style = MaterialTheme.typography.bodySmall, color = colors.content)
}
