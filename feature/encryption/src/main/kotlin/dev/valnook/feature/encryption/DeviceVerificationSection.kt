package dev.valnook.feature.encryption

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.SectionHeader
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.StatusTag
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.TagTone
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator

/**
 * Device verification: the start-up lock's switch, and how this device's card backs are protected; shown once either
 * has something to show. The system prompt belongs to the activity, so it is shown from here with [authenticator],
 * and its outcome handed to [vm]; without one the user counts as not confirmed.
 */
@Composable
internal fun DeviceVerificationSection(state: EncryptionUiState, vm: EncryptionViewModel,
    authenticator: WalletAuthenticator?) {
    val lock = state.appLock
    val cardBacks = state.cardBacks
    if (lock == null && cardBacks == null) return
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        SectionHeader(stringResource(R.string.card_backs_label), null, {})
        GlassCard(Modifier.testTag("device-verification")) {
            Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.md)) {
                // The card backs say themselves when there is no screen lock, with their own way to the settings.
                if (lock != null) AppLockPart(lock, vm, authenticator,
                    settings = cardBacks?.state != CardBackState.NO_SCREEN_LOCK)
                if (lock != null && cardBacks != null) HorizontalDivider()
                if (cardBacks != null) CardBackPart(cardBacks, state, vm, authenticator)
            }
        }
    }
}

/**
 * The start-up lock's switch. Turned either way only after the system prompt; without a screen lock it cannot be
 * turned on, and one that is on says it does not apply. [settings] adds a way to the screen lock settings then.
 */
@Composable
private fun AppLockPart(lock: AppLockSwitch, vm: EncryptionViewModel, authenticator: WalletAuthenticator?,
    settings: Boolean) {
    val context = LocalContext.current
    // Shown again after a rotation cut it short: the request stays until the prompt ends.
    if (lock.turningTo != null) LaunchedEffect(lock.prompt) {
        vm.appLockConfirmed(authenticator?.authenticate() ?: WalletAuthentication.FAILED)
    }
    val inactive = lock.on && !lock.screenLock
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        SwitchRow(stringResource(R.string.app_lock_label), lock.on, vm::switchAppLock,
            Modifier.testTag("app-lock-switch"), summary = stringResource(R.string.app_lock_description),
            enabled = (lock.on || lock.screenLock) && lock.turningTo == null, contentPadding = PaddingValues(0.dp),
            extra = {
                if (inactive) StatusTag(stringResource(R.string.app_lock_inactive), TagTone.ATTENTION,
                    Modifier.padding(top = Space.xs).testTag("app-lock-inactive"))
            })
        if (!lock.screenLock) {
            Text(stringResource(if (inactive) R.string.app_lock_inactive_description else R.string.app_lock_no_screen_lock),
                Modifier.testTag("app-lock-no-screen-lock"), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (settings) SecondaryButton(stringResource(R.string.card_backs_open_settings), {
                // Not every device has the screen lock page; then the button does nothing.
                runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }, Modifier.fillMaxWidth().testTag("app-lock-settings"))
        }
        if (lock.failed) HintMessage(stringResource(R.string.app_lock_not_confirmed), Modifier.testTag("app-lock-failed"),
            isError = true)
    }
}
