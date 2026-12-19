package dev.valnook.app.update

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.valnook.app.BuildConfig
import dev.valnook.app.lock.LocalContentCovered
import dev.valnook.domain.update.ReleaseNotesRule
import dev.valnook.domain.update.ReleaseNotesStep
import dev.valnook.feature.ai.AiNoticeView
import dev.valnook.feature.settings.ReleaseNotesDialog
import dev.valnook.feature.settings.R as SettingsR

/**
 * The release notes once after an update ([ReleaseNotesRule]), on the main screen only. The caller composes it inside
 * onboarding and not while the web admin runs, so it waits for both; it also waits while the start-up lock covers the
 * screen, and for [aiOn] (null until known) so the AI paragraph does not appear a moment after the rest. Closing it by
 * "Got it", back or "View privacy policy" records the version; notes still open when the app ends show next time.
 * Returns whether the notes are still to be read, so what comes after them can wait.
 */
@Composable
internal fun releaseNotesPrompt(updates: AppUpdatePreferences, aiOn: Boolean?, onPrivacyPolicy: () -> Unit): Boolean {
    val current = BuildConfig.VERSION_NAME
    val notesVersion = stringResource(SettingsR.string.release_notes_version)
    var step by remember { mutableStateOf(ReleaseNotesRule.step(updates.lastSeenVersion, current, notesVersion)) }
    var aiNotice by rememberSaveable { mutableStateOf(false) }
    if (step == ReleaseNotesStep.RECORD) LaunchedEffect(Unit) {
        updates.markSeen(current)
        step = ReleaseNotesStep.NONE
    }
    if (step == ReleaseNotesStep.RECORD) return true
    if (step != ReleaseNotesStep.SHOW) return false
    if (aiOn == null || LocalContentCovered.current) return true
    fun close() {
        updates.markSeen(current)
        step = ReleaseNotesStep.NONE
    }
    ReleaseNotesDialog(::close, { close(); onPrivacyPolicy() }, if (aiOn) ({ aiNotice = true }) else null)
    if (aiNotice) AiNoticeView { aiNotice = false }
    return true
}
