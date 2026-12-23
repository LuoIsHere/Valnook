package dev.valnook.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember

/**
 * Lets a page report its actual scrolled-past-top state to the hosting [GlassTopBar].
 * Tracks [activeOwner] so a departing sub-view or tab cannot clear the newly active owner's state.
 */
@Stable
class TopBarScrollReporter(private val onUpdate: (Boolean?) -> Unit) {
    private var activeOwner: Any? = null

    fun report(owner: Any, scrolled: Boolean) {
        activeOwner = owner
        onUpdate(scrolled)
    }

    fun clear(owner: Any) {
        if (activeOwner === owner) {
            activeOwner = null
            onUpdate(null)
        }
    }
}

/** Provided by top-bar scaffolds so pages can override nested-scroll-derived toolbar opacity. */
val LocalTopBarScrollReporter = compositionLocalOf<TopBarScrollReporter?> { null }

/**
 * Keeps the hosting [GlassTopBar] in sync with [scrolled], including programmatic scrolls and
 * view switches inside one route that do not dispatch nested scroll events.
 */
@Composable
fun SyncTopBarScrolled(enabled: Boolean = true, scrolled: () -> Boolean) {
    val reporter = LocalTopBarScrollReporter.current ?: return
    val owner = remember { Any() }
    val currentScrolled by remember(scrolled) { derivedStateOf(scrolled) }
    SideEffect {
        if (enabled) reporter.report(owner, currentScrolled) else reporter.clear(owner)
    }
    DisposableEffect(reporter, owner) {
        onDispose { reporter.clear(owner) }
    }
}

@Composable
fun SyncTopBarScrolled(listState: LazyListState, enabled: Boolean = true) {
    SyncTopBarScrolled(enabled = enabled) {
        listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
    }
}

@Composable
fun SyncTopBarScrolled(scrollState: ScrollState, enabled: Boolean = true) {
    SyncTopBarScrolled(enabled = enabled) {
        scrollState.value > 0
    }
}
