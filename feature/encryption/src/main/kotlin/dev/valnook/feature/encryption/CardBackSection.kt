package dev.valnook.feature.encryption

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.DangerButton
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.SecretField
import dev.valnook.designsystem.SecretMode
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.StatusTag
import dev.valnook.designsystem.TagTone
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator

/**
 * How the card backs on this device are protected: a way to the lock settings while no screen lock is set, and
 * bringing back or clearing the ones this device can never read again. The system prompt belongs to the activity, so
 * it is shown from here with [authenticator], and its outcome handed to [vm]; without one the user counts as not
 * confirmed.
 */
@Composable
internal fun CardBackSection(state: EncryptionUiState, vm: EncryptionViewModel, authenticator: WalletAuthenticator?) {
    val status = state.cardBacks ?: return
    val recovery = state.cardBackRecovery
    val context = LocalContext.current
    var clearing by rememberSaveable { mutableStateOf(false) }
    // Shown again after a rotation cut it short: the request stays until the prompt ends.
    if (recovery?.prompting == true) LaunchedEffect(recovery.prompt) {
        vm.cardBacksConfirmed(authenticator?.authenticate() ?: WalletAuthentication.FAILED)
    }
    GlassCard(Modifier.testTag("card-backs")) {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.md)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.card_backs_label), style = MaterialTheme.typography.bodyLarge)
                StatusTag(stringResource(when (status.state) {
                    CardBackState.PROTECTED -> R.string.card_backs_protected
                    CardBackState.NO_SCREEN_LOCK -> R.string.card_backs_no_screen_lock
                    CardBackState.LOST -> R.string.card_backs_lost
                }), when (status.state) {
                    CardBackState.PROTECTED -> TagTone.POSITIVE
                    CardBackState.NO_SCREEN_LOCK -> TagTone.ATTENTION
                    CardBackState.LOST -> TagTone.NEGATIVE
                }, Modifier.testTag("card-backs-tag"))
            }
            Description(status)
            when {
                recovery != null -> RecoveryForm(recovery, state, vm)
                status.state == CardBackState.NO_SCREEN_LOCK -> SecondaryButton(
                    stringResource(R.string.card_backs_open_settings), {
                        // Not every device has the screen lock page; then the button does nothing.
                        runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    }, Modifier.fillMaxWidth().testTag("card-backs-settings"))
                status.state == CardBackState.LOST -> Buttons {
                    DangerButton(stringResource(R.string.card_backs_clear), { clearing = true },
                        Modifier.testTag("card-backs-clear"), enabled = !state.busy)
                    if (status.recoverable > 0) PrimaryButton(stringResource(R.string.card_backs_recover),
                        vm::startCardBackRecovery, Modifier.testTag("card-backs-recover"), enabled = !state.busy)
                }
            }
            state.cardBackNotice?.let { notice ->
                val done = notice.outcome == CardBackOutcome.CLEARED ||
                    notice.outcome == CardBackOutcome.RESTORED && notice.count > 0
                HintMessage(noticeText(notice), Modifier.testTag("card-backs-notice"), isError = !done)
            }
        }
    }
    // The dialog goes with the lost backs, should another device or a refresh find none any more.
    if (clearing && status.state == CardBackState.LOST) ValnookDialog({ clearing = false }, confirmButton = {
        ValnookTextButton(stringResource(R.string.card_backs_clear), {
            clearing = false
            vm.clearCardBacks()
        }, Modifier.testTag("card-backs-clear-confirm"))
    }, dismissButton = {
        ValnookTextButton(stringResource(R.string.setup_cancel), { clearing = false })
    }, modifier = Modifier.testTag("card-backs-clear-dialog"),
        title = { Text(stringResource(R.string.card_backs_clear_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                Text(stringResource(R.string.card_backs_clear_body, status.lost))
                if (status.recoverable > 0) Text(stringResource(R.string.card_backs_clear_recover_first))
            }
        })
}

@Composable
private fun Description(status: CardBackStatus) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodyMedium
    when (status.state) {
        CardBackState.PROTECTED -> Text(stringResource(R.string.card_backs_protected_description), style = style,
            color = muted)
        CardBackState.NO_SCREEN_LOCK -> {
            Text(stringResource(R.string.card_backs_no_screen_lock_description), style = style, color = muted)
            if (status.lost > 0) Text(stringResource(R.string.card_backs_lost_without_lock, status.lost),
                style = style, color = muted)
        }
        CardBackState.LOST -> {
            Text(stringResource(R.string.card_backs_lost_description, status.lost), style = style, color = muted)
            Text(if (status.recoverable > 0) stringResource(R.string.card_backs_recoverable, status.recoverable)
                else stringResource(R.string.card_backs_unrecoverable), style = style, color = muted)
        }
    }
}

/** The secret that opens the copies, then the prompt before they are written back. */
@Composable
private fun RecoveryForm(recovery: CardBackRecoveryState, state: EncryptionUiState, vm: EncryptionViewModel) {
    val busy = state.busy
    when (recovery.step) {
        CardBackStep.SECRET -> {
            val (input) = rememberFormSecrets(vm, 1, CardBackStep.SECRET)
            var useRecoveryKey by remember { mutableStateOf(false) }
            Text(stringResource(R.string.card_backs_secret_body), style = MaterialTheme.typography.bodyMedium)
            SecretKindChoice(useRecoveryKey, enabled = !busy) { useRecoveryKey = it; input.clear() }
            SecretField(input, stringResource(if (useRecoveryKey) R.string.secret_kind_recovery_key
                else R.string.secret_kind_passphrase),
                mode = if (useRecoveryKey) SecretMode.RECOVERY_KEY else SecretMode.PASSPHRASE, enabled = !busy,
                error = state.cardBackError?.let { errorText(it) }, tag = "card-backs-secret",
                onChange = vm::secretEdited)
            if (busy) Working(stringResource(R.string.setup_opening))
            Buttons {
                SecondaryButton(stringResource(R.string.setup_cancel), vm::cancelCardBackRecovery,
                    Modifier.testTag("card-backs-cancel"), enabled = !busy)
                PrimaryButton(stringResource(R.string.card_backs_open), {
                    val chars = input.chars()
                    vm.submitCardBackSecret(if (useRecoveryKey) BackupUnlock.RecoveryKey(chars)
                        else BackupUnlock.Passphrase(chars))
                }, Modifier.testTag("card-backs-open"), enabled = !busy && !input.isEmpty)
            }
        }
        CardBackStep.CONFIRM -> {
            Text(stringResource(R.string.card_backs_confirm_body, recovery.opened),
                Modifier.testTag("card-backs-opened"), style = MaterialTheme.typography.bodyMedium)
            if (recovery.remaining > 0) Text(stringResource(R.string.card_backs_remaining, recovery.remaining),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) Working(stringResource(R.string.card_backs_writing))
            Buttons {
                SecondaryButton(stringResource(R.string.setup_cancel), vm::cancelCardBackRecovery,
                    Modifier.testTag("card-backs-cancel"), enabled = !busy)
                PrimaryButton(stringResource(R.string.card_backs_confirm), vm::promptCardBacks,
                    Modifier.testTag("card-backs-confirm"), enabled = !busy && !recovery.prompting)
            }
        }
    }
}

@Composable
private fun noticeText(notice: CardBackNotice): String = when (notice.outcome) {
    CardBackOutcome.RESTORED -> when {
        notice.count == 0 -> stringResource(R.string.card_backs_none_restored)
        notice.remaining > 0 -> stringResource(R.string.card_backs_restored_some, notice.count, notice.remaining)
        else -> stringResource(R.string.card_backs_restored, notice.count)
    }
    CardBackOutcome.CLEARED -> stringResource(R.string.card_backs_cleared, notice.count)
    CardBackOutcome.NOT_CONFIRMED -> stringResource(R.string.card_backs_not_confirmed)
    CardBackOutcome.NO_SCREEN_LOCK -> stringResource(R.string.card_backs_needs_screen_lock)
    CardBackOutcome.FAILED -> stringResource(R.string.card_backs_failed)
}
