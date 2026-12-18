package dev.valnook.feature.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.window.DialogProperties
import dev.valnook.designsystem.AnimatedGlassDialog
import dev.valnook.designsystem.GuidePoints
import dev.valnook.designsystem.ScrollingDialogCard

/** The full changelog in the repository, in English only; the link's Chinese label says so. */
private const val CHANGELOG_PATH = "/blob/main/docs/CHANGELOG.md"

/** Whether release notes were written for [versionName], the running app's; only then are they shown. */
@Composable
fun hasReleaseNotes(versionName: String): Boolean = stringResource(R.string.release_notes_version) == versionName

/**
 * What is new in this version and how the privacy policy changed: the points of the root changelog, with a link to
 * the full one. It closes by [onDismiss] ("Got it" or back), not by a tap outside, so it is not lost by accident.
 * [onPrivacyPolicy] is for the caller to close it and open the policy. [onAiNotice], for someone with AI already on,
 * adds a paragraph asking them to read the AI notice again, and its button.
 */
@Composable
fun ReleaseNotesDialog(onDismiss: () -> Unit, onPrivacyPolicy: () -> Unit, onAiNotice: (() -> Unit)? = null) {
    AnimatedGlassDialog(true, onDismiss, properties = DialogProperties(dismissOnClickOutside = false)) {
        ScrollingDialogCard(stringResource(R.string.release_notes_title, stringResource(R.string.release_notes_version)),
            Modifier.testTag("release-notes"), Modifier.testTag("release-notes-text"), buttons = {
                TextButton(onPrivacyPolicy, Modifier.testTag("release-notes-privacy")) {
                    Text(stringResource(R.string.release_notes_privacy))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onDismiss, Modifier.testTag("release-notes-ok")) { Text(stringResource(R.string.release_notes_ok)) }
            }) {
            NotesSection(R.string.release_notes_new, R.array.release_notes_items)
            ChangelogLink()
            NotesSection(R.string.release_notes_policy, R.array.release_notes_policy_items)
            if (onAiNotice != null) {
                Text(stringResource(R.string.release_notes_ai), style = MaterialTheme.typography.bodyMedium)
                TextButton(onAiNotice, Modifier.align(Alignment.End).testTag("release-notes-ai")) {
                    Text(stringResource(R.string.release_notes_ai_view))
                }
            }
        }
    }
}

@Composable
private fun NotesSection(title: Int, items: Int) {
    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    GuidePoints(stringArrayResource(items).toList(), style = MaterialTheme.typography.bodyMedium)
}

/** Opens in the browser and leaves the notes open; a device without a browser does nothing rather than crash. */
@Composable
private fun ChangelogLink() {
    val uriHandler = LocalUriHandler.current
    val url = stringResource(R.string.settings_repository_url) + CHANGELOG_PATH
    val linkStyle = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    Text(buildAnnotatedString {
        withLink(LinkAnnotation.Clickable("changelog", linkStyle) { runCatching { uriHandler.openUri(url) } }) {
            append(stringResource(R.string.release_notes_changelog))
        }
    }, Modifier.testTag("release-notes-changelog"), style = MaterialTheme.typography.bodyMedium)
}
