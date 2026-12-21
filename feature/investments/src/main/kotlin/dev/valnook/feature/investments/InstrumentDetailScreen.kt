package dev.valnook.feature.investments

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun signed(value: BigDecimal?, currency: Currency, withCode: Boolean = false): String = value?.let {
    (if (displayedSign(it, currency.fraction_digits) > 0) "+" else "") +
        DecimalRules.format_display(it, currency.fraction_digits) + (if (withCode) " " + currency.code else "")
} ?: "—"

internal fun averageText(value: BigDecimal?): String =
    value?.setScale(5, RoundingMode.HALF_UP)?.stripTrailingZeros()?.toPlainString() ?: "—"

private fun Trade.localDate(zone: ZoneId): LocalDate = Instant.ofEpochMilli(occurred_at_ms).atZone(zone).toLocalDate()

/**
 * An instrument, whichever page opened it: everything it adds up to over all accounts, each account's share, its
 * recent prices and its trades. [contextAccountId] is the account it was opened from, chosen first when buying or
 * selling; it changes nothing else.
 */
@Composable fun InstrumentDetail(vm: InstrumentDetailViewModel, contextAccountId: Long?, onTitleReserve: (Int) -> Unit,
    onTrade: (accountId: Long, tradeId: Long, dividend: Boolean) -> Unit, onBuy: (accountId: Long, positionId: Long?) -> Unit,
    onSell: (accountId: Long, positionId: Long) -> Unit, onDividend: (accountId: Long, positionId: Long) -> Unit = { _, _ -> },
    onPriceSources: () -> Unit = {}) {
    val state by vm.state.collectAsStateWithLifecycle()
    when (val current = state) {
        InstrumentDetailState.Loading -> PageLoading()
        InstrumentDetailState.Failed -> Text(stringResource(R.string.instrument_load_failed))
        InstrumentDetailState.Missing -> EmptyState(stringResource(R.string.instrument_not_found))
        is InstrumentDetailState.Ready -> InstrumentDetailContent(vm, current, contextAccountId, onTitleReserve,
            onTrade, onBuy, onSell, onDividend, onPriceSources)
    }
}

@Composable private fun InstrumentDetailContent(vm: InstrumentDetailViewModel, ready: InstrumentDetailState.Ready,
    contextAccountId: Long?, onTitleReserve: (Int) -> Unit, onTrade: (Long, Long, Boolean) -> Unit,
    onBuy: (Long, Long?) -> Unit, onSell: (Long, Long) -> Unit, onDividend: (Long, Long) -> Unit, onPriceSources: () -> Unit) {
    val trades by vm.trades.collectAsStateWithLifecycle()
    // Grouped once per page of trades, not on every recomposition while the header scrolls.
    val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
    val tradeDays = remember(trades.rows, ledgerZone) { trades.rows.groupBy { it.localDate(ledgerZone) } }
    val priceEditor by vm.priceEditor.collectAsStateWithLifecycle()
    val quoteStatus by vm.quoteStatus.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val missingDays by vm.missingDays.collectAsStateWithLifecycle()
    val month by vm.month.collectAsStateWithLifecycle()
    val filter by vm.accountFilter.collectAsStateWithLifecycle()
    val instrument = ready.instrument
    val currency = instrument.currency
    val listState = rememberLazyListState()
    var shownMonth by rememberSaveable { mutableStateOf(month) }
    LaunchedEffect(month) { if (shownMonth != month) { listState.scrollToItem(0); shownMonth = month } }
    val held = ready.holdings.filter { it.position.holding_quantity_e8 > 0 }
    // Each opens its form in the likeliest account; the form's account row chooses another.
    fun buy() { defaultAccount(ready, Direction.BUY, contextAccountId)?.let { onBuy(it.id, positionIn(ready, it.id)) } }
    fun sell() {
        defaultAccount(ready, Direction.SELL, contextAccountId)?.let { account ->
            positionIn(ready, account.id)?.let { onSell(account.id, it) } }
    }
    // Any account that has held it may receive one, sold out or not.
    fun dividend() {
        defaultAccount(ready, Direction.DIVIDEND, contextAccountId)?.let { account ->
            positionIn(ready, account.id)?.let { onDividend(account.id, it) } }
    }
    val collapse = rememberHeaderCollapse("instrument-${instrument.id}")
    val accountNames = remember(ready.holdings) { ready.holdings.associate { it.position.id to it.account } }
    Column(Modifier.fillMaxSize().nestedScroll(collapse)) {
        InstrumentHeader(collapse, ready, onTitleReserve, vm::openPriceEditor)
        // Opaque, to pass over the chart as the header closes; drawn as the page itself, so it meets it without a seam.
        LazyColumn(Modifier.fillMaxWidth().weight(1f).pageBackground(rememberPageBackground())
            .testTag("instrument-detail-list"), state = listState, contentPadding = pageContentPadding()) {
            // Right under the chart while the header is open; scrolls away with the list once it closes.
            if (ready.trend.choosable) item("trend-range") {
                PriceRangeChoice(ready.trend.range, vm::selectPriceRange, Modifier.padding(bottom = Space.sm)) }
            item("summary") { HoldingSummary(instrument, ready.totals) }
            item("actions") {
                Row(Modifier.fillMaxWidth().padding(top = Space.md), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(::buy, Modifier.weight(1f).testTag("instrument-buy"), enabled = ready.accounts.isNotEmpty()) {
                        Text(stringResource(R.string.investment_buy)) }
                    SecondaryButton(::sell, Modifier.weight(1f).testTag("instrument-sell"), enabled = held.isNotEmpty()) {
                        Text(stringResource(R.string.investment_sell)) }
                    SecondaryButton(::dividend, Modifier.weight(1f).testTag("instrument-dividend"), enabled = ready.holdings.isNotEmpty()) {
                        Text(stringResource(R.string.investment_dividend), maxLines = 1) }
                }
            }
            if (instrument.quoteLink != null) item("quote") {
                InstrumentQuoteCard(instrument, quoteStatus, ready.prices.firstOrNull { it.source.quoted() }, missingDays,
                    history, vm::askHistory, onPriceSources)
            }
            item("accounts") { AccountHoldings(ready.holdings, currency) }
            item("history-header") {
                Row(Modifier.fillMaxWidth().padding(top = Space.md).trimHeight(12.dp).testTag("instrument-history-header"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.investment_trade_history), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium)
                    AccountFilter(ready.holdings.map { it.account }, filter, vm::selectAccount)
                }
            }
            item("month") { MonthPager(java.time.YearMonth.parse(month), vm::selectMonth, label = ::localMonthLabel) }
            if (trades.loaded && trades.rows.isEmpty()) item("empty") {
                GlassCard(Modifier.padding(top = 4.dp).testTag("instrument-month-empty")) {
                    Text(stringResource(if (trades.failed) R.string.investment_read_failed else R.string.investment_no_trades),
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center)
                }
            }
            // One card per day, newest first, as the pages arrive.
            tradeDays.forEach { (date, rows) ->
                item("day-$date") { TradeDay(date, rows, accountNames) { trade ->
                    accountNames[trade.investment_id]?.let { onTrade(it.id, trade.id, trade.direction == Direction.DIVIDEND) } } }
            }
            if (trades.hasMore) item("more") {
                LaunchedEffect(trades.rows.size, month) { vm.loadMore() }
                Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
    }
    priceEditor?.let { editor -> PriceDialog(editor, vm::savePrice, vm::closePriceEditor) }
    HistoryDialogs(vm, instrument)
}

/**
 * Today's price, which collapses into the title bar, with its update button beside it; under it the day it was updated,
 * or the touched point's day and price.
 */
@Composable private fun InstrumentHeader(collapse: HeaderCollapse, ready: InstrumentDetailState.Ready, onTitleReserve: (Int) -> Unit,
    onPrice: () -> Unit) {
    val instrument = ready.instrument
    val currency = instrument.currency
    val locale = LocalConfiguration.current.locales[0]
    val trend = ready.trend
    val (points, positions) = remember(trend.points, trend.tradingDays) { pricePlot(trend.points, trend.tradingDays) }
    var selectedIndex by remember(points) { mutableStateOf<Int?>(null) }
    val selected = selectedIndex?.let(points::getOrNull)
    val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
    // A touched point's date names its year when the chart crosses one, as the chart's own dates do.
    val pointDate = remember(points, locale, ledgerZone) {
        points.firstOrNull()?.let { rangeDateText(it.atMs, points.last().atMs, locale, ledgerZone) }
    }
    CollapsingBalanceHeader(collapse, priceText(instrument.currentPriceE5) + " " + currency.code,
        MaterialTheme.colorScheme.onSurface, onTitleReserve,
        Modifier.testTag("instrument-header"), Modifier.testTag("instrument-price"),
        // A price updated daily from Finnhub cannot be set by hand.
        trailing = if (instrument.priceSynced) null else ({
            SecondaryButton(onPrice, Modifier.heightIn(min = 36.dp).testTag("instrument-price-update")) {
                Text(stringResource(R.string.instrument_price_update_action), maxLines = 1) }
        }),
        below = { fading ->
            // A close is dated by its trading day and names its service; a typed price by when it was set.
            val provider = providerOf(instrument.priceSource)
            Text(if (selected != null && pointDate != null) pointDate(selected.atMs) + " · " + priceText(selected.priceE5) + " " + currency.code
                // Updated daily, it has no button to change it, which this says.
                else if (provider != null) stringResource(if (instrument.priceSynced) R.string.instrument_price_close_daily
                    else R.string.instrument_price_close, shortDateText(instrument.priceUpdatedAtMs, locale, ledgerZone), providerName(provider))
                else stringResource(R.string.instrument_price_updated, shortDateText(instrument.priceUpdatedAtMs, locale, ledgerZone)),
                fading.fillMaxWidth().heightIn(min = 20.dp).testTag("instrument-header-line"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        },
        top = { fading ->
            Text(listOf(instrument.symbol, currency.code, typeLabel(instrument.typeName)).filter { it.isNotBlank() }.joinToString(" · "),
                fading.fillMaxWidth().testTag("instrument-code"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }) { chartModifier ->
        InstrumentPriceTrend(points, positions, trend.summary, trend.sources, currency, selectedIndex, { index ->
            // Ignored while closing: the chart is on its way out and may sit under the finger.
            selectedIndex = index.takeIf { collapse.progress <= 0f }
        }, { (1f - collapse.progress * 7f).coerceAtLeast(0f) }, chartModifier)
    }
}

@Composable private fun Metric(label: String, value: String, modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface) {
    // Read as one: the name, then its value.
    Column(modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Text(value, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"), color = color, maxLines = 1)
    }
}

/** Units, average and cost over every account, what they realized, and what they are worth now with its result. */
@Composable private fun HoldingSummary(instrument: Instrument, totals: InstrumentTotals) {
    val currency = instrument.currency
    GlassCard(Modifier.testTag("instrument-summary")) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric(stringResource(R.string.instrument_quantity_label), DecimalRules.format_e8(totals.quantityE8),
                    Modifier.weight(1f).testTag("instrument-quantity"))
                Metric(stringResource(R.string.instrument_average_label), averageText(totals.average),
                    Modifier.weight(1f).testTag("instrument-average"))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric(stringResource(R.string.instrument_cost_label), totals.cost?.let { DecimalRules.format_display(it, currency.fraction_digits) } ?: "—",
                    Modifier.weight(1f).testTag("instrument-cost"))
                Column(Modifier.weight(1f)) {
                    Metric(stringResource(R.string.instrument_realized_label), signed(totals.realized, currency),
                        Modifier.testTag("instrument-realized"), profitColor(displayedSign(totals.realized, currency.fraction_digits)))
                    // What dividends added, so the realized figure can be checked against statements.
                    if (totals.dividends.signum() > 0) Text(stringResource(R.string.instrument_dividends_part,
                        DecimalRules.format_display(totals.dividends, currency.fraction_digits)),
                        Modifier.testTag("instrument-dividends"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            FormDivider(inset = 0.dp)
            // The total and the note read as one pair, closer together than the metrics above.
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.instrument_total_line, money(totals.marketValue, currency)),
                        Modifier.weight(1f).testTag("instrument-value"), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        maxLines = 2)
                    val percent = totals.unrealizedPercent?.let { " (" + (if (displayedSign(it, 2) > 0) "+" else "") +
                        it.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%)" }.orEmpty()
                    val unrealized = signed(totals.unrealized, currency) + percent
                    val described = stringResource(R.string.investment_unrealized_value, unrealized)
                    Text(unrealized, Modifier.testTag("instrument-unrealized").semantics { contentDescription = described },
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = profitColor(displayedSign(totals.unrealized, currency.fraction_digits)), maxLines = 1)
                }
                Text(stringResource(R.string.investment_cost_includes_fees), Modifier.testTag("instrument-fee-note"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Each account's share, for reading only: the history's menu shows one account's trades. */
@Composable private fun AccountHoldings(holdings: List<InstrumentHolding>, currency: Currency) {
    Column(Modifier.fillMaxWidth().padding(top = Space.md), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.instrument_accounts_title), Modifier.padding(start = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        GlassCard(Modifier.testTag("instrument-accounts")) {
            if (holdings.isEmpty()) Text(stringResource(R.string.instrument_no_holdings),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            holdings.forEachIndexed { index, holding ->
                if (index > 0) FormDivider()
                AccountHoldingRow(holding, currency)
            }
        }
    }
}

@Composable private fun AccountHoldingRow(holding: InstrumentHolding, currency: Currency) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    val open = holding.position.holding_quantity_e8 > 0
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics(mergeDescendants = true) {}
        .testTag("instrument-account-${holding.account.id}").padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AccountAvatar(holding.account.icon.symbol, holding.account.icon.imageKey, size = 32.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(holding.account.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (open) MaterialTheme.colorScheme.onSurface else muted)
            Text(if (open) stringResource(R.string.instrument_holding_cost, DecimalRules.format_e8(holding.position.holding_quantity_e8),
                averageText(holding.profit.average_cost)) else stringResource(R.string.instrument_closed_position),
                style = small, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (open) {
                Text(DecimalRules.format_display(holding.marketValue, currency.fraction_digits),
                    style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1)
                Text(signed(holding.profit.unrealized, currency), style = small.copy(fontFeatureSettings = "tnum"), maxLines = 1,
                    color = profitColor(displayedSign(holding.profit.unrealized, currency.fraction_digits)))
            } else Text(stringResource(R.string.instrument_realized_short, signed(holding.profit.realized, currency)),
                style = small.copy(fontFeatureSettings = "tnum"), maxLines = 1,
                color = profitColor(displayedSign(holding.profit.realized, currency.fraction_digits)))
        }
    }
}

/** Beside the history's title: all accounts, or the one whose trades are shown. */
@Composable private fun AccountFilter(accounts: List<SavingsAccount>, filter: Long?, onChoose: (Long?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val all = stringResource(R.string.instrument_all_accounts)
    val shown = accounts.firstOrNull { it.id == filter }?.name ?: all
    val description = stringResource(R.string.instrument_trade_filter, shown)
    Box {
        TextButton({ open = true }, Modifier.testTag("instrument-trade-filter").semantics { contentDescription = description },
            contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text(shown, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
            Spacer(Modifier.width(4.dp))
            ExpansionChevron(open)
        }
        ValnookMenu(open, { open = false }) {
            ValnookMenuItem(all, { open = false; onChoose(null) }, Modifier.testTag("instrument-trade-filter-all"),
                selected = filter == null)
            accounts.forEach { account ->
                ValnookMenuItem(account.name, { open = false; onChoose(account.id) },
                    Modifier.testTag("instrument-trade-filter-${account.id}"), selected = account.id == filter)
            }
        }
    }
}

/**
 * Laid out [by] shorter and centred, so the filter's 48.dp touch target, which still reaches past it, does not push
 * the month away from the history's title.
 */
private fun Modifier.trimHeight(by: androidx.compose.ui.unit.Dp) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val trim = by.roundToPx().coerceIn(0, placeable.height)
    layout(placeable.width, placeable.height - trim) { placeable.place(0, -trim / 2) }
}

/** "9月3日周四" or "Thu, Sep 3". */
private fun dayLabel(date: LocalDate, locale: java.util.Locale): String =
    date.format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMdEEE"), locale))

@Composable private fun TradeDay(date: LocalDate, trades: List<Trade>, accounts: Map<Long, SavingsAccount>, onOpen: (Trade) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    Column(Modifier.fillMaxWidth().testTag("trade-day-$date")) {
        Text(dayLabel(date, locale), Modifier.padding(start = 4.dp, top = 12.dp, bottom = 6.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        GlassCard {
            trades.forEachIndexed { index, trade ->
                if (index > 0) FormDivider()
                TradeRow(trade, accounts[trade.investment_id]?.name.orEmpty()) { onOpen(trade) }
            }
        }
    }
}

/** Buy or sell and the account over its time, units and price; the settled amount over its fee. */
@Composable private fun TradeRow(trade: Trade, account: String, onOpen: () -> Unit) {
    val small = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val large = MaterialTheme.typography.bodyLarge
    val time = Instant.ofEpochMilli(trade.occurred_at_ms).atZone(dev.valnook.designsystem.LocalLedgerZone.current).format(rememberClockFormatter())
    val buy = trade.direction == Direction.BUY
    val dividend = trade.direction == Direction.DIVIDEND
    val settled = tradeAmountWithFee(trade.direction, trade.amount_minor, trade.fee_minor)
    val digits = trade.currency.fraction_digits
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onOpen)
        .testTag("trade-record-${trade.id}").padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val direction = stringResource(when (trade.direction) {
                Direction.BUY -> dev.valnook.core.designsystem.R.string.buy
                Direction.SELL -> dev.valnook.core.designsystem.R.string.sell
                Direction.DIVIDEND -> dev.valnook.core.designsystem.R.string.source_dividend
            })
            // A dividend is income, coloured as a gain.
            val color = profitColor(if (buy || dividend) 1 else -1)
            // One line, read as one: only the direction takes its colour.
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = color)) { append(direction) }
                if (account.isNotEmpty()) append(" · $account")
            }, style = large, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Dividends are dated by day only: their stored time just orders them, so it is not shown.
            Text(if (dividend) stringResource(R.string.dividend_row_detail) else
                time + " · " + stringResource(R.string.investment_units, DecimalRules.format_e8(trade.quantity_e8)) +
                " × " + DecimalRules.format_e8(trade.execution_price_e8), style = small, color = muted, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text((if (dividend) "+" else "") + DecimalRules.format_display(settled, digits) + " " + trade.currency.code,
                style = large.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            if (!dividend) Text(stringResource(R.string.investment_trade_fee) + " " + DecimalRules.format_display(trade.fee_minor, digits),
                style = small.copy(fontFeatureSettings = "tnum"), color = muted, maxLines = 1)
        }
    }
}

/**
 * Today's price for every account holding it. Saving the same price again still records it as today's update; the
 * dialog stays while saving and closes once saved.
 */
@Composable private fun PriceDialog(editor: PriceEditor, onSave: () -> Unit, onDismiss: () -> Unit) {
    val input by editor.input.collectAsStateWithLifecycle()
    val submission by editor.session.state.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    val instrument = editor.instrument
    val working = submission.phase == SubmissionPhase.WORKING
    LaunchedEffect(submission.phase) { if (submission.phase == SubmissionPhase.SUCCEEDED) onDismiss() }
    AnimatedGlassDialog(true, onDismiss) {
        DialogCard(Modifier.testTag("instrument-price-dialog"), title = {
            Text(stringResource(R.string.instrument_price_update_action), Modifier.semantics { heading() })
        }, buttons = {
            TextButton(onDismiss, Modifier.testTag("instrument-price-cancel"), enabled = !working) {
                Text(stringResource(dev.valnook.core.designsystem.R.string.cancel)) }
            PrimaryButton(onSave, Modifier.testTag("instrument-price-save"), enabled = !working) {
                if (working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(dev.valnook.core.designsystem.R.string.save))
            }
        }) {
            // Only the body scrolls; the title and the buttons stay in view.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(listOf(instrument.name, instrument.symbol, instrument.currency.code).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.instrument_price_shared_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // Closes fetched later stand for their whole span, so a price typed now may be replaced.
                    if (instrument.quoteLink?.eodhdSymbol != null) Text(stringResource(R.string.instrument_price_overwrite_hint),
                        Modifier.testTag("instrument-price-overwrite-hint"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Field(stringResource(R.string.instrument_current_price), input, editor::update, numeric = true,
                    enabled = submission.editable)
                Text(stringResource(R.string.instrument_price_last,
                    shortDateText(instrument.priceUpdatedAtMs, locale, dev.valnook.designsystem.LocalLedgerZone.current),
                    priceText(instrument.currentPriceE5) + " " + instrument.currency.code),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ErrorMessage(submission.error?.name)
                if (submission.phase == SubmissionPhase.UNKNOWN) Text(stringResource(R.string.investment_unknown_result),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
