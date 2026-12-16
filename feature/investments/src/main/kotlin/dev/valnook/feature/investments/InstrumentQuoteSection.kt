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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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

/** What the form holds that a chosen code is checked against. */
internal data class InstrumentQuoteForm(val currency: Currency, val currencyEditable: Boolean, val priceInput: String)

/**
 * The instrument editor's price sources section: the switch that links it, the search, the chosen result checked
 * against what is recorded, and the daily update. Nothing is linked until the instrument is saved.
 */
@Composable internal fun InstrumentQuoteSection(editor: InstrumentQuoteEditor, q: QuoteEditState, form: InstrumentQuoteForm,
    editable: Boolean) {
    val keys = q.status.savedKeys
    FormSection(stringResource(R.string.instrument_quote_title)) {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Turned off by mistake, a link can be turned on again even without a key.
            SwitchRow(stringResource(R.string.instrument_quote_link), q.on, editor::setOn,
                Modifier.testTag("instrument-quote-on"),
                summary = stringResource(if (keys.isEmpty()) R.string.instrument_quote_link_needs_key
                    else R.string.instrument_quote_link_summary),
                enabled = editable && (keys.isNotEmpty() || q.on || q.original != null),
                contentPadding = PaddingValues(vertical = 4.dp))
            if (!q.on && q.original != null) Note(stringResource(R.string.instrument_quote_unlink), "instrument-quote-unlink")
            if (!q.on) return@Column
            val original = q.original
            val candidate = q.candidate
            if (original != null) {
                val codes = listOfNotNull(original.finnhubSymbol?.let { providerName(QuoteProviderId.FINNHUB) + " " + it },
                    original.eodhdSymbol?.let { providerName(QuoteProviderId.EODHD) + " " + it }).joinToString(" · ")
                val changing = q.picking || candidate != null
                Text(if (changing) stringResource(R.string.instrument_quote_current, codes) else codes,
                    Modifier.testTag("instrument-quote-linked"), style = MaterialTheme.typography.bodyMedium)
                if (changing) ValnookTextButton(stringResource(R.string.instrument_quote_keep), editor::keepCurrent,
                    Modifier.testTag("instrument-quote-keep"), enabled = editable)
                else ValnookTextButton(stringResource(R.string.instrument_quote_replace), editor::searchAgain,
                    Modifier.testTag("instrument-quote-change"), enabled = editable && keys.isNotEmpty())
            }
            if (candidate != null) CandidateCard(editor, q, candidate, form, editable)
            else if (original == null || q.picking) Search(editor, q, editable)
            if (q.link != null) Options(editor, q, editable)
        }
    }
    (q.ask as? QuoteEodhdAsk.Search)?.let { ask ->
        EodhdConfirmDialog(1, ask.account, stringResource(R.string.instrument_quote_search_detail, ask.query),
            editor::dismissAsk, editor::confirmAsk)
    }
}

/** The code or name to look for, and a button per service with a key: Finnhub's is free, EODHD's costs a call. */
@Composable private fun Search(editor: InstrumentQuoteEditor, q: QuoteEditState, editable: Boolean) {
    val keys = q.status.savedKeys
    val ready = editable && !q.searching && q.ask == null && q.query.isNotBlank()
    FilledField(stringResource(R.string.instrument_quote_code), q.query, editor::setQuery,
        Modifier.testTag("instrument-quote-code"), enabled = editable && !q.searching)
    if (QuoteProviderId.FINNHUB in keys) SecondaryButton(stringResource(R.string.instrument_quote_search_finnhub),
        editor::searchFinnhub, Modifier.fillMaxWidth().testTag("instrument-quote-search-finnhub"), enabled = ready)
    if (QuoteProviderId.EODHD in keys) SecondaryButton(stringResource(R.string.instrument_quote_search_eodhd),
        editor::askSearchEodhd, Modifier.fillMaxWidth().testTag("instrument-quote-search-eodhd"), enabled = ready)
    when {
        q.ask == QuoteEodhdAsk.Checking -> Note(stringResource(R.string.instrument_history_checking), "instrument-quote-checking",
            live = true)
        q.searching -> Note(stringResource(R.string.instrument_quote_searching), "instrument-quote-searching", live = true)
        q.searchError != null -> Note(stringResource(R.string.instrument_quote_search_failed, quoteErrorText(q.searchError)),
            "instrument-quote-search-error", error = true, live = true)
        q.results?.isEmpty() == true -> Note(stringResource(when {
            q.searched == QuoteProviderId.EODHD -> R.string.instrument_quote_none_eodhd
            QuoteProviderId.EODHD in keys -> R.string.instrument_quote_none_finnhub
            else -> R.string.instrument_quote_none_finnhub_only
        }), "instrument-quote-none", live = true)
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
    form: InstrumentQuoteForm, editable: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().testTag("instrument-quote-candidate"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(candidate.name, style = MaterialTheme.typography.bodyLarge)
        Text(listOf(candidate.code, candidate.exchange, candidate.currency.orEmpty()).filter { it.isNotBlank() }
            .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = muted)
        val close = candidate.close
        when {
            q.loadingClose -> Note(stringResource(R.string.instrument_quote_close_loading), "instrument-quote-close", live = true)
            q.closeError != null -> Note(stringResource(if (q.codeRefused) R.string.instrument_quote_code_refused
                else R.string.instrument_quote_close_failed, quoteErrorText(q.closeError)), "instrument-quote-close",
                error = q.codeRefused, live = true)
            close != null -> Note(stringResource(R.string.trade_last_close, priceText(close.priceE5),
                shortDayText(close.epochDay, locale)), "instrument-quote-close", live = true)
        }
        // A new instrument's price was filled in from this close, so there is nothing of the user's to compare.
        if (!editor.isNew) {
            if (form.priceInput.isNotBlank()) Note(stringResource(R.string.instrument_quote_your_price,
                form.priceInput + " " + form.currency.code), "instrument-quote-your-price")
            if (close != null && q.currencyMismatch(form.currency) == null && farFrom(close.priceE5, form.priceInput))
                Warning(stringResource(R.string.instrument_quote_price_far), "instrument-quote-price-far")
        }
        q.currencyMismatch(form.currency)?.let { other ->
            Note(if (form.currencyEditable) stringResource(R.string.instrument_quote_currency_change, other)
                else stringResource(R.string.instrument_quote_currency_mismatch, form.currency.code, other),
                "instrument-quote-currency-mismatch", error = true)
        }
        if (q.replacesCode) Warning(stringResource(R.string.instrument_quote_replaced), "instrument-quote-replaced")
        ValnookTextButton(stringResource(R.string.instrument_quote_again), editor::searchAgain,
            Modifier.testTag("instrument-quote-again"), enabled = editable)
    }
}

/** Daily updates, with what they need and what turning them on does, and where past closes are fetched from. */
@Composable private fun Options(editor: InstrumentQuoteEditor, q: QuoteEditState, editable: Boolean) {
    val keys = q.status.savedKeys
    val link = q.link ?: return
    FormDivider(inset = 0.dp)
    // On without a key or a covered code: it can always be turned off, which unlocks the price. With the settings'
    // switch off it shows as off and cannot be moved.
    SwitchRow(stringResource(R.string.instrument_quote_auto_option), q.autoShown, editor::setAuto,
        Modifier.testTag("instrument-quote-auto"), summary = stringResource(when {
            link.finnhubSymbol == null || q.candidate?.dailyUpdates == false -> R.string.instrument_quote_auto_not_us
            QuoteProviderId.FINNHUB !in keys && q.autoShown -> R.string.instrument_quote_auto_paused
            QuoteProviderId.FINNHUB !in keys -> R.string.instrument_quote_auto_needs_key
            !q.status.autoEnabled -> R.string.instrument_quote_auto_switch_off
            else -> R.string.instrument_quote_auto_option_summary
        }), enabled = editable && q.status.autoEnabled && (q.autoAllowed || q.auto),
        contentPadding = PaddingValues(vertical = 4.dp))
    if (q.autoShown && q.autoTurningOn) {
        Warning(stringResource(R.string.instrument_quote_overwrite), "instrument-quote-overwrite")
        if (q.typedPrices) Note(stringResource(R.string.instrument_quote_overwrite_typed), "instrument-quote-overwrite-typed")
    }
    if (link.eodhdSymbol != null) Note(stringResource(R.string.instrument_quote_history_hint), "instrument-quote-history-hint")
}

/** Whether a close is half or more away from the recorded price, as after a split; nothing to compare when no price is typed. */
private fun farFrom(closeE5: Long, priceInput: String): Boolean {
    val typed = runCatching { DecimalRules.parse_units(priceInput.trim(), 5) }.getOrNull() ?: return false
    if (typed <= 0) return false
    return BigDecimal.valueOf(closeE5 - typed).abs().multiply(BigDecimal(2)) >= BigDecimal.valueOf(typed)
}

/** [live] for an answer that arrives by itself, which a screen reader then says. */
@Composable private fun Note(text: String, tag: String, error: Boolean = false, live: Boolean = false) {
    Text(text, Modifier.testTag(tag).then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun Warning(text: String, tag: String) {
    val colors = LocalTagPalette.current.attention
    Text(text, Modifier.fillMaxWidth().background(colors.container, RoundedCornerShape(10.dp)).padding(10.dp).testTag(tag),
        style = MaterialTheme.typography.bodySmall, color = colors.content)
}
