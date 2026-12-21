package dev.valnook.app.navigation

import androidx.lifecycle.createSavedStateHandle
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import dev.valnook.feature.bills.RecurringBillDetailScreen
import dev.valnook.feature.bills.RecurringBillDetailViewModel
import dev.valnook.feature.bills.RecurringBillEditorScreen
import dev.valnook.feature.bills.RecurringBillEditorViewModel
import dev.valnook.feature.bills.RecurringBillsScreen
import dev.valnook.feature.bills.RecurringBillsViewModel
import java.time.Instant
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.GlassBackdrop
import dev.valnook.designsystem.ProvideGlassTopHeader
import dev.valnook.app.di.AppGraph
import dev.valnook.domain.model.BillType
import dev.valnook.domain.repository.BillCounter
import dev.valnook.feature.bills.BillCategoriesScreen
import dev.valnook.feature.bills.BillCategoriesToolbarState
import dev.valnook.feature.bills.BillCategoriesViewModel
import dev.valnook.feature.bills.BillDetailScreen
import dev.valnook.feature.bills.BillDetailViewModel
import dev.valnook.feature.bills.BillEditorScreen
import dev.valnook.feature.bills.BillEditorViewModel
import dev.valnook.feature.bills.BillSettleScreen
import dev.valnook.feature.bills.BillSettleViewModel
import dev.valnook.feature.bills.BillStatsCategoryScreen
import dev.valnook.feature.bills.BillStatsCategoryViewModel
import dev.valnook.feature.bills.BillStatsPage
import dev.valnook.feature.bills.BillStatsViewModel
import dev.valnook.feature.bills.BillFilter
import dev.valnook.feature.bills.BillSearchScope
import dev.valnook.feature.bills.BillTagStatsScreen
import dev.valnook.feature.bills.BillTagStatsViewModel
import dev.valnook.feature.bills.BillTagsScreen
import dev.valnook.feature.bills.BillTagsToolbarState
import dev.valnook.feature.bills.BillTagsViewModel
import dev.valnook.feature.bills.BillTab
import dev.valnook.feature.bills.BillsScreen
import dev.valnook.feature.bills.BillsToolbarState
import dev.valnook.feature.bills.BillsViewModel
import dev.valnook.feature.bills.ReimbursementsScreen
import dev.valnook.feature.bills.ReimbursementsViewModel
import java.time.LocalDate
import java.time.YearMonth

/** The bill pages: the list, its statistics, the editor, a bill's detail, reimbursements, categories and tags. */
internal fun EntryProviderScope<NavKey>.billEntries(graph: AppGraph, open: (NavKey) -> Unit, pop: () -> Unit,
    onBillsToolbar: (BillsToolbarState?) -> Unit, onCategoriesToolbar: (BillCategoriesToolbarState?) -> Unit,
    onTagsToolbar: (BillTagsToolbarState?) -> Unit, glassTopBackdrop: GlassBackdrop? = null,
    onTopHeader: (NavKey, (@Composable () -> Unit)?) -> Unit = { _, _ -> }, topHeaderHeight: () -> Dp = { 0.dp },
    showAccountGroup: () -> Boolean = { false }) {
    // Opened at [day] from the statistics page, on that day's month; or on [month] with [filter] set.
    val billsPage = @androidx.compose.runtime.Composable { key: NavKey, day: LocalDate?, month: YearMonth?, filter: BillFilter ->
        val headerCallback = remember(key, onTopHeader) { { slot: (@Composable () -> Unit)? -> onTopHeader(key, slot) } }
        val unreadRecurring by graph.unreadRecurringRecorded.collectAsStateWithLifecycle()
        val recurringIssues by remember(graph.recurring, graph.ledgerZone) {
            val repo = graph.recurring
            if (repo == null) flowOf(0)
            else repo.observeAll().map { items ->
                val today = Instant.ofEpochMilli(graph.clock.millis()).atZone(graph.ledgerZone.value).toLocalDate().toEpochDay()
                dev.valnook.data.recurring.RecurringBillRunner.issueCount(items, today)
            }
        }.collectAsStateWithLifecycle(0)
        ProvideGlassTopHeader(glassTopBackdrop, headerCallback, headerHeight = topHeaderHeight) {
            BillsScreen(pageViewModel {
                BillsViewModel(requireNotNull(graph.bills), graph.settings.observeSettings(),
                    graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(), month ?: day?.let(YearMonth::from),
                    filter, graph.ledgerZone)
            }, { open(BillDetailKey(it)) }, { open(BillEditorKey(copyFromId = it)) }, onBillsToolbar, day,
                showAccountGroup = showAccountGroup(),
                unreadRecurringRecorded = unreadRecurring,
                recurringIssues = recurringIssues,
                onViewRecurring = { open(RecurringBillsKey) },
                onConsumeUnreadRecurring = graph.consumeUnreadRecurring)
        }
    }
    entry<BillsKey> { billsPage(BillsKey, null, null, BillFilter()) }
    entry<HiddenBillsKey> { billsPage(HiddenBillsKey, null, null, BillFilter()) }
    entry<BillsDayKey> { route -> billsPage(route, LocalDate.parse(route.date), null, BillFilter()) }
    entry<BillsUntaggedKey> { route ->
        billsPage(route, null, YearMonth.parse(route.month),
            BillFilter(type = if (route.expense) BillType.EXPENSE else BillType.INCOME, untagged = true))
    }
    entry<BillTagStatsKey> { route ->
        BillTagStatsScreen(pageViewModel {
            BillTagStatsViewModel(route.tagId, requireNotNull(graph.bills), graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(),
                route.month?.let { BillSearchScope.Month(YearMonth.parse(it)) } ?: BillSearchScope.All, graph.ledgerZone)
        }, onOpen = { open(BillDetailKey(it)) }, showAccountGroup = showAccountGroup())
    }
    entry<BillStatsCategoryKey> { route ->
        BillStatsCategoryScreen(pageViewModel {
            BillStatsCategoryViewModel(requireNotNull(graph.bills), graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(), route.categoryId,
                route.expense, YearMonth.parse(route.month), graph.ledgerZone)
        }, onOpen = { open(BillDetailKey(it)) }, showAccountGroup = showAccountGroup())
    }
    entry<BillStatsMonthKey> { route ->
        BillStatsPage(pageViewModel {
            BillStatsViewModel(requireNotNull(graph.bills), graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, createSavedStateHandle(), YearMonth.parse(route.month),
                graph.ledgerZone)
        }, route.expense,
            onCategory = { id, month -> open(BillStatsCategoryKey(id, route.expense, month.toString())) },
            onDay = { open(BillsDayKey(it.toString())) },
            onTag = { id, month -> open(BillTagStatsKey(id, month.toString())) },
            onUntagged = { open(BillsUntaggedKey(it.toString(), route.expense)) })
    }
    entry<BillEditorKey> { route ->
        BillEditorScreen(pageViewModel {
            BillEditorViewModel(route.billId, route.copyFromId, BillTab.valueOf(route.tab), requireNotNull(graph.bills),
                graph.commands, graph.settings.observeSettings(), graph.overview.observeFxContext(),
                graph.clock, createSavedStateHandle(), graph.billImages, route.prefill, route.operation)
        }, onDone = pop, onManageCategories = { open(BillCategoriesKey) }, onManageTags = { open(BillTagsKey) })
    }
    entry<BillDetailKey> { route ->
        BillDetailScreen(pageViewModel {
            BillDetailViewModel(route.id, requireNotNull(graph.bills), graph.commands,
                BillCounter(requireNotNull(graph.bills), graph.settings.observeSettings(),
                    graph.overview.observeFxContext()) { graph.clock.zone })
        }, { open(BillEditorKey(billId = it)) }, { open(BillEditorKey(copyFromId = it)) }, onDeleted = pop,
            onOpen = { open(BillDetailKey(it)) }, onSettle = { id, type -> open(BillSettleKey(id, type.name)) },
            onTag = { open(BillTagStatsKey(it)) },
            onOpenRecurring = { open(RecurringBillDetailKey(it)) },
            onMakeRecurring = { open(RecurringBillEditorKey(fromBillId = it)) })
    }
    entry<ReimbursementsKey> {
        ReimbursementsScreen(pageViewModel {
            ReimbursementsViewModel(requireNotNull(graph.bills), graph.commands, graph.settings.observeSettings(),
                graph.overview.observeFxContext(), graph.clock, createSavedStateHandle())
        }, onOpen = { open(BillDetailKey(it)) }, onReimburse = { open(BillSettleKey(it, BillType.REIMBURSEMENT.name)) })
    }
    entry<BillSettleKey> { route ->
        BillSettleScreen(pageViewModel {
            BillSettleViewModel(route.parentId, BillType.valueOf(route.type), requireNotNull(graph.bills),
                graph.commands, graph.settings.observeSettings(), graph.overview.observeFxContext(),
                graph.clock, createSavedStateHandle())
        }, onDone = pop)
    }
    entry<BillCategoriesKey> {
        BillCategoriesScreen(pageViewModel {
            BillCategoriesViewModel(requireNotNull(graph.bills), graph.commands, createSavedStateHandle(), graph.recurring)
        }, onCategoriesToolbar)
    }
    entry<BillTagsKey> {
        BillTagsScreen(pageViewModel { BillTagsViewModel(requireNotNull(graph.bills), graph.commands) }, onTagsToolbar,
            onViewBills = { open(BillTagStatsKey(it)) })
    }
    recurringBillEntries(graph, open, pop)
}

private fun EntryProviderScope<NavKey>.recurringBillEntries(graph: AppGraph, open: (NavKey) -> Unit, pop: () -> Unit) {
    entry<RecurringBillsKey> {
        RecurringBillsScreen(pageViewModel {
            RecurringBillsViewModel(requireNotNull(graph.recurring), requireNotNull(graph.bills),
                graph.settings.observeSettings(), graph.overview.observeFxContext(), graph.clock, graph.ledgerZone)
        }, onOpen = { open(RecurringBillDetailKey(it)) }, onNew = { open(RecurringBillEditorKey()) })
    }
    entry<RecurringBillEditorKey> { route ->
        RecurringBillEditorScreen(pageViewModel {
            RecurringBillEditorViewModel(route.recurringId, route.fromBillId, requireNotNull(graph.recurring),
                requireNotNull(graph.bills), graph.commands, graph.clock, graph.ledgerZone,
                prefill = route.prefill, operationId = route.operation)
        }, onDone = pop, onManageCategories = { open(BillCategoriesKey) }, onManageTags = { open(BillTagsKey) })
    }
    entry<RecurringBillDetailKey> { route ->
        RecurringBillDetailScreen(pageViewModel {
            RecurringBillDetailViewModel(route.id, requireNotNull(graph.recurring), requireNotNull(graph.bills),
                graph.commands, graph.clock, graph.ledgerZone)
        }, onEdit = { open(RecurringBillEditorKey(recurringId = it)) }, onOpenBill = { open(BillDetailKey(it)) }, onDeleted = pop)
    }
}
