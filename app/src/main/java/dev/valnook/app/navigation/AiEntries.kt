package dev.valnook.app.navigation

import android.content.Context
import androidx.lifecycle.createSavedStateHandle
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import dev.valnook.app.di.AppGraph
import dev.valnook.feature.ai.AiAvatars
import dev.valnook.feature.ai.AiChatScreen
import dev.valnook.feature.ai.AiChatViewModel
import dev.valnook.feature.ai.AiDraftSaver
import dev.valnook.feature.ai.AiGuideScreen
import dev.valnook.feature.ai.AiPromptScreen
import dev.valnook.feature.ai.AiSettingsScreen
import dev.valnook.feature.ai.AiSettingsViewModel
import dev.valnook.feature.ai.AiStatsTarget
import dev.valnook.feature.bills.BillPrefill

/**
 * The AI pages: its settings, the guide that can fill in an example, the chat and the prompt. [guideFill] is read when
 * the settings page draws, so pass a getter backed by state.
 */
internal fun EntryProviderScope<NavKey>.aiEntries(graph: AppGraph, open: (NavKey) -> Unit, pop: () -> Unit,
    appContext: Context, toolbars: RootToolbars, guideFill: () -> Boolean, onGuideFill: (Boolean) -> Unit,
    onSettingsDirty: (Boolean) -> Unit) {
    entry<AiSettingsKey> {
        val ai = graph.ai
        if (ai != null) AiSettingsScreen(pageViewModel {
            AiSettingsViewModel(ai, AiAvatars(AiAvatars.directory(appContext)), graph.assistant)
        }, onPrompt = { open(AiPromptKey) }, onDirtyChange = onSettingsDirty,
            onGuide = { open(AiGuideKey) }, fillExample = guideFill(), onFillHandled = { onGuideFill(false) })
    }
    entry<AiGuideKey> {
        AiGuideScreen(onFill = { onGuideFill(true); pop() })
    }
    entry<AiChatKey> {
        val ai = graph.ai
        val assistant = graph.assistant
        val bills = graph.bills
        if (ai != null && assistant != null && bills != null) AiChatScreen(pageViewModel {
            AiChatViewModel(assistant, ai, bills,
                AiDraftSaver(bills, graph.commands, graph.settings.observeSettings(), graph.overview.observeFxContext(),
                    graph.clock, graph.billImages, BillPrefill, graph.recurring),
                graph.billImages, createSavedStateHandle(), clock = graph.clock)
        }, onEdit = { prefill, operation -> open(BillEditorKey(prefill = prefill, operation = operation)) },
            onOpenBill = { open(BillDetailKey(it)) },
            onManual = { prefill -> open(BillEditorKey(prefill = prefill)) }, onToolbar = toolbars.onAiChat,
            onRates = { open(FxSettingsKey) }, onEditBill = { open(BillEditorKey(billId = it)) },
            onOpenStats = { target ->
                open(when (target) {
                    is AiStatsTarget.Category -> BillStatsCategoryKey(target.categoryId, target.expense, target.month.toString())
                    is AiStatsTarget.Day -> BillsDayKey(target.date.toString())
                    is AiStatsTarget.Month -> BillStatsMonthKey(target.expense, target.month.toString())
                    is AiStatsTarget.Tag -> BillTagStatsKey(target.tagId, target.month.toString())
                    // A page of its own, which opens on the assets tab.
                    AiStatsTarget.Assets -> HiddenStatisticsKey
                })
            }, onOpenSettings = { open(AiSettingsKey) },
            onEditRecurring = { prefill, operation -> open(RecurringBillEditorKey(prefill = prefill, operation = operation)) },
            onOpenRecurring = { open(RecurringBillDetailKey(it)) })
    }
    entry<AiPromptKey> {
        graph.ai?.let { AiPromptScreen(it) }
    }
}
