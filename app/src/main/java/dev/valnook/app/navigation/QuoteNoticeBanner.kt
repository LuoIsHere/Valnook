package dev.valnook.app.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.valnook.app.R
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.designsystem.LocalNoticePalette
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.quoteErrorText
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncNotice
import kotlinx.coroutines.delay

/**
 * The strip shown over any page when the background daily price update stopped, or the services refused some
 * instruments. Like the exchange rate notice it shows once and is consumed when it hides; its time starts once the
 * start-up lock no longer covers it. A missing or refused Finnhub key is fixed in the price sources settings, which a
 * tap on that notice opens.
 */
@Composable
internal fun QuoteNoticeBanner(notice: QuoteSyncNotice?, onConsume: (String) -> Unit, onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier) {
    val current = notice ?: return
    val consume by rememberUpdatedState(onConsume)
    val accessibility = LocalAccessibilityManager.current
    val toSettings = current.error == QuoteSyncError.NO_KEY || current.error == QuoteSyncError.KEY_INVALID
    var visible by remember(current.id) { mutableStateOf(true) }
    val covered = LocalContentCovered.current
    LaunchedEffect(current.id, covered) {
        if (covered) return@LaunchedEffect
        delay(accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MS, containsIcons = false, containsText = true,
            containsControls = toSettings) ?: SHOWN_MS)
        visible = false
        consume(current.id)
    }
    if (!visible) return
    val palette = LocalNoticePalette.current
    Surface(onClick = {
        visible = false
        consume(current.id)
        if (toSettings) onOpenSettings()
    }, modifier = modifier.fillMaxWidth().padding(horizontal = Space.md).testTag("quote-notice-banner"),
        color = palette.container, contentColor = palette.onContainer, tonalElevation = 6.dp, shadowElevation = 2.dp,
        shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = Space.md, vertical = Space.sm)) {
            Text(stringResource(if (current.error == null) R.string.quote_notice_refused_title else R.string.quote_notice_failed_title),
                style = MaterialTheme.typography.titleSmall)
            Text(quoteNoticeReason(current), style = MaterialTheme.typography.bodySmall, maxLines = 3)
        }
    }
}

@Composable
private fun quoteNoticeReason(notice: QuoteSyncNotice): String = when (val error = notice.error) {
    QuoteSyncError.NO_KEY -> stringResource(R.string.quote_notice_no_key)
    QuoteSyncError.KEY_INVALID -> stringResource(R.string.quote_notice_key_invalid)
    null -> notice.instruments.entries.map { (name, reason) ->
        stringResource(R.string.quote_notice_instrument, name, quoteErrorText(reason))
    }.joinToString(stringResource(R.string.quote_notice_join))
    else -> stringResource(R.string.quote_notice_retry, quoteErrorText(error))
}

private const val SHOWN_MS = 4_000L
