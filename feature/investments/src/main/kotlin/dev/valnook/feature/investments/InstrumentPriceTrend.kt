package dev.valnook.feature.investments

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.CapsuleChoiceRow
import dev.valnook.designsystem.TrendChart
import dev.valnook.designsystem.priceSourceLine
import dev.valnook.designsystem.rangeDateText
import dev.valnook.domain.calculation.CurvePoint
import dev.valnook.domain.calculation.MonotoneCurve
import dev.valnook.domain.calculation.PriceRange
import dev.valnook.domain.calculation.PriceSummary
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.InstrumentPricePoint
import dev.valnook.domain.quote.PriceSource
import java.math.BigDecimal

/** "1.4521": a price as stored, without trailing zeros. */
internal fun priceText(priceE5: Long): String = BigDecimal.valueOf(priceE5, 5).stripTrailingZeros().toPlainString()

/**
 * The points the trend draws, oldest first as given, and where each sits across it: by its time, or one step apart
 * when [evenly] (market closes, one per trading day, so weekends and holidays leave no gaps). One price is drawn as a
 * level line from edge to edge, so it is given twice.
 */
internal fun pricePlot(points: List<InstrumentPricePoint>, evenly: Boolean = false): Pair<List<InstrumentPricePoint>, List<Float>> {
    if (points.size == 1) return listOf(points[0], points[0]) to listOf(0f, 1f)
    val start = points.firstOrNull()?.atMs ?: 0L
    val span = (points.lastOrNull()?.atMs ?: 0L) - start
    // Updates at one moment cannot be told apart by time; spread them evenly instead.
    val positions = if (evenly || span <= 0L) points.indices.map { it.toFloat() / (points.size - 1).coerceAtLeast(1) }
        else points.map { ((it.atMs - start).toDouble() / span).toFloat() }
    return points to positions
}

/**
 * Only the recorded updates, placed by their dates and joined by a curve. [selected] indexes the plotted points;
 * the header shows the chosen one. [summary] is what a screen reader hears instead of every point. The services whose
 * closes are among [sources] are named in the plot's lower right corner, as their terms ask.
 */
@Composable internal fun InstrumentPriceTrend(points: List<InstrumentPricePoint>, positions: List<Float>, summary: PriceSummary?,
    sources: Set<PriceSource>, currency: Currency, selected: Int?, onSelect: (Int?) -> Unit, labelAlpha: () -> Float,
    modifier: Modifier = Modifier) {
    val locale = LocalConfiguration.current.locales[0]
    val values = remember(points) {
        val low = points.minOfOrNull { it.priceE5 } ?: 0L
        val high = points.maxOfOrNull { it.priceE5 } ?: 0L
        points.map { point -> if (high == low) .5f else .08f + .84f * (1f - (point.priceE5 - low).toFloat() / (high - low)) }
    }
    // Dates name their year when the shown range crosses one, so a year back from December does not read
    // "Dec 15 ... Dec 11" on the axis, in the touched readout or to a screen reader.
    val zone = dev.valnook.designsystem.LocalLedgerZone.current
    val dateText = remember(points, locale, zone) {
        if (points.isEmpty()) null else rangeDateText(points.first().atMs, points.last().atMs, locale, zone)
    }
    val labels = remember(points, dateText) {
        if (dateText == null) emptyList()
        else listOf(0 to dateText(points.first().atMs)) +
            (if (points.last().atMs != points.first().atMs) listOf(points.lastIndex to dateText(points.last().atMs)) else emptyList())
    }
    val chosen = (selected ?: points.lastIndex).let(points::getOrNull)
    val readout = chosen?.let { point ->
        dateText?.let { date -> date(point.atMs) + " · " + priceText(point.priceE5) + " " + currency.code }
    }.orEmpty()
    val title = stringResource(R.string.instrument_price_trend)
    // A range can hold years of prices, so it is read as its span and extremes, not point by point.
    fun price(point: InstrumentPricePoint) = priceText(point.priceE5) + " " + currency.code
    val text = summary?.let {
        val spokenDate = rangeDateText(it.first.atMs, it.last.atMs, locale, zone)
        stringResource(R.string.instrument_price_trend_summary, spokenDate(it.first.atMs), spokenDate(it.last.atMs),
            price(it.high), price(it.low), price(it.last))
    }
    val description = if (text == null) title else "$title; $text"
    Box(modifier) {
        TrendChart(values, labels, selected, onSelect, curvePath = { group ->
            Path().apply {
                moveTo(group.first().x, group.first().y)
                MonotoneCurve.segments(group.map { CurvePoint(it.x, it.y) }).forEach { s ->
                    cubicTo(s.control1.x, s.control1.y, s.control2.x, s.control2.y, s.end.x, s.end.y)
                }
            }
        }, description = description, readout = readout, animationKey = "instrument-price", labelAlpha = labelAlpha,
            positions = positions, modifier = Modifier.fillMaxSize().testTag("instrument-price-trend"))
        // Above the dates along the bottom edge; touches go through to the chart.
        priceSourceLine(sources)?.let { line ->
            Text(line, Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = SOURCE_BOTTOM)
                .graphicsLayer { alpha = labelAlpha() }.testTag("instrument-trend-source"),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Clears the 27.dp [TrendChart] keeps for its dates. */
private val SOURCE_BOTTOM = 30.dp

/** The choice of how far back the trend reaches; the shown range is marked, which is ALL after a fall back. */
@Composable internal fun PriceRangeChoice(shown: PriceRange, onChoose: (PriceRange) -> Unit, modifier: Modifier = Modifier) {
    val labels = PriceRange.entries.associateWith { stringResource(rangeLabel(it)) }
    val spoken = PriceRange.entries.associateWith { stringResource(rangeSpoken(it)) }
    CapsuleChoiceRow(PriceRange.entries, shown, onChoose, modifier.fillMaxWidth().testTag("instrument-trend-range"),
        optionModifier = { range -> Modifier.testTag("instrument-trend-range-${range.name}")
            .semantics { contentDescription = spoken.getValue(range) } }, controlHeight = 32.dp) { range ->
        Text(labels.getValue(range), style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

private fun rangeLabel(range: PriceRange) = when (range) {
    PriceRange.ONE_MONTH -> R.string.instrument_trend_range_1m
    PriceRange.THREE_MONTHS -> R.string.instrument_trend_range_3m
    PriceRange.ONE_YEAR -> R.string.instrument_trend_range_1y
    PriceRange.THREE_YEARS -> R.string.instrument_trend_range_3y
    PriceRange.ALL -> R.string.instrument_trend_range_all
}

private fun rangeSpoken(range: PriceRange) = when (range) {
    PriceRange.ONE_MONTH -> R.string.instrument_trend_range_1m_spoken
    PriceRange.THREE_MONTHS -> R.string.instrument_trend_range_3m_spoken
    PriceRange.ONE_YEAR -> R.string.instrument_trend_range_1y_spoken
    PriceRange.THREE_YEARS -> R.string.instrument_trend_range_3y_spoken
    PriceRange.ALL -> R.string.instrument_trend_range_all
}
