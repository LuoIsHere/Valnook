package dev.valnook.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.valnook.core.designsystem.R
import kotlinx.coroutines.launch

/**
 * A step-by-step guide: one glass card per page, swiped or stepped through with Previous and Next, with dots and
 * "3 / 8" under them. [tag] prefixes the test tags: "$tag", "$tag-page-N", "$tag-previous", "$tag-next", "$tag-step".
 * [page] fills the card of page N (from 0) with the Guide* pieces below.
 */
@Composable
fun GuidePager(pageCount: Int, tag: String, modifier: Modifier = Modifier, page: @Composable ColumnScope.(Int) -> Unit) {
    val pager = rememberPagerState { pageCount }
    val scrollStates = remember(pageCount) { List(pageCount) { ScrollState(0) } }
    SyncTopBarScrolled { scrollStates[pager.currentPage].value > 0 }
    val scope = rememberCoroutineScope()
    val padding = pageContentPadding()
    val direction = LocalLayoutDirection.current
    // The pages scroll under the title bar; Previous and Next stay below them.
    Column(modifier.fillMaxSize().padding(start = padding.calculateStartPadding(direction),
        end = padding.calculateEndPadding(direction), bottom = padding.calculateBottomPadding()).testTag(tag)) {
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), pageSpacing = Space.md) { index ->
            Column(Modifier.fillMaxSize().verticalScroll(scrollStates[index]).padding(top = padding.calculateTopPadding())
                .testTag("$tag-page-$index")) {
                GlassCard {
                    Column(Modifier.fillMaxWidth().padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                        page(index)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = Space.md), verticalAlignment = Alignment.CenterVertically) {
            SecondaryButton(stringResource(R.string.guide_previous), { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                Modifier.testTag("$tag-previous"), enabled = pager.currentPage > 0)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                GuideDots(pageCount, pager.currentPage)
                Text(stringResource(R.string.guide_step, pager.currentPage + 1, pageCount), Modifier.testTag("$tag-step"),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            PrimaryButton(stringResource(R.string.guide_next), { scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                Modifier.testTag("$tag-next"), enabled = pager.currentPage < pageCount - 1)
        }
    }
}

@Composable
private fun GuideDots(count: Int, current: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { page ->
            Box(Modifier.size(6.dp).clip(CircleShape).background(
                if (page == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant))
        }
    }
}

/** A page's heading. */
@Composable
fun GuideTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge)

/** A page's main text. */
@Composable
fun GuideBody(text: String) = Text(text, style = MaterialTheme.typography.bodyLarge)

/** A note under the main text, quieter. */
@Composable
fun GuideSmall(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Lines that read as a list: numbered steps, or points, in [style] (a guide page's body text unless given). */
@Composable
fun GuidePoints(items: List<String>, numbered: Boolean = false, style: TextStyle = MaterialTheme.typography.bodyLarge) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        items.forEachIndexed { index, item ->
            Row {
                Text(if (numbered) "${index + 1}." else "•", Modifier.width(20.dp), style = style,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(item, Modifier.weight(1f), style = style)
            }
        }
    }
}

/** An example value, selectable so it can be copied; an empty one says so instead of showing nothing. */
@Composable
fun GuideValue(label: String?, value: String, tag: String) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .6f))
        .padding(horizontal = Space.md, vertical = Space.sm).testTag(tag), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        label?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (value.isEmpty()) Text(stringResource(R.string.guide_empty), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
        }
    }
}

/** A page on another site, opened in the browser; its address shows under the name so it can be checked first. */
@Composable
fun GuideLink(label: String, url: String, tag: String) {
    val uri = LocalUriHandler.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { uri.openUri(url) }
        .testTag(tag).padding(vertical = Space.sm), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
            Text(url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ChevronIcon(right = true)
    }
}
