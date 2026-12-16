package dev.valnook.app.navigation

import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import dev.valnook.app.di.AppGraph
import dev.valnook.feature.prices.PriceGuideScreen
import dev.valnook.feature.prices.PriceSettingsScreen
import dev.valnook.feature.prices.PriceSettingsViewModel
import dev.valnook.feature.prices.QuoteGapViewModel

/** Settings -> Automatic price updates and its guide; the guide's last button returns to the settings. */
internal fun EntryProviderScope<NavKey>.priceEntries(graph: AppGraph, open: (NavKey) -> Unit, pop: () -> Unit) {
    entry<PriceSettingsKey> {
        PriceSettingsScreen(pageViewModel { PriceSettingsViewModel(graph.quoteSync) },
            pageViewModel { QuoteGapViewModel(graph.quoteSync) }, onGuide = { open(PriceGuideKey) })
    }
    entry<PriceGuideKey> {
        PriceGuideScreen(onDone = pop)
    }
}
