package dev.valnook.feature.statistics

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.LocalGainLossPalette
import dev.valnook.designsystem.TrendChart
import androidx.compose.ui.platform.LocalConfiguration
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.CapsuleChoiceRow
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.designsystem.LocalGlassTopHeaderHost
import dev.valnook.designsystem.LocalPageTopSpace
import dev.valnook.designsystem.LocalPageHeaderBackground
import dev.valnook.designsystem.LocalTopBarScrollReporter
import dev.valnook.designsystem.SyncTopBarScrolled
import dev.valnook.designsystem.pageHeaderBackground
import dev.valnook.designsystem.SwipeTabs
import dev.valnook.domain.calculation.CurvePoint
import dev.valnook.domain.calculation.MonotoneCurve
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.format.DateTimeFormatter
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import dev.valnook.designsystem.ChevronIcon

/**
 * The statistics page. With [ledger], the page has tabs: assets, then the month's expense (`ledger(true)`) and
 * income (`ledger(false)`), each keeping its own scroll position. Without it, only the assets show, as before.
 * With [distribution], the assets end with how they are spread by account, asset type and currency.
 */
@Composable
fun StatisticsScreen(vm: StatisticsViewModel, summary: @Composable () -> Unit = {},
    ledger: (@Composable (expense: Boolean) -> Unit)? = null, distribution: DistributionViewModel? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(state.loading) {
        showLoading = false
        if (state.loading) {
            delay(300)
            showLoading = true
        }
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) vm.refresh() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(vm) {
        while (isActive) {
            delay(vm.millisUntilNextLocalDay())
            vm.refresh()
        }
    }
    val assets = @Composable { AssetStatistics(vm, state, showLoading, summary, distribution) }
    if (ledger == null) { assets(); return }
    val topSpace = LocalPageTopSpace.current
    val headerHost = LocalGlassTopHeaderHost.current
    val tab by vm.tab.collectAsStateWithLifecycle()
    val activeReporter = LocalTopBarScrollReporter.current
    val names = mapOf(StatisticsTab.ASSETS to stringResource(R.string.statistics_tab_assets),
        StatisticsTab.EXPENSE to stringResource(R.string.statistics_tab_expense),
        StatisticsTab.INCOME to stringResource(R.string.statistics_tab_income))
    if (headerHost != null) {
        // In liquid glass mode the tab row floats in the shared gradient top bar while pages scroll beneath both.
        SwipeTabs(StatisticsTab.entries, tab, vm::setTab, label = { names.getValue(it) },
            modifier = Modifier.fillMaxSize().testTag("statistics-pages"),
            tabRowModifier = Modifier.testTag("statistics-tabs"),
            optionModifier = { Modifier.testTag("statistics-tab-${it.name.lowercase()}") }, key = { it.name },
            headerHost = headerHost) { shown ->
            CompositionLocalProvider(LocalTopBarScrollReporter provides if (shown == tab) activeReporter else null) {
                when (shown) {
                    StatisticsTab.ASSETS -> assets()
                    StatisticsTab.EXPENSE -> ledger(true)
                    StatisticsTab.INCOME -> ledger(false)
                }
            }
        }
    } else {
        // The pages slide under the tab row, which already sits below the title bar: they start right away. The tab row
        // takes the title bar's background from the very top, so the two read as one while a page scrolls.
        CompositionLocalProvider(LocalPageTopSpace provides 0.dp) {
            SwipeTabs(StatisticsTab.entries, tab, vm::setTab, label = { names.getValue(it) },
                modifier = Modifier.fillMaxSize().testTag("statistics-pages"),
                tabRowModifier = Modifier.pageHeaderBackground(LocalPageHeaderBackground.current).padding(top = topSpace)
                    .testTag("statistics-tabs"),
                optionModifier = { Modifier.testTag("statistics-tab-${it.name.lowercase()}") }, key = { it.name }) { shown ->
                CompositionLocalProvider(LocalTopBarScrollReporter provides if (shown == tab) activeReporter else null) {
                    when (shown) {
                        StatisticsTab.ASSETS -> assets()
                        StatisticsTab.EXPENSE -> ledger(true)
                        StatisticsTab.INCOME -> ledger(false)
                    }
                }
            }
        }
    }
}

@Composable
private fun AssetStatistics(vm: StatisticsViewModel, state: StatisticsUiState, showLoading: Boolean,
    summary: @Composable () -> Unit, distribution: DistributionViewModel?) {
    val listState = rememberLazyListState()
    SyncTopBarScrolled(listState)
    LazyColumn(Modifier.fillMaxSize().testTag("statistics-list"), state = listState, contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.lg)) {
        item("asset-summary") { summary() }
        if (state.failed) item("statistics-retry") {
            TextButton(vm::refresh) { Text(stringResource(R.string.statistics_load_failed)) }
        }
        StatisticsMetric.entries.forEach { metric ->
            item(metric.name) {
                state.charts[metric]?.let { chart ->
                    StatisticChart(chart, state.today, { vm.setGranularity(metric, it) }, { vm.previous(metric) },
                        { vm.next(metric) },
                        loading = state.loading && showLoading && chart.series?.period != chart.period)
                }
            }
        }
        if (distribution != null) item("distribution") { AssetDistributionSection(distribution) }
    }
}

@Composable
private fun StatisticChart(
    chart: ChartUiState,
    today: LocalDate,
    onGranularity: (StatisticsGranularity) -> Unit,
    previous: () -> Unit,
    next: () -> Unit,
    loading: Boolean
) {
    val title = metricTitle(chart.metric)
    val canGoNext = chart.period.year < today.year ||
        (chart.period.granularity == StatisticsGranularity.DAILY && chart.period.year == today.year &&
            requireNotNull(chart.period.month) < today.monthValue)
    val previousLabel = stringResource(if (chart.period.granularity == StatisticsGranularity.DAILY)
        R.string.statistics_previous_month else R.string.statistics_previous_year)
    val nextLabel = stringResource(if (chart.period.granularity == StatisticsGranularity.DAILY)
        R.string.statistics_next_month else R.string.statistics_next_year)
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(16.dp).testTag("statistics-${chart.metric.name.lowercase()}"),
            verticalArrangement=Arrangement.spacedBy(Space.sm)) {
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement=Arrangement.SpaceBetween,verticalArrangement=Arrangement.spacedBy(Space.sm)) {
                Text(title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier=Modifier.padding(end=16.dp,top=8.dp))
                CapsuleChoiceRow(options=StatisticsGranularity.entries,selectedOption=chart.period.granularity,
                    onOptionSelected=onGranularity,modifier=Modifier.width(136.dp)
                        .testTag("statistics-granularity-${chart.metric.name.lowercase()}"),
                    optionModifier={ Modifier.testTag("statistics-granularity-${chart.metric.name.lowercase()}-${it.name.lowercase()}") }) { value ->
                    Text(stringResource(if(value==StatisticsGranularity.DAILY) R.string.statistics_daily else R.string.statistics_monthly),
                        maxLines=1,style=MaterialTheme.typography.labelMedium)
                }
            }
            // Never label the old curve with the newly requested period during an asynchronous load.
            // 切换期间时不能把旧曲线冒充新期间；保留固定区域，等待对应数据。
            val series=chart.series?.takeIf { it.period==chart.period }
            key(chart.metric,chart.period) {
                InteractiveChart(series ?: StatisticsSeries(chart.metric,chart.period,chart.series?.currency,emptyList()),title)
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
                IconButton(previous,modifier=Modifier.semantics { contentDescription=previousLabel }) { ChevronIcon(false) }
                Text(periodLabel(chart.period),style=MaterialTheme.typography.labelLarge)
                IconButton(next,enabled=canGoNext,modifier=Modifier.semantics { contentDescription=nextLabel }) { ChevronIcon(true) }
                Box(Modifier.size(18.dp)) { if(loading) CircularProgressIndicator(Modifier.fillMaxSize().testTag("statistics-loading-${chart.metric.name.lowercase()}"),strokeWidth=2.dp) }
            }
        }
    }
}

@Composable
internal fun InteractiveChart(series: StatisticsSeries, title: String, showChange: Boolean = true,
    valueTag: String = "statistics-value-${series.metric.name.lowercase()}", chartTag: String = "statistics-chart-${series.metric.name.lowercase()}") {
    var selectedIndex by remember(series) { mutableStateOf<Int?>(null) }
    val selected=if(selectedIndex!=null)series.points.getOrNull(selectedIndex!!) else series.points.lastOrNull { !it.future }
    val locale=LocalConfiguration.current.locales[0]
    val palette=LocalGainLossPalette.current
    val dateText=selected?.date?.format(DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale)).orEmpty()
    val valueText=money(selected?.value,series.currency)
    val change=selected?.change
    val percent=selected?.changePercent?.let { signedNumber(it,2)+"%" }?:"—"
    Column(Modifier.fillMaxWidth().testTag("statistics-readout-${series.metric.name.lowercase()}")) {
        Text(valueText,style=MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings="tnum"),
            modifier=Modifier.testTag(valueTag))
        Text(dateText.ifEmpty { "—" },style=MaterialTheme.typography.bodySmall.copy(lineHeight=24.sp),maxLines=1,
            color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(top=2.dp)
                .heightIn(min=with(LocalDensity.current){24.sp.toDp()}))
        // The selected day left out a currency without any exchange rate.
        if (selected?.complete==false) Text(stringResource(R.string.statistics_point_incomplete),
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error,
            modifier=Modifier.testTag("statistics-incomplete-point-${series.metric.name.lowercase()}"))
        if (showChange) {
        Text(stringResource(if(series.period.granularity==StatisticsGranularity.DAILY) R.string.statistics_day_change else R.string.statistics_month_change),
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(top=8.dp))
        Text(money(change,series.currency,signed=true)+" ("+percent+")",style=MaterialTheme.typography.titleMedium.copy(fontFeatureSettings="tnum"),
            color=when(displayedSign(change,series.currency?.fraction_digits?:2)) { 1->palette.gain; -1->palette.loss; else->palette.neutral },
            modifier=Modifier.testTag("statistics-change-${series.metric.name.lowercase()}"))
        }
    }
    val normalized=remember(series.points) {
        val values=series.points.mapNotNull { it.value }
        val low=values.minOrNull()?:BigDecimal.ZERO
        val high=values.maxOrNull()?:BigDecimal.ZERO
        val range=high-low
        series.points.map { point -> point.value?.let { if(range.signum()==0).5f else
            .08f+.84f*(1f-it.subtract(low).divide(range,12,RoundingMode.HALF_UP).toFloat()) } }
    }
    val labels=remember(series.period,series.points,locale) { sparseXAxisIndexes(series).map { index ->
        val date=series.points[index].date
        index to if(series.period.granularity==StatisticsGranularity.MONTHLY)date.month.getDisplayName(java.time.format.TextStyle.SHORT,locale)
            else date.dayOfMonth.toString()
    } }
    val futureExtensionFrom=series.points.indexOfFirst { it.future }.takeIf { it>0 }?.minus(1)?.takeIf {
        series.points[it].reliable && series.points[it].value!=null
    }
    TrendChart(normalized,labels,selectedIndex,{selectedIndex=it},curvePath={ group ->
        Path().apply { moveTo(group.first().x,group.first().y)
            MonotoneCurve.segments(group.map { CurvePoint(it.x,it.y) }).forEach { s ->
                cubicTo(s.control1.x,s.control1.y,s.control2.x,s.control2.y,s.end.x,s.end.y)
            }
        }
    },description=stringResource(R.string.statistics_chart_description,title,periodLabel(series.period)),
        readout="$dateText, $valueText",animationKey="${series.metric}-${series.period}",futureExtensionFrom=futureExtensionFrom,
        modifier=Modifier.padding(top=12.dp).height(if(showChange)192.dp else 172.dp).testTag(chartTag))
    if (series.points.any { !it.future && !it.complete }) Text(stringResource(R.string.statistics_series_incomplete),
        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,
        modifier=Modifier.padding(top=8.dp).testTag("statistics-incomplete-${series.metric.name.lowercase()}"))
}

/** Which points carry a label under the chart: five, a week or a quarter apart, and the last. */
internal fun sparseXAxisIndexes(series: StatisticsSeries): List<Int> {
    if (series.points.isEmpty()) return emptyList()
    val last = series.points.lastIndex
    val indexes = if (series.period.granularity == StatisticsGranularity.DAILY)
        listOf(0, 7, 14, 21, last) else listOf(0, 3, 6, 9, last)
    return indexes.distinct().filter { it in series.points.indices }
}

@Composable
private fun metricTitle(metric: StatisticsMetric): String = stringResource(when (metric) {
    StatisticsMetric.TOTAL_ASSETS -> R.string.statistics_total
    StatisticsMetric.AVAILABLE_CASH -> R.string.statistics_cash
    StatisticsMetric.INVESTMENT_VALUE -> R.string.statistics_investment
})

private fun periodLabel(period: StatisticsPeriod): String = if (period.granularity == StatisticsGranularity.DAILY)
    "%04d-%02d".format(period.year, period.month) else period.year.toString()

/** Sign of a value as shown, after rounding half up: what rounds to zero is neither gain nor loss. */
internal fun displayedSign(value: BigDecimal?, digits: Int): Int = DecimalRules.displayed_sign(value, digits)

/** As every other amount: rounded half up, grouped "1 234.57", and "+" only when it shows above zero. */
internal fun signedNumber(value: BigDecimal, digits: Int): String =
    (if (displayedSign(value, digits) > 0) "+" else "") + DecimalRules.format_display(value, digits)

internal fun money(value: BigDecimal?, currency: Currency?, signed: Boolean = false): String {
    if (value == null) return "—"
    val digits = currency?.fraction_digits ?: 2
    val text = if (signed) signedNumber(value, digits) else DecimalRules.format_display(value, digits)
    return "$text ${currency?.code.orEmpty()}".trim()
}
