package dev.valnook.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.domain.update.LatestRelease
import dev.valnook.domain.update.UpdateCheckResult
import kotlinx.coroutines.launch

/**
 * A newer release was found: [onDismiss] for "Later", and "Go to download page" opens its page in the browser. Nothing
 * is downloaded or installed in the app.
 */
@Composable
fun NewVersionDialog(release: LatestRelease, currentVersion: String, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    ValnookDialog(onDismiss, modifier = Modifier.testTag("new-version"), confirmButton = {
        TextButton({
            // A device without a browser cannot open it; the dialog still closes rather than the app crashing.
            runCatching { uriHandler.openUri(release.pageUrl) }
            onDismiss()
        }, Modifier.testTag("new-version-download")) { Text(stringResource(R.string.update_new_download)) }
    }, dismissButton = {
        TextButton(onDismiss, Modifier.testTag("new-version-later")) { Text(stringResource(R.string.update_new_later)) }
    }, title = { Text(stringResource(R.string.update_new_title, release.version.toString())) },
        text = { Text(stringResource(R.string.update_new_body, currentVersion)) })
}

/** What the manual check last found, while the page stays open; a new visit starts over. */
private enum class CheckShown { IDLE, CHECKING, UP_TO_DATE, FAILED }

/**
 * About's "Check for updates": [check] asks GitHub when tapped, never on its own. While it runs the entry shows progress
 * and takes no taps. Up to date, its summary says so; failing, it says so and offers to try again or to open the
 * release page, as GitHub can be slow or out of reach on some networks. A newer release opens [NewVersionDialog].
 */
@Composable
internal fun UpdateCheckEntry(versionName: String, check: suspend () -> UpdateCheckResult) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val releasesUrl = stringResource(R.string.settings_repository_url) + "/releases"
    var shown by remember { mutableStateOf(CheckShown.IDLE) }
    var found by remember { mutableStateOf<LatestRelease?>(null) }
    val start = {
        shown = CheckShown.CHECKING
        scope.launch {
            shown = when (val result = check()) {
                is UpdateCheckResult.NewVersion -> CheckShown.IDLE.also { found = result.release }
                UpdateCheckResult.UpToDate -> CheckShown.UP_TO_DATE
                is UpdateCheckResult.Failed -> CheckShown.FAILED
            }
        }
        Unit
    }
    Column {
        SettingEntry(stringResource(R.string.settings_check_updates), when (shown) {
            CheckShown.IDLE -> stringResource(R.string.settings_check_updates_summary)
            CheckShown.CHECKING -> stringResource(R.string.settings_check_updates_checking)
            CheckShown.UP_TO_DATE -> stringResource(R.string.settings_check_updates_latest, versionName)
            CheckShown.FAILED -> stringResource(R.string.settings_check_updates_failed)
        }, start, Modifier.testTag("about-check-updates").semantics { liveRegion = LiveRegionMode.Polite },
            busy = shown == CheckShown.CHECKING)
        if (shown == CheckShown.FAILED) Row(Modifier.fillMaxWidth().padding(horizontal = Space.sm),
            horizontalArrangement = Arrangement.End) {
            TextButton(start, Modifier.testTag("about-check-updates-retry")) {
                Text(stringResource(R.string.settings_check_updates_retry))
            }
            TextButton({ runCatching { uriHandler.openUri(releasesUrl) } }, Modifier.testTag("about-check-updates-releases")) {
                Text(stringResource(R.string.settings_check_updates_releases))
            }
        }
    }
    found?.let { release -> NewVersionDialog(release, versionName) { found = null } }
}
