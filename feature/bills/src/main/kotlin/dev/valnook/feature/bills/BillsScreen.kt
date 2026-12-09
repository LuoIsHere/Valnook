package dev.valnook.feature.bills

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Color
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
    onToolbar: (BillsToolbarState?) -> Unit = {}, scrollTo: LocalDate? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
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
    LazyColumn(Modifier.fillMaxSize().testTag("bills-list"), state = list, contentPadding = pageContentPadding(),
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
                } else MonthHeader(state, vm)
                FilterRow(state, vm)
            }
        }
        if (state.loaded && state.days.isEmpty()) item(key = "empty") {
            EmptyState(stringResource(when {
                state.query.isNotBlank() -> R.string.bills_none_found
                state.filter.active -> R.string.bills_none_filtered
                else -> R.string.bills_none_this_month
            }))
        }
        state.days.forEach { day ->
            item(key = "day-${day.date}") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayHeader(day, locale, state.base?.code)
                    GlassCard {
                        day.bills.forEachIndexed { index, bill ->
                            BillRow(bill, state, { onOpen(bill.id) }, { onCopy(bill.id) }, showDivider = index < day.bills.lastIndex)
                        }
                    }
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
            DropdownMenu(menu == "month", { menu = null }) {
                state.months.forEach { month ->
                    DropdownMenuItem({ Text(localMonthLabel(month, locale)) }, { vm.setScope(BillSearchScope.Month(month)); menu = null },
                        Modifier.testTag("bills-scope-month-$month"))
                }
            }
        }
        Box {
            FilterChip(scope is BillSearchScope.Year, { menu = "year" }, {
                Text((scope as? BillSearchScope.Year)?.let { stringResource(R.string.bills_scope_year_value, it.year) }
                    ?: stringResource(R.string.bills_scope_year))
            }, Modifier.testTag("bills-scope-year"), trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
            DropdownMenu(menu == "year", { menu = null }) {
                state.months.map { it.year }.distinct().forEach { year ->
                    DropdownMenuItem({ Text(stringResource(R.string.bills_scope_year_value, year)) },
                        { vm.setScope(BillSearchScope.Year(year)); menu = null }, Modifier.testTag("bills-scope-year-$year"))
                }
            }
        }
        FilterChip(scope == BillSearchScope.All, { vm.setScope(BillSearchScope.All) }, { Text(stringResource(R.string.bills_scope_all)) },
            Modifier.testTag("bills-scope-all"))
    }
}

@Composable private fun MonthHeader(state: BillsState, vm: BillsViewModel) {
    val totals = state.monthTotals
    val base = state.base?.code
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("bills-month-summary"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // With a filter set, the totals count only what it keeps, and say so.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(stringResource(R.string.bills_month_expense), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            state.filteredCount?.let { count ->
                StatusTag(pluralStringResource(R.plurals.bills_filtered_count, count, count), TagTone.NEUTRAL,
                    Modifier.testTag("bills-filtered-count"))
            }
        }
        Text(totals?.let { totalText(it.expense, base, it) } ?: "—", Modifier.testTag("bills-month-expense"),
            style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        if (totals != null) {
            val palette = LocalGainLossPalette.current
            val balance = totals.income - totals.expense
            // A zero stays plain, as a zero balance does.
            Text(colouredText(R.string.bills_month_income_balance, totalText(totals.income, base, totals) to
                if (totals.income.signum() > 0) palette.gain else Color.Unspecified,
                totalText(balance, base, totals) to when (balance.signum()) {
                    1 -> palette.gain; -1 -> palette.loss; else -> Color.Unspecified }),
                Modifier.testTag("bills-month-income-balance"), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
        }
        if (totals?.partial == true) Text(stringResource(R.string.bills_totals_partial), style = MaterialTheme.typography.bodySmall,
            color = colors.error)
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
    val today = LocalDate.now()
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
    val kind = if (transfer) transferTitle(bill, state.accounts)
        else if (category != null && sub != null) categoryName(category) + "-" + categoryName(sub) else categoryName(shownCategory)
    val note = bill.note.takeIf { it.isNotBlank() }
    // A refund or reimbursement is named after its bill: "Refund · that bill's note", or its category without one.
    val title = if (bill.isSettlement) stringResource(R.string.bill_settlement_title, stringResource(typeLabel(bill.type)),
        bill.parentNote?.takeIf { it.isNotBlank() } ?: kind) else note ?: kind
    val time = Instant.ofEpochMilli(bill.occurredAtMs).atZone(ZoneId.systemDefault())
    // The time leads, so a long account name cannot push it out of the row.
    val details = listOfNotNull(
        time.toLocalTime().format(rememberClockFormatter()),
        if (note != null && !bill.isSettlement) kind else null,
        if (transfer) null else sideName(bill.cashAccountId, state.accounts, false, "", bill.accountDeleted))
    val colors = MaterialTheme.colorScheme
    // Refunds and reimbursements are neither income nor expense; what they take off their bill shows on it.
    val counted = transfer || bill.isSettlement || bill.counted
    val future = time.toLocalDate().isAfter(LocalDate.now())
    val settled = bill.refundedMinor + bill.reimbursedMinor
    // Everything came back: the bill no longer costs anything, so it greys out.
    val spent = bill.type == BillType.EXPENSE && settled > 0 && bill.remainingMinor <= 0
    Column(Modifier.fillMaxWidth().combinedClickable(role = Role.Button, onClick = onOpen,
        onLongClick = if (bill.isSettlement) null else onCopy).alpha(if (spent) 0.5f else 1f)
        .testTag("bill-row-${bill.id}")) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.md)) {
            if (transfer) CategoryIcon(if (bill.transferKind == TransferKind.INTERNAL) "repeat" else "globe", "grey", size = 38.dp)
            else CategoryIcon(shownCategory?.iconKey ?: "circle-question", shownCategory?.colorKey ?: "grey", size = 38.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // A bill with pictures shows how many beside its title, which gives way first when space runs out.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (bill.imageCount > 0) Row(Modifier.testTag("bill-row-images-${bill.id}"),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        FaIcon(dev.valnook.designsystem.BillIcons.resource("paperclip"), null, Modifier.size(11.dp), tint = colors.onSurfaceVariant)
                        Text("${bill.imageCount}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
                Text(details.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
                val tags = listOfNotNull(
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
                if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
        if (showDivider) FormDivider()
    }
}

@Composable private fun FilterRow(state: BillsState, vm: BillsViewModel) {
    val filter = state.filter
    // Out to the screen edges, so a chip scrolls off the edge instead of being cut at the page padding.
    Row(Modifier.fillMaxWidth().bleedHorizontally(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        FilterMenu(stringResource(R.string.bills_filter_type), filter.type?.let { stringResource(typeLabel(it)) },
            listOf<BillType?>(null, BillType.EXPENSE, BillType.INCOME, BillType.TRANSFER),
            { it?.let { type -> stringResource(typeLabel(type)) } ?: stringResource(R.string.bills_filter_all) },
            vm::setType, "bills-filter-type")
        val categories = state.allCategories.filter { !it.hidden || it.id == filter.categoryId }
        FilterMenu(stringResource(R.string.bills_filter_category), filter.categoryId?.let { categoryName(state.categories[it]) },
            listOf<Long?>(null) + categories.map { it.id },
            { id -> id?.let { key -> state.categories[key]?.let { c ->
                (c.parentId?.let { p -> categoryName(state.categories[p]) + " › " } ?: "") + categoryName(c) } }
                ?: stringResource(R.string.bills_filter_all) },
            vm::setCategory, "bills-filter-category")
        FilterMenu(stringResource(R.string.bills_filter_account), filter.cashAccountId?.let { state.accounts[it]?.label() },
            listOf<Long?>(null) + state.accountList.map { it.cashAccountId },
            { id -> id?.let { state.accounts[it]?.label() } ?: stringResource(R.string.bills_filter_all) },
            vm::setAccount, "bills-filter-account")
        // A credit card with a statement day can be read by billing cycle instead of by month.
        if (state.cycleProfile != null) {
            val label = cycleLabel(state)
            FilterMenu(stringResource(R.string.bills_filter_cycle), state.cycle?.let(label),
                listOf<CreditCycle?>(null) + state.cycles,
                { cycle -> cycle?.let(label) ?: stringResource(R.string.bills_cycle_by_month) },
                { vm.setCycle(it?.month) }, "bills-filter-cycle")
        }
        FilterMenu(stringResource(R.string.bills_filter_counted), filter.counted?.let {
            stringResource(if (it) R.string.bills_filter_counted_yes else R.string.bills_filter_counted_no) },
            listOf(null, true, false), { value -> stringResource(when (value) {
                true -> R.string.bills_filter_counted_yes; false -> R.string.bills_filter_counted_no; else -> R.string.bills_filter_all }) },
            vm::setCounted, "bills-filter-counted")
        if (filter.active) TextButton(vm::clearFilter, Modifier.testTag("bills-filter-clear")) {
            Text(stringResource(R.string.bills_filter_clear))
        }
    }
}

internal fun typeLabel(type: BillType): Int = when (type) {
    BillType.EXPENSE -> R.string.bill_expense
    BillType.INCOME -> R.string.bill_income
    BillType.TRANSFER -> R.string.bill_transfer
    BillType.REFUND -> R.string.bill_refund
    BillType.REIMBURSEMENT -> R.string.bill_reimbursement
}

@Composable private fun <T> FilterMenu(label: String, value: String?, options: List<T>, optionLabel: @Composable (T) -> String,
    onSelect: (T) -> Unit, tag: String) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(value != null, { open = true }, { Text(if (value == null) label else "$label：$value", maxLines = 1,
            overflow = TextOverflow.Ellipsis) }, Modifier.widthIn(max = 220.dp).testTag(tag),
            trailingIcon = { FaIcon(FaIcons.chevronDown, null, Modifier.size(10.dp)) })
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 420.dp)) {
            options.forEach { option ->
                DropdownMenuItem({ Text(optionLabel(option)) }, { onSelect(option); open = false })
            }
        }
    }
}
