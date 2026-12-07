package dev.valnook.app

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode

/**
 * Scrolls to the node tagged [tag] on a page built as a lazy list. Such a list composes only the rows near the
 * screen, so on a shorter screen a row further down does not exist yet and performScrollTo() alone cannot find it:
 * the page's outermost lazy list is scrolled to it first. A node that already exists, such as one in a dialog, is
 * scrolled to directly.
 */
fun SemanticsNodeInteractionsProvider.scrollToTag(tag: String): SemanticsNodeInteraction {
    if (onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) {
        onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasTestTag(tag))
    }
    return onNodeWithTag(tag).performScrollTo()
}
