package dev.valnook.feature.bills

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.valnook.designsystem.*
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.BillAccountChoice
import dev.valnook.domain.repository.BillCounter
import dev.valnook.domain.repository.BillRepository
import kotlinx.coroutines.flow.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth

data class BillTagStatsState(
    val scope: BillSearchScope,
    val loaded: Boolean = false,
    val tag: BillTag? = null,
    /** The tag was deleted or merged away while the page was open. */
    val missing: Boolean = false,
    val base: Currency? = null,
    val totals: BillTotals? = null,
    /** Bills counted in [totals]; transfers and bills left out of income and expense are listed only. */
    val counted: Int = 0,
    /** The expense by category. */
    val shares: List<BillShare> = emptyList(),
    val days: List<BillDay> = emptyList(),
    val categories: Map<Long, BillCategory> = emptyMap(),
    val accounts: Map<Long, BillAccountChoice> = emptyMap(),
    val tags: Map<Long, BillTag> = emptyMap(),
)

/**
 * One tag's bills over a month, a year or everything ([BillSearchScope]), counted as the bill list counts them.
 * Expense and income together: a tag is not of either kind.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BillTagStatsViewModel(
    val tagId: Long,
    bills: BillRepository,
    settings: Flow<AppSettings>,
    fx: Flow<FxContext>,
    private val clock: Clock,
    private val saved: SavedStateHandle,
    initialScope: BillSearchScope,
    private val ledgerZone: StateFlow<java.time.ZoneId> = MutableStateFlow(clock.zone),
) : ViewModel() {
    private val scope = MutableStateFlow(BillSearchScope.decode(saved.get<String>("tag-scope")) ?: initialScope)
    private val counter = BillCounter(bills, settings, fx) { clock.zone }

    private fun start(day: LocalDate, zone: java.time.ZoneId) = day.atStartOfDay(zone).toInstant().toEpochMilli()

    val state: StateFlow<BillTagStatsState> = combine(
        combine(scope, ledgerZone) { s, z -> s to z }.flatMapLatest { (s, z) ->
            val (from, until) = when (s) {
                is BillSearchScope.Month -> start(s.month.atDay(1), z) to start(s.month.plusMonths(1).atDay(1), z)
                is BillSearchScope.Year -> start(LocalDate.of(s.year, 1, 1), z) to start(LocalDate.of(s.year + 1, 1, 1), z)
                BillSearchScope.All -> null to null
            }
            bills.observeTagged(tagId, from, until).flatMapLatest { counter.observe(it) }.map { s to it }
        },
        bills.observeCategories(), bills.observeAccountChoices(), bills.observeTags(),
    ) { (s, counting), categories, accounts, tags ->
        val days = counting.bills.groupBy(counting::dateOf).map { (date, list) -> BillDay(date, list, counting.totals(list)) }
            .sortedByDescending { it.date }
        val counted = listOf(BillType.EXPENSE, BillType.INCOME).sumOf { type -> counting.shares(type) { null }.sumOf { it.count } }
        BillTagStatsState(s, true, tags.firstOrNull { it.id == tagId }, tags.none { it.id == tagId }, counting.base,
            counting.totals(), counted, counting.shares(BillType.EXPENSE) { it.categoryId }, days,
            categories.associateBy { it.id }, accounts.associateBy { it.cashAccountId }, tags.associateBy { it.id })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BillTagStatsState(scope.value))

    fun setScope(value: BillSearchScope) { scope.value = value; saved["tag-scope"] = value.encode() }

    /** Switches between month, year and everything, staying on the month or year shown where it can. */
    fun setKind(kind: TagScopeKind) {
        val now = YearMonth.now(clock)
        setScope(when (kind) {
            TagScopeKind.MONTH -> when (val s = scope.value) {
                is BillSearchScope.Month -> s
                is BillSearchScope.Year -> BillSearchScope.Month(if (s.year == now.year) now else YearMonth.of(s.year, 12))
                BillSearchScope.All -> BillSearchScope.Month(now)
            }
            TagScopeKind.YEAR -> BillSearchScope.Year((scope.value as? BillSearchScope.Month)?.month?.year
                ?: (scope.value as? BillSearchScope.Year)?.year ?: now.year)
            TagScopeKind.ALL -> BillSearchScope.All
        })
    }
}

enum class TagScopeKind { MONTH, YEAR, ALL }

/**
 * A tag's page: its expense, with income and the balance under it when there is income; the expense by category;
 * and its bills by day, transfers and bills left out of income and expense listed but not counted. [onOpen] opens a
 * bill.
 */
@Composable fun BillTagStatsScreen(vm: BillTagStatsViewModel, onOpen: (Long) -> Unit, showAccountGroup: Boolean = false) {
    val state by vm.state.collectAsStateWithLifecycle()
    if (!state.loaded) { PageLoading(); return }
    if (state.missing) { PageMessage(stringResource(R.string.tag_stats_missing)); return }
    val tag = state.tag ?: return
    val locale = LocalConfiguration.current.locales[0]
    val currentMonth = (state.scope as? BillSearchScope.Month)?.month
        ?: YearMonth.now(dev.valnook.designsystem.LocalLedgerZone.current)
    val rows = BillsState(currentMonth, "", BillFilter(),
        categories = state.categories, accounts = state.accounts, tags = state.tags, base = state.base, loaded = true,
        showAccountGroup = showAccountGroup)
    LazyColumn(Modifier.fillMaxSize().testTag("bill-tag-stats"), contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        item("header") { TagStatsHeader(tag, state, vm) }
        if (state.shares.isNotEmpty()) item("categories") {
            val total = state.shares.fold(BigDecimal.ZERO) { sum, share -> sum + share.value }
            val largest = state.shares.first().value
            val digits = state.base?.fraction_digits ?: 2
            GlassCard {
                Column(Modifier.fillMaxWidth().padding(Space.cardInset).testTag("bill-tag-stats-categories"),
                    verticalArrangement = Arrangement.spacedBy(Space.md)) {
                    Text(stringResource(R.string.stats_by_category), style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.shares.forEach { share ->
                        val category = share.categoryId?.let(state.categories::get)
                        ShareLine(categoryName(category), DecimalRules.format_display(share.value.setScale(digits,
                            RoundingMode.HALF_UP), digits), shareFraction(share.value, largest),
                            billColor(category?.colorKey ?: "grey"), Modifier.testTag("bill-tag-stats-category-${share.categoryId ?: "none"}"),
                            pluralStringResource(R.plurals.stats_bill_count, share.count, share.count) + " · " +
                                percentText(share.value, total))
                    }
                }
            }
        }
        if (state.days.isEmpty()) item("empty") { EmptyState(stringResource(R.string.tag_stats_empty)) }
        state.days.forEach { day ->
            item("day-${day.date}") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayHeader(day, locale, state.base?.code)
                    GlassCard {
                        day.bills.forEachIndexed { index, bill ->
                            BillRow(bill, rows, { onOpen(bill.id) }, { onOpen(bill.id) },
                                showDivider = index < day.bills.lastIndex, showNet = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun TagStatsHeader(tag: BillTag, state: BillTagStatsState, vm: BillTagStatsViewModel) {
    val base = state.base?.code
    val palette = LocalGainLossPalette.current
    val colors = MaterialTheme.colorScheme
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                TagColorDot(tag.colorKey)
                Text("#" + tag.name, Modifier.weight(1f).testTag("bill-tag-stats-name"), style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val kind = when (state.scope) {
                is BillSearchScope.Month -> TagScopeKind.MONTH
                is BillSearchScope.Year -> TagScopeKind.YEAR
                BillSearchScope.All -> TagScopeKind.ALL
            }
            CapsuleChoiceRow(TagScopeKind.entries, kind, vm::setKind, Modifier.fillMaxWidth().padding(vertical = Space.xs),
                optionModifier = { Modifier.testTag("bill-tag-stats-scope-${it.name}") }) {
                Text(stringResource(when (it) {
                    TagScopeKind.MONTH -> R.string.bills_scope_month
                    TagScopeKind.YEAR -> R.string.bills_scope_year
                    TagScopeKind.ALL -> R.string.bills_scope_all
                }))
            }
            when (val scope = state.scope) {
                is BillSearchScope.Month -> MonthPager(scope.month, { vm.setScope(BillSearchScope.Month(it)) },
                    horizontalArrangement = Arrangement.Start, label = { m, l -> localMonthLabel(m, l) })
                is BillSearchScope.Year -> YearPager(scope.year, { vm.setScope(BillSearchScope.Year(it)) },
                    stringResource(R.string.bills_scope_year_value, scope.year), horizontalArrangement = Arrangement.Start)
                BillSearchScope.All -> Unit
            }
            val totals = state.totals
            Text(stringResource(R.string.tag_stats_expense), Modifier.padding(top = Space.sm),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            Text(totals?.let { totalText(it.expense, base, it) } ?: "—", Modifier.testTag("bill-tag-stats-expense"),
                style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            // Income only where there is some; the balance with it.
            if (totals != null && totals.income.signum() != 0) Text(colouredText(R.string.bills_month_income_balance,
                totalText(totals.income, base, totals) to Color.Unspecified,
                totalText(totals.balance, base, totals) to when (totals.balance.signum()) {
                    1 -> palette.gain; -1 -> palette.loss; else -> Color.Unspecified }),
                Modifier.testTag("bill-tag-stats-income"), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            Text(pluralStringResource(R.plurals.stats_bill_count, state.counted, state.counted),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (totals?.partial == true) Text(stringResource(R.string.bills_totals_partial),
                style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
    }
}
