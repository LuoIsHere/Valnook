package dev.valnook.app.lock

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.valnook.app.R
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.encryption.AppLockState
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator

/** True while the start-up lock hides the content: something shown for a few seconds then waits until it can be seen. */
internal val LocalContentCovered = compositionLocalOf { false }

/**
 * Puts the main screen behind the start-up lock. [content] stays composed below, so its pages and unsaved edits are
 * kept, but while [AppLockState.locked] or [AppLockState.covered] it is not drawn, has no semantics (screen readers
 * and tests find nothing of it), cannot take focus and gets no touches. Back and the windows the screen opens above
 * its own (dialogs, sheets, menus) are left to the activity: see [ActivityWindows].
 *
 * The prompt is shown once for each [AppLockState.prompt] while [AppLockState.prompting]; its result goes to
 * [onAnswered]. Leaving the composition closes it.
 */
@Composable
internal fun AppLockGate(
    state: AppLockState,
    authenticator: WalletAuthenticator,
    onAsk: () -> Unit,
    onAnswered: (WalletAuthentication) -> Unit,
    content: @Composable () -> Unit,
) {
    val hidden = state.locked || state.covered
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize()
                .then(if (hidden) Modifier.clearAndSetSemantics {} else Modifier)
                .focusProperties { onEnter = { if (hidden) cancelFocusChange() } }
                .focusGroup()
                .drawWithContent { if (!hidden) drawContent() }
        ) { CompositionLocalProvider(LocalContentCovered provides hidden, content = content) }
        if (hidden) ValnookTheme {
            if (state.locked) LockScreen(state.failed, onAsk) else Cover()
        }
    }
    val focus = LocalFocusManager.current
    // A field focused before keeps the keyboard up and takes keys; the lock lets go of it.
    if (state.locked) LaunchedEffect(Unit) { focus.clearFocus(force = true) }
    val answered by rememberUpdatedState(onAnswered)
    LaunchedEffect(state.prompt) {
        if (state.prompting) answered(authenticator.authenticate())
    }
}

@Composable
private fun LockScreen(failed: Boolean, onAsk: () -> Unit) {
    Surface(Modifier.fillMaxSize().testTag("app-lock"), color = MaterialTheme.colorScheme.background) {
        // Centred, and scrolling where it does not fit (landscape, large text), so the button can always be reached.
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(Space.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                // Decorative: the title says the same to screen readers.
                FaIcon(FaIcons.lock, null, Modifier.size(48.dp), MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(Space.lg))
                Text(stringResource(R.string.app_lock_title), style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center)
                Spacer(Modifier.height(Space.md))
                Text(stringResource(R.string.app_lock_message), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                if (failed) {
                    Spacer(Modifier.height(Space.md))
                    Text(stringResource(R.string.app_lock_failed), Modifier.testTag("app-lock-failed"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(Space.xl))
                PrimaryButton(stringResource(R.string.app_lock_unlock), onAsk,
                    Modifier.fillMaxWidth().testTag("app-lock-unlock"))
            }
        }
    }
}

/** Out of view and not judged yet: plain background, nothing to press. */
@Composable
private fun Cover() {
    Surface(Modifier.fillMaxSize().testTag("app-lock-cover"), color = MaterialTheme.colorScheme.background) {}
}
