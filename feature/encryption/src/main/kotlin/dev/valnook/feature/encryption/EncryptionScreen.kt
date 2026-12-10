package dev.valnook.feature.encryption

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.SecretInput
import dev.valnook.designsystem.SecureWindow
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.StatusTag
import dev.valnook.designsystem.TagTone
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudImageMove
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.repository.WalletAuthenticator

/**
 * Backup encryption: its state, turning it on, the actions while it is on and the way out of key problems, then
 * what encrypted backups carry besides the data, then device verification: the start-up lock and how this device's card backs are protected. The window is kept out of
 * screenshots meanwhile. [authenticator] shows the system prompt before card backs are written back and before the
 * start-up lock is turned on or off.
 */
@Composable
fun EncryptionScreen(vm: EncryptionViewModel, authenticator: WalletAuthenticator? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    SecureWindow()
    // The screen lock is changed in the system settings, so it is checked again each time the page is back.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.pageShown() }
    // Not on pause: the system prompt pauses the activity, and the opened backs must outlive it.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.pageHidden() }
    val setup = state.setup
    val action = state.action
    BackHandler(state.backStaysOnPage) { vm.back() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(pageContentPadding()),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        when {
            setup != null -> EnableEncryptionFlow(setup, state.busy, state.error, vm)
            action != null -> ActionFlow(action, state.busy, state.error, vm)
            else -> Status(state, vm, authenticator)
        }
    }
    if (state.notice == EncryptionNotice.LOCAL_EXPORTS_PLAIN) {
        ValnookDialog(vm::dismissNotice, confirmButton = {
            ValnookTextButton(stringResource(R.string.notice_ok), vm::dismissNotice, Modifier.testTag("notice-ok"))
        }, Modifier.testTag("encryption-notice"), text = { Text(stringResource(R.string.notice_local_exports_plain)) })
    }
}

@Composable
private fun Status(state: EncryptionUiState, vm: EncryptionViewModel, authenticator: WalletAuthenticator?) {
    val status = state.status ?: return
    // Encryption is not changed while card backs are being brought back.
    val locked = state.busy || state.cardBackRecovery != null
    GlassCard(Modifier.testTag("encryption-status")) {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.md)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.encryption_status_label), style = MaterialTheme.typography.bodyLarge)
                StatusTag(encryptionSummaryText(status), when (status) {
                    BackupEncryptionState.Off -> TagTone.NEUTRAL
                    is BackupEncryptionState.On -> TagTone.POSITIVE
                    BackupEncryptionState.Syncing -> TagTone.ATTENTION
                    is BackupEncryptionState.NeedsAction -> TagTone.NEGATIVE
                }, Modifier.testTag("encryption-status-tag"))
            }
            val description = when (status) {
                BackupEncryptionState.Off -> R.string.encryption_off_description
                is BackupEncryptionState.On -> R.string.encryption_on_description
                BackupEncryptionState.Syncing -> R.string.encryption_syncing_description
                is BackupEncryptionState.NeedsAction -> null
            }
            if (description != null) Text(stringResource(description), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (state.plainUploads && status !is BackupEncryptionState.Off) {
        HintMessage(stringResource(R.string.plain_uploads_warning), Modifier.testTag("plain-uploads"), isError = true)
    }
    val toMove = state.images.toMoveFor(status)
    if (toMove > 0) HintMessage(stringResource(if (state.images.move == CloudImageMove.DECRYPT)
        R.string.pictures_to_decrypt else R.string.pictures_to_encrypt, toMove), Modifier.testTag("pictures-to-move"))
    if (state.changeDropped) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            HintMessage(stringResource(R.string.change_dropped_warning), Modifier.testTag("change-dropped"),
                isError = true)
            ValnookTextButton(stringResource(R.string.notice_ok), vm::dismissChangeDropped,
                Modifier.testTag("change-dropped-ok"))
        }
    }
    if (state.recoveryUnconfirmed && status !is BackupEncryptionState.Off) {
        HintMessage(stringResource(R.string.recovery_unconfirmed_warning), Modifier.testTag("recovery-unconfirmed"),
            isError = true)
    }
    // The dialog shows the first; the sync section shows the second beside its switches.
    state.notice?.takeIf { it != EncryptionNotice.LOCAL_EXPORTS_PLAIN && it != EncryptionNotice.SYNC_STOPPED }?.let {
        HintMessage(noticeText(it), Modifier.testTag("encryption-done"))
    }
    when (status) {
        BackupEncryptionState.Off -> {
            PrimaryButton(stringResource(R.string.encryption_turn_on), vm::startSetup,
                Modifier.fillMaxWidth().testTag("encryption-turn-on"), enabled = !locked)
            if (state.checkingFolder) Working(stringResource(R.string.setup_checking))
        }
        is BackupEncryptionState.On -> OnActions(enabled = !locked, vm)
        BackupEncryptionState.Syncing -> state.syncFailure?.let { SyncFailure(it, locked, vm) }
        is BackupEncryptionState.NeedsAction -> ProblemSection(status.problem, state.busy, vm)
    }
    state.error?.let { HintMessage(errorText(it), Modifier.testTag("encryption-error"), isError = true) }
    SensitiveSyncSection(state, locked, vm)
    DeviceVerificationSection(state, vm, authenticator)
}

/**
 * The last backup failed while a change is on its way to OneDrive. Without automatic backups nothing tries again on
 * its own, so the page says why and offers a backup now.
 */
@Composable
private fun SyncFailure(error: CloudBackupError, busy: Boolean, vm: EncryptionViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        HintMessage(stringResource(if (error == CloudBackupError.AUTH_REQUIRED) R.string.sync_failed_auth
            else R.string.sync_failed), Modifier.testTag("sync-failed"), isError = true)
        ValnookTextButton(stringResource(R.string.sync_retry), vm::retrySync, Modifier.testTag("sync-retry"),
            enabled = !busy)
    }
}

/**
 * The secret inputs of one form. Typed text never outlives the form's composition (a rotation, leaving the step),
 * so marks [vm] holds about earlier text (a broken rule, a mismatch, a failed check, a wrong secret) go when the
 * form is made again, and the text is cleared when the form goes. A new [key] starts the form over.
 */
@Composable
internal fun rememberFormSecrets(vm: EncryptionViewModel, count: Int, key: Any = Unit): List<SecretInput> {
    val inputs = remember(key) { List(count) { SecretInput() } }
    LaunchedEffect(key) { vm.inputsCleared() }
    DisposableEffect(key) { onDispose { inputs.forEach { it.clear() } } }
    return inputs
}

/** The state in a word or two, for the settings entry and this page's status row. */
@Composable
fun encryptionSummaryText(status: BackupEncryptionState): String = stringResource(when (status) {
    BackupEncryptionState.Off -> R.string.encryption_summary_off
    is BackupEncryptionState.On -> R.string.encryption_summary_on
    BackupEncryptionState.Syncing -> R.string.encryption_summary_syncing
    is BackupEncryptionState.NeedsAction -> R.string.encryption_summary_needs_action
})

@Composable
internal fun issueText(issue: PassphraseIssue): String = stringResource(when (issue) {
    PassphraseIssue.UNSUPPORTED_CHARACTER -> R.string.issue_unsupported_character
    PassphraseIssue.TOO_SHORT -> R.string.issue_too_short
    PassphraseIssue.TOO_LONG -> R.string.issue_too_long
    PassphraseIssue.REPEATED -> R.string.issue_repeated
    PassphraseIssue.SEQUENTIAL -> R.string.issue_sequential
    PassphraseIssue.COMMON -> R.string.issue_common
})

@Composable
internal fun errorText(error: EncryptionError): String = stringResource(when (error) {
    EncryptionError.WRONG_SECRET -> R.string.error_wrong_secret
    EncryptionError.INVALID_RECOVERY_KEY -> R.string.error_invalid_recovery_key
    EncryptionError.WEAK_PASSPHRASE -> R.string.error_weak_passphrase
    EncryptionError.CHANGED_ELSEWHERE -> R.string.error_changed_elsewhere
    EncryptionError.SYNCING -> R.string.error_syncing
    EncryptionError.STATE_CHANGED -> R.string.error_state_changed
    EncryptionError.NETWORK -> R.string.error_network
    EncryptionError.OFFLINE -> R.string.error_offline
    EncryptionError.KEY_FILE_INVALID -> R.string.error_key_file_invalid
    EncryptionError.INCOMPATIBLE -> R.string.error_incompatible
    EncryptionError.KEY_STORE_UNAVAILABLE -> R.string.error_key_store_unavailable
    EncryptionError.NOT_ENOUGH_MEMORY -> R.string.error_not_enough_memory
    EncryptionError.DEMO_RESTRICTED -> R.string.error_demo_restricted
    EncryptionError.WEB_ADMIN_ACTIVE -> R.string.error_web_admin_active
    EncryptionError.INTERNAL -> R.string.error_internal
})
