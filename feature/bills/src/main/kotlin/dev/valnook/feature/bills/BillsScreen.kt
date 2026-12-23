package dev.valnook.feature.bills

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.*
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillTotals
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.ReimburseState
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.money.DecimalRules
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the bills page puts in the title bar: search, opened and closed from there. */
data class BillsToolbarState(val searching: Boolean, val toggleSearch: () -> Unit)

/** The bills page: one month of bills by day, with the month's and each day's expense and income. */
/** The bill list; with [scrollTo], opened at that day once its bills are there (from the statistics page). */
@Composable fun BillsScreen(vm: BillsViewModel, onOpen: (Long) -> Unit, onCopy: (Long) -> Unit,
    onToolbar: (BillsToolbarState?) -> Unit = {}, scrollTo: LocalDate? = null, showAccountGroup: Boolean = false,
    unreadRecurringRecorded: Int = 0, recurringIssues: Int = 0,
    onViewRecurring: () -> Unit = {}, onConsumeUnreadRecurring: () -> Unit = {}) {
    val state by vm.state.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    SyncTopBarScrolled(list)
    var scrolled by rememberSaveable { mutableStateOf(scrollTo == null) }
    LaunchedEffect(state.loaded, state.days) {
        if (scrolled || !state.loaded || state.month != scrollTo?.let(java.time.YearMonth::from)) return@LaunchedEffect
        scrolled = true
        // The header comes first, then one item per day, newest first; a day without bills lands on the nearest older one.
        val index = state.days.indexOfFirst { !it.date.isAfter(scrollTo) }.takeIf { it >= 0 } ?: return@LaunchedEffect
        list.animateScrollToItem(index + 1)
    }
    var searching by rememberSaveable { mutableStateOf(state.query.isNotEmpty()) }
    val locale = LocalConfiguration.current.locales[0]
    // Closing the search forgets it, its scope included, so the next one starts from the month on screen.
    val toggle = remember(vm) { { searching = !searching; if (!searching) { vm.setQuery(""); vm.setScope(null) } } }
    DisposableEffect(searching) {
        onToolbar(BillsToolbarState(searching) { toggle() })
        onDispose { onToolbar(null) }
    }
    var sheet by rememberSaveable { mutableStateOf<FilterSheet?>(null) }
    val topSpace = LocalPageTopSpace.current
    val headerHost = LocalGlassTopHeaderHost.current
    val billsList: @Composable (Modifier) -> Unit = { listModifier ->
        LazyColumn(listModifier.testTag("bills-list"), state = list, contentPadding = pageContentPadding(),
            verticalArrangement = Arrangement.spacedBy(Space.md)) {
            item(key = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                    if (searching) {
                        GlassTextField(state.query, vm::setQuery, stringResource(R.string.bill_search_notes),
                            Modifier.fillMaxWidth().testTag("bills-search"))
                        SearchScopeRow(state, vm, locale)
                        if (state.searchCapped) Text(stringResource(R.string.bills_search_capped, SEARCH_LIMIT),
                            Modifier.padding(horizontal = 4.dp).testTag("bills-search-capped"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilterSummary(state, vm)
                    } else {
                        RecurringNotices(recurringIssues, unreadRecurringRecorded, onViewRecurring, onConsumeUnreadRecurring)
                        MonthHeader(state, vm)
                    }
                }
            }
            if (state.loaded && state.days.isEmpty()) item(key = "empty") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    EmptyState(stringResource(when {
                        state.query.isNotBlank() -> R.string.bills_none_found
                        state.filter.active -> R.string.bills_none_filtered
                        else -> R.string.bills_none_this_month
                    }))
                    if (state.filter.active) TextButton(vm::clearFilter, Modifier.testTag("bills-empty-clear")) {
                        Text(stringResource(R.string.bills_filter_clear_all))
                    }
                }
            }
            state.days.forEach { day ->
                item(key = "day-${day.date}") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DayHeader(day, locale, state.base?.code)
                        GlassCard {
                            day.bills.forEachIndexed { index, bill ->
                                BillRow(bill, state.copy(showAccountGroup = showAccountGroup), { onOpen(bill.id) },
                                    { onCopy(bill.id) }, showDivider = index < day.bills.lastIndex)
                            }
                        }
                    }
                }
            }
        }
    }
    if (headerHost != null) {
        headerHost.Register {
            FilterBar(state, vm, { sheet = it },
                Modifier.padding(start = 16.dp, end = 16.dp, top = Space.xs, bottom = Space.sm))
        }
        // Full-height list so bills glide smoothly behind the promoted filter bar and title bar.
        billsList(Modifier.fillMaxSize())
    } else {
        // The filter bar stays above the list, under the title bar, while the list scrolls below it.
        Column(Modifier.fillMaxSize()) {
            FilterBar(state, vm, { sheet = it }, Modifier.pageHeaderBackground(LocalPageHeaderBackground.current)
                .padding(top = topSpace).padding(start = 16.dp, end = 16.dp, top = Space.sm, bottom = Space.xs))
            // The list starts below the bar, not under the title bar.
            CompositionLocalProvider(LocalPageTopSpace provides 0.dp) {
                billsList(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
    when (sheet) {
        FilterSheet.CATEGORY -> {
            val filter = state.filter
            val kind = when (filter.type) {
                BillType.EXPENSE -> BillCategoryKind.EXPENSE
                BillType.INCOME -> BillCategoryKind.INCOME
                else -> filter.categoryId?.let(state.categories::get)?.kind ?: BillCategoryKind.EXPENSE
            }
            CategoryFilterSheet(state.allCategories, filter.categoryId, kind, vm::setCategory) { sheet = null }
        }
        FilterSheet.ACCOUNT -> AccountFilterSheet(state.accountList, state.filter.cashAccountId, vm::setAccount) { sheet = null }
        FilterSheet.TAGS -> TagFilterSheet(state.tagList, state.filter, vm::toggleTag, vm::setUntagged, vm::clearTags) { sheet = null }
        null -> Unit
    }
}

/** The bottom sheets the filter bar opens. */
private enum class FilterSheet { CATEGORY, ACCOUNT, TAGS }

@Composable
private fun RecurringNotices(
    recurringIssues: Int,
    unreadRecurringRecorded: Int,
    onViewRecurring: () -> Unit,
    onConsumeUnreadRecurring: () -> Unit,
) {
    if (recurringIssues > 0) {
        GlassCard(Modifier.fillMaxWidth().testTag("bills-recurring-issues")) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pluralStringResource(R.plurals.recurring_notice_issues, recurringIssues, recurringIssues),
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onViewRecurring) { Text(stringResource(R.string.recurring_notice_view)) }
            }
        }
    }
    if (unreadRecurringRecorded > 0) {
        GlassCard(Modifier.fillMaxWidth().testTag("bills-recurring-recorded")) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pluralStringResource(R.plurals.recurring_notice_recorded, unreadRecurringRecorded, unreadRecurringRecorded),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton({ onConsumeUnreadRecurring(); onViewRecurring() }) {
                    Text(stringResource(R.string.recurring_notice_view))
                }
            }
        }
    }
}

/** The month's expense large, its income and balance small under it, and the month switcher below. */
/** Where the search looks: the month on screen, one chosen month or year, or everywhere. */
@Composable private fun SearchScopeRow(state: BillsState, vm: BillsViewModel, locale: java.util.Locale) {
    var menu by remember { mutableStateOf<String?>(null) }
    val scope = state.scope
    Row(Modifier.fillMaxWidth().bleedHorizontally(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        .testTag("bills-search-scope"), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        FilterChip(scope == null, { vm.setScope(null) }, { Text(stringResource(
            if (state.cycle != null) R.string.bills_scope_current_cycle else R.string.bills_scope_current)) },
            Modifier.testTag("bills-scope-current"))
        Box {
            FilterChip(scope is BillSearchScope.Month, { menu = "month" }, {
                Text((scope as? BillSearchScope.Month)?.let { localMonthLabel(it.month, locale) } ?: stringResource(R.string.bills_scope_month))
            }, Modifier.testTag("bills-scope-month"), trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
            ValnookMenu(menu == "month", { menu = null }) {
                state.months.forEach { month ->
                    ValnookMenuItem(localMonthLabel(month, locale), { vm.setScope(BillSearchScope.Month(month)); menu = null },
                        Modifier.testTag("bills-scope-month-$month"), selected = (scope as? BillSearchScope.Month)?.month == month)
                }
            }
        }
        Box {
            FilterChip(scope is BillSearchScope.Year, { menu = "year" }, {
                Text((scope as? BillSearchScope.Year)?.let { stringResource(R.string.bills_scope_year_value, it.year) }
                    ?: stringResource(R.string.bills_scope_year))
            }, Modifier.testTag("bills-scope-year"), trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
            ValnookMenu(menu == "year", { menu = null }) {
                state.months.map { it.year }.distinct().forEach { year ->
                    ValnookMenuItem(stringResource(R.string.bills_scope_year_value, year),
                        { vm.setScope(BillSearchScope.Year(year)); menu = null }, Modifier.testTag("bills-scope-year-$year"),
                        selected = (scope as? BillSearchScope.Year)?.year == year)
                }
            }
        }
        FilterChip(scope == BillSearchScope.All, { vm.setScope(BillSearchScope.All) }, { Text(stringResource(R.string.bills_scope_all)) },
            Modifier.testTag("bills-scope-all"))
    }
}

private enum class MonthHeaderMode { ALL, EXPENSE, INCOME, TRANSFER }

private data class MonthSummarySnapshot(
    val mode: MonthHeaderMode,
    val totals: BillTotals?,
    val filteredCount: Int?,
)

@Composable private fun MonthHeader(state: BillsState, vm: BillsViewModel) {
    val totals = state.monthTotals
    val base = state.base?.code
    val colors = MaterialTheme.colorScheme
    val mode = when (state.filter.type) {
        null -> MonthHeaderMode.ALL
        BillType.EXPENSE -> MonthHeaderMode.EXPENSE
        BillType.INCOME -> MonthHeaderMode.INCOME
        BillType.TRANSFER -> MonthHeaderMode.TRANSFER
        else -> MonthHeaderMode.EXPENSE
    }
    val snapshot = MonthSummarySnapshot(mode, totals, state.filteredCount)
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("bills-month-summary"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Key by mode so outgoing totals stay intact during the crossfade and month paging updates in place.
        AnimatedContent(
            targetState = snapshot,
            contentKey = { it.mode },
            transitionSpec = {
                (fadeIn(tween(180, easing = FastOutSlowInEasing)) togetherWith
                    fadeOut(tween(120, easing = FastOutSlowInEasing)))
                    .using(SizeTransform(clip = false) { _, _ -> tween(200, easing = FastOutSlowInEasing) })
            },
            label = "bills-month-summary-mode",
        ) { shown ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val showTotals = shown.mode != MonthHeaderMode.TRANSFER
                val incomeOnly = shown.mode == MonthHeaderMode.INCOME
                // With a filter set, the totals count only what it keeps, and say so.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    if (showTotals) Text(
                        stringResource(if (incomeOnly) R.string.bills_month_income else R.string.bills_month_expense),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    shown.filteredCount?.let { count ->
                        StatusTag(pluralStringResource(R.plurals.bills_filtered_count, count, count), TagTone.NEUTRAL,
                            Modifier.testTag("bills-filtered-count"))
                    }
                }
                if (showTotals) {
                    val amount = shown.totals?.let { totalText(if (incomeOnly) it.income else it.expense, base, it) } ?: "—"
                    Text(amount, Modifier.testTag(if (incomeOnly) "bills-month-income" else "bills-month-expense"),
                        style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"), maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                if (shown.mode == MonthHeaderMode.ALL && shown.totals != null) {
                    val palette = LocalGainLossPalette.current
                    val balance = shown.totals.income - shown.totals.expense
                    // A zero stays plain, as a zero balance does.
                    Text(colouredText(R.string.bills_month_income_balance,
                        totalText(shown.totals.income, base, shown.totals) to
                            if (shown.totals.income.signum() > 0) palette.gain else Color.Unspecified,
                        totalText(balance, base, shown.totals) to when (balance.signum()) {
                            1 -> palette.gain; -1 -> palette.loss; else -> Color.Unspecified }),
                        Modifier.testTag("bills-month-income-balance"), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant)
                }
            }
        }
        if (totals?.partial == true) Text(stringResource(R.string.bills_totals_partial), style = MaterialTheme.typography.bodySmall,
            color = colors.error)
        FilterSummary(state, vm)
        val cycle = state.cycle
        val profile = state.cycleProfile
        if (cycle == null || profile == null) MonthPager(state.month, vm::setMonth, horizontalArrangement = Arrangement.Start,
            label = { m, l -> localMonthLabel(m, l) })
        else {
            // Cycles page by their statement month, named by their days as the card's own page names them.
            val label = cycleLabel(state)
            MonthPager(cycle.month, vm::setCycle, horizontalArrangement = Arrangement.Start) { month, _ ->
                label(CreditBillingCalendar.cycle(month, profile))
            }
        }
    }
}

/** A cycle's days, "11/8–12/7", and the one holding today marked as this cycle. */
@Composable private fun cycleLabel(state: BillsState): (CreditCycle) -> String {
    val locale = LocalConfiguration.current.locales[0]
    val today = LocalDate.now(dev.valnook.designsystem.LocalLedgerZone.current)
    val current = state.currentCycle
    val currentLabel = current?.let { stringResource(R.string.bills_cycle_this_one, cycleRangeLabel(it, locale, today)) }
    return { cycle -> if (cycle == current && currentLabel != null) currentLabel else cycleRangeLabel(cycle, locale, today) }
}

/** The string [id] with each argument in its own colour; the words around them keep the text's colour. */
@Composable internal fun colouredText(id: Int, vararg args: Pair<String, Color>): AnnotatedString {
    val template = stringResource(id, *args.indices.map { "\u0000$it\u0000" }.toTypedArray())
    return buildAnnotatedString {
        var start = 0
        PLACEHOLDER.findAll(template).forEach { match ->
            append(template.substring(start, match.range.first))
            val (text, color) = args[match.groupValues[1].toInt()]
            withStyle(SpanStyle(color = color)) { append(text) }
            start = match.range.last + 1
        }
        append(template.substring(start))
    }
}

private val PLACEHOLDER = Regex("\u0000(\\d+)\u0000")

internal fun totalText(value: java.math.BigDecimal, base: String?, totals: BillTotals): String =
    (if (totals.converted) "≈ " else "") + DecimalRules.format_display(value, value.scale()) + (base?.let { " $it" } ?: "")

@Composable internal fun DayHeader(day: BillDay, locale: java.util.Locale, base: String?) {
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdEEE")
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("bills-day-${day.date}"),
        verticalAlignment = Alignment.CenterVertically) {
        Text(day.date.format(DateTimeFormatter.ofPattern(pattern, locale)), Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val palette = LocalGainLossPalette.current
        val parts = listOfNotNull(
            day.totals.expense.takeIf { it.signum() != 0 }?.let {
                colouredText(R.string.bills_day_expense, totalText(it, base, day.totals) to palette.loss) },
            day.totals.income.takeIf { it.signum() != 0 }?.let {
                colouredText(R.string.bills_day_income, totalText(it, base, day.totals) to palette.gain) })
        if (parts.isNotEmpty()) Text(buildAnnotatedString {
            parts.forEachIndexed { index, part -> if (index > 0) append("  "); append(part) }
        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One bill: its category (or transfer) icon, title, details and the amount its own account moved. The note leads
 * when there is one, with the category ("food-lunch") or the transfer under it; otherwise the category is the title.
 * With [showNet], an expense that had money back also says what it still costs.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun BillRow(bill: Bill, state: BillsState, onOpen: () -> Unit, onCopy: () -> Unit, showDivider: Boolean,
    showNet: Boolean = false) {
    val category = bill.categoryId?.let(state.categories::get)
    val sub = bill.subCategoryId?.let(state.categories::get)
    val shownCategory = sub ?: category
    val transfer = bill.type == BillType.TRANSFER
    val kind = if (transfer) transferTitle(bill, state.accounts, state.showAccountGroup)
        else if (category != null && sub != null) categoryName(category) + "-" + categoryName(sub) else categoryName(shownCategory)
    val note = bill.note.takeIf { it.isNotBlank() }
    // A refund or reimbursement is named after its bill: "Refund · that bill's note", or its category without one.
    val title = if (bill.isSettlement) stringResource(R.string.bill_settlement_title, stringResource(typeLabel(bill.type)),
        bill.parentNote?.takeIf { it.isNotBlank() } ?: kind) else note ?: kind
    val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
    val time = Instant.ofEpochMilli(bill.occurredAtMs).atZone(ledgerZone)
    // Keep the account on its own line so long names and group prefixes never crowd out time or category.
    val details = listOfNotNull(
        time.toLocalTime().format(rememberClockFormatter()),
        if (!transfer && note != null && !bill.isSettlement) kind else null)
    val accountLine = when {
        !transfer -> sideName(bill.cashAccountId, state.accounts, false, "", bill.accountDeleted, showGroup = state.showAccountGroup)
        note != null -> kind
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    // Refunds and reimbursements are neither income nor expense; what they take off their bill shows on it.
    val counted = transfer || bill.isSettlement || bill.counted
    val future = time.toLocalDate().isAfter(LocalDate.now(ledgerZone))
    val settled = bill.refundedMinor + bill.reimbursedMinor
    // Everything came back: the bill no longer costs anything, so it greys out.
    val spent = bill.type == BillType.EXPENSE && settled > 0 && bill.remainingMinor <= 0
    val tags = billTags(bill, state.tags)
    Column(Modifier.fillMaxWidth().combinedClickable(role = Role.Button, onClick = onOpen,
        onLongClick = if (bill.isSettlement) null else onCopy).alpha(if (spent) 0.5f else 1f)
        .testTag("bill-row-${bill.id}")) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.md)) {
            if (transfer) CategoryIcon(if (bill.transferKind == TransferKind.INTERNAL) "repeat" else "globe", "grey", size = 38.dp)
            else CategoryIcon(shownCategory?.iconKey ?: "circle-question", shownCategory?.colorKey ?: "grey", size = 38.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // Tags and the number of pictures follow the title, which gives way first when space runs out.
                TitleLine(title, tags.map { TagPillItem(it.name, it.colorKey) }, Modifier.testTag("bill-row-title-${bill.id}"),
                    images = if (bill.imageCount == 0 && bill.recurringId == null) null else ({
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (bill.recurringId != null) {
                                FaIcon(FaIcons.repeat, stringResource(R.string.recurring_icon_desc),
                                    Modifier.size(11.dp).testTag("bill-row-recurring-${bill.id}"),
                                    tint = colors.onSurfaceVariant)
                            }
                            if (bill.imageCount > 0) {
                                Row(Modifier.testTag("bill-row-images-${bill.id}"),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    FaIcon(dev.valnook.designsystem.BillIcons.resource("paperclip"), null, Modifier.size(11.dp),
                                        tint = colors.onSurfaceVariant)
                                    Text("${bill.imageCount}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                }
                            }
                        }
                    }),
                    maxTitleLines = if (transfer && note == null) 2 else 1)
                Text(details.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (accountLine != null) Text(accountLine, Modifier.testTag("bill-row-account-${bill.id}"), maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val amount = if (transfer && bill.transferKind == TransferKind.INTERNAL) plainAmount(bill.shownMinor, bill.shownFractionDigits)
                    else signedAmount(bill.shownMinor, bill.shownFractionDigits, bill.isOutflow)
                val palette = LocalGainLossPalette.current
                // Income in the gain colour and expense in the loss colour; transfers and uncounted bills stay plain.
                Text("$amount ${bill.shownCurrencyCode}", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = when {
                        !counted -> colors.onSurfaceVariant
                        transfer || bill.isSettlement -> colors.onSurface
                        bill.isOutflow -> palette.loss
                        else -> palette.gain
                    })
                val digits = bill.currency.fraction_digits
                // What the discount saved, right under the amount; with its currency when that is not the amount's.
                if (bill.discountMinor > 0) Text(stringResource(R.string.bill_discount_tag, plainAmount(bill.discountMinor, digits) +
                    if (bill.currency.code != bill.shownCurrencyCode) " ${bill.currency.code}" else ""),
                    Modifier.testTag("bill-row-discount-${bill.id}"),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = palette.gain)
                val marks = listOfNotNull(
                    if (!counted) stringResource(R.string.bill_not_counted) else null,
                    if (bill.refundedMinor > 0) stringResource(R.string.bill_refunded_tag, plainAmount(bill.refundedMinor, digits)) else null,
                    if (bill.reimbursedMinor > 0) stringResource(R.string.bill_reimbursed_tag, plainAmount(bill.reimbursedMinor, digits)) else null,
                    if (showNet && settled > 0 && bill.type == BillType.EXPENSE)
                        stringResource(R.string.bill_net_tag, plainAmount(bill.remainingMinor.coerceAtLeast(0), digits)) else null,
                    when (bill.reimburseState) {
                        ReimburseState.PENDING, ReimburseState.PARTIAL ->
                            stringResource(R.string.bill_pending_tag, plainAmount(bill.remainingMinor, digits))
                        ReimburseState.WAIVED -> stringResource(R.string.bill_waived_tag)
                        else -> null
                    },
                    if (future) stringResource(R.string.bill_future) else null)
                if (marks.isNotEmpty()) Text(marks.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
        // The tags are read after the rest of the row, by name; the pills themselves are silent. Takes no room.
        if (tags.isNotEmpty()) {
            val label = stringResource(R.string.bill_row_tags, tags.joinToString(stringResource(R.string.bill_tag_separator)) { it.name })
            Box(Modifier.semantics { text = AnnotatedString(label) })
        }
        if (showDivider) FormDivider()
    }
}

/** A bill's tags in the tags' own order; ones not known (yet) are left out. */
internal fun billTags(bill: Bill, tags: Map<Long, BillTag>): List<BillTag> =
    bill.tagIds.mapNotNull(tags::get).sortedWith(compareBy({ it.sortOrder }, { it.id }))

/**
 * A row's first line: the title, then the tags, then [images]. The tags take what a whole title leaves, and when the
 * title would be cut short, half the line: the title gives way first, until the tags have that half. The picture count
 * is always whole. No tags leave the line as it was without them.
 */
@Composable private fun TitleLine(title: String, tags: List<TagPillItem>, modifier: Modifier,
    images: (@Composable () -> Unit)?, maxTitleLines: Int = 1) {
    androidx.compose.ui.layout.Layout(content = {
        Text(title, Modifier.layoutId("title"), maxLines = maxTitleLines, overflow = TextOverflow.Ellipsis)
        if (tags.isNotEmpty()) TagPillRow(tags, null, Modifier.layoutId("tags"))
        if (images != null) Box(Modifier.layoutId("images")) { images() }
    }, modifier) { measurables, constraints ->
        val gap = 4.dp.roundToPx()
        val max = constraints.maxWidth
        fun part(id: String) = measurables.firstOrNull { it.layoutId == id }
        val pictures = part("images")?.measure(Constraints())
        val title = part("title")!!
        val leftByTitle = max - title.maxIntrinsicWidth(Constraints.Infinity) - gap - (pictures?.let { it.width + gap } ?: 0)
        val pills = part("tags")?.measure(Constraints(maxWidth = maxOf(max / 2, leftByTitle)))
        val after = listOfNotNull(pills, pictures).sumOf { it.width + gap }
        val name = title.measure(Constraints(maxWidth = (max - after).coerceAtLeast(0)))
        val height = maxOf(name.height, pills?.height ?: 0, pictures?.height ?: 0)
        layout((name.width + after).coerceAtMost(max), height) {
            var x = 0
            listOfNotNull(name, pills, pictures).forEach { it.placeRelative(x, (height - it.height) / 2); x += it.width + gap }
        }
    }
}

/** What each set filter is called, for its chip and the summary; null where that filter is not set. */
internal data class FilterLabels(val category: String?, val account: String?, val cycle: String?, val counted: String?,
    val tags: String? = null) {
    /**
     * The set filters in a line, or null when none is set. The type is never in it: the type control above the list
     * already shows it.
     */
    fun summary(): String? = listOfNotNull(category, account, tags, cycle, counted).joinToString(" · ").ifEmpty { null }
}

@Composable private fun filterLabels(state: BillsState): FilterLabels {
    val filter = state.filter
    val english = englishNames()
    val missing = categoryName(null)
    val expense = stringResource(R.string.bill_expense)
    val income = stringResource(R.string.bill_income)
    val category = filter.categoryId?.let { id ->
        state.categories[id]?.let { categoryFilterLabel(it, state.allCategories, { c -> c.name(english).ifEmpty { missing } },
            { kind -> if (kind == BillCategoryKind.EXPENSE) expense else income }) } ?: missing
    }
    val cycle = state.cycle?.let(cycleLabel(state))
    // The first tag looked for by name, in the tags' order, and how many more.
    val picked = state.tagList.filter { it.id in filter.tagIds }
    val tags = when {
        filter.untagged -> stringResource(R.string.bills_filter_untagged)
        picked.isEmpty() -> null
        picked.size == 1 -> "#" + picked[0].name
        else -> stringResource(R.string.bills_filter_tags_more, picked[0].name, picked.size - 1)
    }
    return FilterLabels(category,
        filter.cashAccountId?.let { state.accounts[it]?.label() ?: stringResource(R.string.bills_filter_account) }, cycle,
        filter.counted?.let { stringResource(if (it) R.string.bills_filter_counted_yes_chip else R.string.bills_filter_counted_no_chip) },
        tags)
}

/** The type picker's choices; "all" stands for no type filter. */
private enum class TypeChoice(val type: BillType?) { ALL(null), EXPENSE(BillType.EXPENSE), INCOME(BillType.INCOME), TRANSFER(BillType.TRANSFER) }

/**
 * The filters, in two rows: the type, picked in one tap; then category, account and tags (each in a sheet), the billing
 * cycle while the account is a credit card with a statement day, and whether bills are counted in income and expense.
 * A transfer has no category, so that chip is off for one.
 */
@Composable private fun FilterBar(state: BillsState, vm: BillsViewModel, onSheet: (FilterSheet) -> Unit, modifier: Modifier) {
    val filter = state.filter
    val labels = filterLabels(state)
    val topBackdrop = LocalTopBarBackdrop.current
    Column(modifier.fillMaxWidth().testTag("bills-filter-bar"), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        if (topBackdrop != null) {
            val capsuleShape = RoundedCornerShape(50)
            GlassSurface(Modifier.fillMaxWidth(), shape = capsuleShape, backdrop = topBackdrop, clipContent = false) {
                CapsuleChoiceRow(TypeChoice.entries, TypeChoice.entries.first { it.type == filter.type }, { vm.setType(it.type) },
                    Modifier.fillMaxWidth(), optionModifier = { Modifier.testTag("bills-type-${it.name}") }, controlHeight = 40.dp,
                    containerColor = Color.Transparent, indicatorInset = 3.dp, draggable = true) {
                    Text(it.type?.let { type -> stringResource(typeLabel(type)) } ?: stringResource(R.string.bills_filter_all))
                }
            }
        } else {
            CapsuleChoiceRow(TypeChoice.entries, TypeChoice.entries.first { it.type == filter.type }, { vm.setType(it.type) },
                Modifier.fillMaxWidth(), optionModifier = { Modifier.testTag("bills-type-${it.name}") }, controlHeight = 40.dp) {
                Text(it.type?.let { type -> stringResource(typeLabel(type)) } ?: stringResource(R.string.bills_filter_all))
            }
        }
        // Out to the screen edges, so a chip scrolls off the edge instead of being cut at the page padding.
        Row(Modifier.fillMaxWidth().bleedHorizontally(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            FilterSheetChip(stringResource(R.string.bills_filter_category), labels.category, "bills-filter-category",
                enabled = filter.type != BillType.TRANSFER) { onSheet(FilterSheet.CATEGORY) }
            FilterSheetChip(stringResource(R.string.bills_filter_account), labels.account, "bills-filter-account") {
                onSheet(FilterSheet.ACCOUNT)
            }
            FilterSheetChip(stringResource(R.string.bill_tags), labels.tags, "bills-filter-tags") { onSheet(FilterSheet.TAGS) }
            // A credit card with a statement day can be read by billing cycle instead of by month.
            if (state.cycleProfile != null) {
                val label = cycleLabel(state)
                FilterMenu(stringResource(R.string.bills_filter_cycle), labels.cycle,
                    listOf<CreditCycle?>(null) + state.cycles, state.cycle,
                    { cycle -> cycle?.let(label) ?: stringResource(R.string.bills_cycle_by_month) },
                    { vm.setCycle(it?.month) }, "bills-filter-cycle")
            }
            FilterMenu(stringResource(R.string.bills_filter_counted), labels.counted,
                listOf(null, true, false), filter.counted, { value -> stringResource(when (value) {
                    true -> R.string.bills_filter_counted_yes; false -> R.string.bills_filter_counted_no; else -> R.string.bills_filter_all }) },
                vm::setCounted, "bills-filter-counted")
        }
    }
}

/** While a filter besides the type is set: what it keeps, in a line, and a way to clear them all. */
@Composable private fun FilterSummary(state: BillsState, vm: BillsViewModel) {
    val summary = filterLabels(state).summary() ?: return
    Row(Modifier.fillMaxWidth().testTag("bills-filter-summary"), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.bills_filter_summary, summary), Modifier.weight(1f).testTag("bills-filter-summary-text"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
        TextButton(vm::clearFilter, Modifier.testTag("bills-filter-clear")) {
            FaIcon(FaIcons.xmark, null, Modifier.size(12.dp))
            Spacer(Modifier.width(Space.xs))
            Text(stringResource(R.string.bills_filter_clear))
        }
    }
}

@Composable private fun glassFilterChipColors(): SelectableChipColors {
    if (LocalTopBarBackdrop.current == null) return FilterChipDefaults.filterChipColors()
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    return FilterChipDefaults.filterChipColors(
        containerColor = colors.surfaceContainerLow.copy(alpha = if (dark) 0.78f else 0.86f),
        selectedContainerColor = colors.secondaryContainer.copy(alpha = if (dark) 0.88f else 0.94f),
    )
}

/** A filter chip that opens a sheet: its [label] until set, then what is chosen ([value]). */
@Composable private fun FilterSheetChip(label: String, value: String?, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    FilterChip(value != null, onClick, { Text(value ?: label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        Modifier.widthIn(max = 200.dp).testTag(tag), enabled = enabled, colors = glassFilterChipColors(),
        trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
}

internal fun typeLabel(type: BillType): Int = when (type) {
    BillType.EXPENSE -> R.string.bill_expense
    BillType.INCOME -> R.string.bill_income
    BillType.TRANSFER -> R.string.bill_transfer
    BillType.REFUND -> R.string.bill_refund
    BillType.REIMBURSEMENT -> R.string.bill_reimbursement
}

/**
 * A filter chip with a short menu of [options], [selected] checked: its [label] until set, then what is chosen
 * ([value]).
 */
@Composable private fun <T> FilterMenu(label: String, value: String?, options: List<T>, selected: T,
    optionLabel: @Composable (T) -> String, onSelect: (T) -> Unit, tag: String) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(value != null, { open = true }, { Text(value ?: label, maxLines = 1,
            overflow = TextOverflow.Ellipsis) }, Modifier.widthIn(max = 200.dp).testTag(tag), colors = glassFilterChipColors(),
            trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
        ValnookMenu(open, { open = false }) {
            options.forEach { option ->
                ValnookMenuItem(optionLabel(option), { onSelect(option); open = false }, selected = option == selected)
            }
        }
    }
}
