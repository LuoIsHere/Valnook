package dev.valnook.app.navigation

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import dev.valnook.app.di.ActiveSession
import dev.valnook.app.di.DataMode
import dev.valnook.app.quick.LaunchRequests
import dev.valnook.app.quick.QuickShortcuts
import dev.valnook.domain.ai.AiFeatures
import dev.valnook.feature.settings.QuickLaunchTarget
import dev.valnook.feature.wallet.WalletOverviewViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The wallet overview of [active]'s session, which loads card faces ahead of the wallet page while the app is in front
 * and drops them when the system runs low on memory.
 */
@Composable
internal fun rememberWalletOverview(active: ActiveSession): WalletOverviewViewModel {
    val graph = active.graph
    val walletOverview = viewModel(key = "wallet-overview-${graph.sessionId}") {
        WalletOverviewViewModel(requireNotNull(graph.wallet))
    }
    val walletPreloadEdge = with(LocalDensity.current) {
        (LocalWindowInfo.current.containerSize.width.toDp() - 48.dp).coerceAtMost(440.dp).roundToPx()
    }
    LaunchedEffect(walletOverview, walletPreloadEdge) {
        withFrameNanos { }
        walletOverview.start(walletPreloadEdge)
    }
    val appContext = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    DisposableEffect(walletOverview, owner, walletPreloadEdge) {
        val memory = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(configuration: Configuration) {}
            override fun onLowMemory() { walletOverview.trimMemory() }
            // Not on UI_HIDDEN: every trip to the background would throw the faces away and decode them again on return.
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
                    level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) walletOverview.trimMemory()
            }
        }
        val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) walletOverview.start(walletPreloadEdge)
        }
        appContext.registerComponentCallbacks(memory)
        owner.lifecycle.addObserver(lifecycle)
        onDispose {
            appContext.unregisterComponentCallbacks(memory)
            owner.lifecycle.removeObserver(lifecycle)
            walletOverview.stop()
        }
    }
    return walletOverview
}

/**
 * Bill pages asked for from outside, and the launcher shortcuts, for [active]'s session.
 *
 * A fresh start with "open to a new bill" on, or a shortcut: on real data, the bill page or the AI chat (the bill page
 * while the chat cannot be used) opens above the current page. Demo data drops the request and stays where it is.
 * [onChatUnavailable] runs when a shortcut asked for the chat and got the bill page.
 *
 * The icon's long-press menu follows real data: "AI bookkeeping" only while the chat can be used.
 */
@Composable
internal fun QuickLaunchEffects(active: ActiveSession, launchRequests: LaunchRequests, open: (NavKey) -> Unit,
    onChatUnavailable: () -> Unit) {
    val graph = active.graph
    LaunchedEffect(graph.sessionId) {
        launchRequests.requests.collect {
            val request = launchRequests.take() ?: return@collect
            if (active.mode != DataMode.REAL || graph.bills == null) return@collect
            val wantsChat = request.target == QuickLaunchTarget.AI
            val chat = wantsChat && graph.assistant != null && graph.ai?.observeFeatures()?.first()?.chatEntry == true
            open(if (chat) AiChatKey else BillEditorKey())
            // Only the shortcut asks out loud: the start-up setting already says it falls back.
            if (wantsChat && !chat && request.shortcut) onChatUnavailable()
        }
    }
    val shortcutContext = LocalContext.current
    LaunchedEffect(graph.sessionId) {
        if (active.mode != DataMode.REAL || graph.bills == null) return@LaunchedEffect
        (graph.ai?.observeFeatures() ?: flowOf(AiFeatures()))
            .map { it.chatEntry && graph.assistant != null }
            .distinctUntilChanged()
            .collect { ai -> QuickShortcuts.publish(shortcutContext, ai) }
    }
}
