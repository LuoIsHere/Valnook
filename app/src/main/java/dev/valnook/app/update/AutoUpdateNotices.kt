package dev.valnook.app.update

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.valnook.app.R
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.designsystem.FloatingNotice
import dev.valnook.designsystem.NoticeTone
import dev.valnook.designsystem.Space
import kotlinx.coroutines.delay
import dev.valnook.feature.settings.R as SettingsR

/**
 * Runs the daily check each time the main screen comes to the front while [ready]: after the start-up lock,
 * onboarding and the release notes. The caller does not compose it for the share, screenshot and locked shortcut
 * pages, nor while the web admin runs. Whether a check is due is [AppUpdates.autoCheck]'s to say.
 */
@Composable
internal fun AutoUpdateCheckEffect(updates: AppUpdates, ready: Boolean, onOutcome: (AutoCheckOutcome) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tell by rememberUpdatedState(onOutcome)
    LaunchedEffect(ready, lifecycle) {
        if (!ready) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { updates.autoCheck()?.let(tell) }
    }
}

/**
 * The daily check's notice, stacked with the other background notices under the status bar: a newer release already
 * asked about once (a tap opens its page), or a check that failed (a tap opens About, to try again or turn the check
 * off). It uses the notice colours, not the error ones: nothing is wrong with the data. Shown for three seconds, longer
 * where accessibility settings ask, and not while the start-up lock covers the screen. A release asked about with a
 * dialog has no notice.
 */
@Composable
internal fun AutoUpdateNotice(outcome: AutoCheckOutcome?, onDone: () -> Unit, onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier) {
    val shown = outcome?.takeUnless { it is AutoCheckOutcome.NewVersion && it.asks } ?: return
    val accessibility = LocalAccessibilityManager.current
    val uriHandler = LocalUriHandler.current
    val done by rememberUpdatedState(onDone)
    val covered = LocalContentCovered.current
    LaunchedEffect(shown, covered) {
        if (covered) return@LaunchedEffect
        delay(accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MS, containsIcons = false, containsText = true,
            containsControls = true) ?: SHOWN_MS)
        done()
    }
    val placed = modifier.fillMaxWidth().padding(horizontal = Space.md).testTag("update-notice")
    when (shown) {
        is AutoCheckOutcome.NewVersion -> FloatingNotice(
            stringResource(SettingsR.string.update_new_title, shown.release.version.toString()),
            stringResource(R.string.update_notice_new), NoticeTone.Notice, placed) {
            done()
            // A device without a browser cannot open it; nothing happens rather than a crash.
            runCatching { uriHandler.openUri(shown.release.pageUrl) }
        }
        AutoCheckOutcome.Failed -> FloatingNotice(stringResource(R.string.update_notice_failed_title),
            stringResource(R.string.update_notice_failed), NoticeTone.Notice, placed) {
            done()
            onOpenAbout()
        }
    }
}

private const val SHOWN_MS = 3_000L
