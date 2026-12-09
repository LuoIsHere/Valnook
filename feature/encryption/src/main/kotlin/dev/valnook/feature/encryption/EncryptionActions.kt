package dev.valnook.feature.encryption

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.DangerButton
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.SecretField
import dev.valnook.designsystem.SecretInput
import dev.valnook.designsystem.SecretMode
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.domain.cloud.CLOUD_BACKUP_RETENTION_COUNT
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionProblem

/** The actions offered while encryption is on. */
@Composable
internal fun OnActions(enabled: Boolean, vm: EncryptionViewModel) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        listOf(ActionKind.CHANGE_PASSPHRASE to R.string.action_change_passphrase,
            ActionKind.REGENERATE_RECOVERY_KEY to R.string.action_regenerate_recovery_key,
            ActionKind.ROTATE_KEY to R.string.action_rotate_key).forEach { (kind, label) ->
            SecondaryButton(stringResource(label), { vm.startAction(kind) },
                Modifier.fillMaxWidth().testTag("action-${kind.name.lowercase()}"), enabled = enabled)
        }
        DangerButton(stringResource(R.string.action_disable), { vm.startAction(ActionKind.DISABLE) },
            Modifier.fillMaxWidth().testTag("action-disable"), enabled = enabled)
    }
}

/** One action while encryption is on: its form, then a new recovery key when it makes one. */
@Composable
internal fun ActionFlow(action: ActionState, busy: Boolean, error: EncryptionError?, vm: EncryptionViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
        when (action.step) {
            ActionStep.FORM -> ActionForm(action, busy, vm)
            ActionStep.SHOW_KEY -> {
                ShowKey(requireNotNull(action.key), vm)
                if (action.kind == ActionKind.REGENERATE_RECOVERY_KEY)
                    HintMessage(stringResource(R.string.action_regenerate_note))
            }
            ActionStep.CHECK_KEY -> CheckKey(requireNotNull(action.key), action.checkFailed, vm)
        }
        if (error != null) HintMessage(errorText(error), Modifier.testTag("encryption-error"), isError = true)
    }
}

@Composable
private fun ActionForm(action: ActionState, busy: Boolean, vm: EncryptionViewModel) {
    val (current, passphrase, again) = rememberFormSecrets(vm, 3, action.kind)
    val kind = action.kind
    StepTitle(stringResource(when (kind) {
        ActionKind.CHANGE_PASSPHRASE -> R.string.action_change_passphrase
        ActionKind.RESET_PASSPHRASE -> R.string.action_reset_title
        ActionKind.REGENERATE_RECOVERY_KEY -> R.string.action_regenerate_recovery_key
        ActionKind.ROTATE_KEY -> R.string.action_rotate_key
        ActionKind.DISABLE -> R.string.action_disable
    }))
    when (kind) {
        ActionKind.CHANGE_PASSPHRASE, ActionKind.RESET_PASSPHRASE -> Paragraphs(stringResource(R.string.action_change_body))
        ActionKind.REGENERATE_RECOVERY_KEY -> Paragraphs(stringResource(R.string.action_regenerate_body))
        ActionKind.ROTATE_KEY -> Paragraphs(stringResource(R.string.action_rotate_body),
            stringResource(R.string.action_rotate_pictures))
        ActionKind.DISABLE -> Paragraphs(stringResource(R.string.action_disable_body))
    }
    val reset = kind == ActionKind.RESET_PASSPHRASE
    SecretField(current, stringResource(if (reset) R.string.secret_kind_recovery_key else R.string.action_current_passphrase),
        mode = if (reset) SecretMode.RECOVERY_KEY else SecretMode.PASSPHRASE, enabled = !busy, tag = "secret-current",
        onChange = vm::secretEdited)
    if (kind == ActionKind.CHANGE_PASSPHRASE) {
        ValnookTextButton(stringResource(R.string.action_forgot_passphrase), vm::forgotPassphrase,
            Modifier.testTag("action-forgot"), enabled = !busy)
    }
    val newPassphrase = kind == ActionKind.CHANGE_PASSPHRASE || reset || kind == ActionKind.ROTATE_KEY
    if (newPassphrase) NewPassphraseFields(passphrase, again, action, busy, vm)
    if (busy) Working(stringResource(R.string.action_working))
    Buttons {
        SecondaryButton(stringResource(R.string.setup_cancel), vm::back, Modifier.testTag("action-cancel"), enabled = !busy)
        val ready = !busy && !current.isEmpty && (!newPassphrase || (!passphrase.isEmpty && !again.isEmpty && action.issue == null))
        val submit = {
            if (newPassphrase) vm.submitNewPassphrase(current.chars(), passphrase.chars(), again.chars())
            else vm.submitPassphraseOnly(current.chars())
        }
        val label = stringResource(when (kind) {
            ActionKind.REGENERATE_RECOVERY_KEY -> R.string.action_regenerate_confirm
            ActionKind.ROTATE_KEY -> R.string.action_rotate_confirm
            ActionKind.DISABLE -> R.string.action_disable_confirm
            else -> R.string.action_save
        })
        if (kind == ActionKind.DISABLE || kind == ActionKind.ROTATE_KEY)
            DangerButton(label, submit, Modifier.testTag("action-submit"), enabled = ready)
        else PrimaryButton(label, submit, Modifier.testTag("action-submit"), enabled = ready)
    }
}

@Composable
private fun NewPassphraseFields(passphrase: SecretInput, again: SecretInput, action: ActionState, busy: Boolean,
    vm: EncryptionViewModel) {
    SecretField(passphrase, stringResource(R.string.action_new_passphrase), enabled = !busy,
        error = action.issue?.let { issueText(it) },
        supporting = stringResource(R.string.setup_passphrase_rules).takeIf { action.issue == null },
        tag = "secret-new", onChange = { vm.passphraseChanged(passphrase.chars()) })
    SecretField(again, stringResource(R.string.action_new_passphrase_again), enabled = !busy,
        error = stringResource(R.string.setup_passphrase_mismatch).takeIf { action.mismatch },
        tag = "secret-new-again", onChange = { if (action.mismatch) vm.passphraseChanged(passphrase.chars()) })
}

/** Why encryption waits for the user, and what can be done about it here. */
@Composable
internal fun ProblemSection(problem: EncryptionProblem, busy: Boolean, vm: EncryptionViewModel) {
    Text(stringResource(when (problem) {
        EncryptionProblem.KEY_REQUIRED -> R.string.problem_key_required
        EncryptionProblem.DISABLED_ELSEWHERE -> R.string.problem_disabled_elsewhere
        EncryptionProblem.DISABLED_UNCONFIRMED -> R.string.problem_disabled_unconfirmed
        EncryptionProblem.KEY_TAMPERED -> R.string.problem_key_tampered
        EncryptionProblem.KEY_MISSING -> R.string.problem_key_missing
        EncryptionProblem.KEY_UNAVAILABLE -> R.string.problem_key_unavailable
    }), Modifier.testTag("encryption-problem"))
    when (problem) {
        EncryptionProblem.KEY_REQUIRED, EncryptionProblem.KEY_UNAVAILABLE -> UnlockForm(busy, vm)
        EncryptionProblem.DISABLED_ELSEWHERE -> DisabledElsewhereForm(busy, vm)
        EncryptionProblem.DISABLED_UNCONFIRMED -> DisabledUnconfirmedForm(busy, vm)
        EncryptionProblem.KEY_TAMPERED -> Unit
        EncryptionProblem.KEY_MISSING -> ReuploadButton(busy, vm)
    }
}

@Composable
private fun UnlockForm(busy: Boolean, vm: EncryptionViewModel) {
    SecretUnlockForm(vm, busy, stringResource(R.string.setup_unlock), "problem-unlock", vm::unlock)
}

/** A passphrase or recovery key, chosen by the user, handed to [onSubmit] as a [BackupUnlock]. */
@Composable
private fun SecretUnlockForm(
    vm: EncryptionViewModel,
    busy: Boolean,
    submitLabel: String,
    submitTag: String,
    onSubmit: (BackupUnlock) -> Unit,
    more: @Composable () -> Unit = {},
) {
    val (input) = rememberFormSecrets(vm, 1)
    var recovery by remember { mutableStateOf(false) }
    SecretKindChoice(recovery, enabled = !busy) { recovery = it; input.clear() }
    SecretField(input, stringResource(if (recovery) R.string.secret_kind_recovery_key else R.string.secret_kind_passphrase),
        mode = if (recovery) SecretMode.RECOVERY_KEY else SecretMode.PASSPHRASE, enabled = !busy, tag = "secret-unlock",
        onChange = vm::secretEdited)
    if (busy) Working(stringResource(R.string.setup_opening))
    Buttons {
        more()
        PrimaryButton(submitLabel, {
            val chars = input.chars()
            onSubmit(if (recovery) BackupUnlock.RecoveryKey(chars) else BackupUnlock.Passphrase(chars))
        }, Modifier.testTag(submitTag), enabled = !busy && !input.isEmpty)
    }
}

/**
 * The folder holds a turned-off key file this device cannot check: confirm it with a secret, or, after a warning,
 * back up without encryption anyway.
 */
@Composable
private fun DisabledUnconfirmedForm(busy: Boolean, vm: EncryptionViewModel) {
    var accepting by rememberSaveable { mutableStateOf(false) }
    SecretUnlockForm(vm, busy, stringResource(R.string.problem_confirm_disabled), "problem-confirm-disabled",
        vm::confirmDisabled) {
        SecondaryButton(stringResource(R.string.problem_accept_disabled), { accepting = true },
            Modifier.testTag("problem-accept-disabled"), enabled = !busy)
    }
    if (accepting) ValnookDialog({ accepting = false }, confirmButton = {
        ValnookTextButton(stringResource(R.string.problem_accept_disabled_confirm), {
            accepting = false
            vm.acceptDisabledUnchecked()
        }, Modifier.testTag("problem-accept-disabled-confirm"))
    }, dismissButton = {
        ValnookTextButton(stringResource(R.string.setup_cancel), { accepting = false })
    }, title = { Text(stringResource(R.string.problem_accept_disabled_title)) },
        text = { Text(stringResource(R.string.problem_accept_disabled_body)) })
}

@Composable
private fun DisabledElsewhereForm(busy: Boolean, vm: EncryptionViewModel) {
    val (input) = rememberFormSecrets(vm, 1)
    SecretField(input, stringResource(R.string.action_current_passphrase), enabled = !busy, tag = "secret-unlock",
        onChange = vm::secretEdited)
    if (busy) Working(stringResource(R.string.action_working))
    Buttons {
        SecondaryButton(stringResource(R.string.problem_disable_here), { vm.disableHere(input.chars()) },
            Modifier.testTag("problem-disable-here"), enabled = !busy && !input.isEmpty)
        PrimaryButton(stringResource(R.string.problem_keep_encrypting), { vm.keepEncrypting(input.chars()) },
            Modifier.testTag("problem-keep-encrypting"), enabled = !busy && !input.isEmpty)
    }
}

@Composable
private fun ReuploadButton(busy: Boolean, vm: EncryptionViewModel) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    if (busy) Working(stringResource(R.string.action_working))
    PrimaryButton(stringResource(R.string.problem_reupload), { confirming = true },
        Modifier.fillMaxWidth().testTag("problem-reupload"), enabled = !busy)
    if (confirming) ValnookDialog({ confirming = false }, confirmButton = {
        ValnookTextButton(stringResource(R.string.problem_reupload_confirm), {
            confirming = false
            vm.reuploadKeyFile()
        }, Modifier.testTag("problem-reupload-confirm"))
    }, dismissButton = {
        ValnookTextButton(stringResource(R.string.setup_cancel), { confirming = false })
    }, title = { Text(stringResource(R.string.problem_reupload_title)) },
        text = { Text(stringResource(R.string.problem_reupload_body)) })
}

@Composable
internal fun noticeText(notice: EncryptionNotice): String = when (notice) {
    EncryptionNotice.LOCAL_EXPORTS_PLAIN -> stringResource(R.string.notice_local_exports_plain)
    EncryptionNotice.PASSPHRASE_CHANGED -> stringResource(R.string.notice_passphrase_changed)
    EncryptionNotice.RECOVERY_KEY_REPLACED -> stringResource(R.string.notice_recovery_key_replaced)
    EncryptionNotice.KEY_ROTATED -> stringResource(R.string.notice_key_rotated)
    EncryptionNotice.DISABLED -> stringResource(R.string.notice_disabled)
    EncryptionNotice.UNLOCKED -> stringResource(R.string.notice_unlocked)
    EncryptionNotice.KEPT_ENCRYPTING -> stringResource(R.string.notice_kept_encrypting)
    EncryptionNotice.KEY_FILE_UPLOADED -> stringResource(R.string.notice_key_file_uploaded)
    EncryptionNotice.DISABLED_CONFIRMED -> stringResource(R.string.notice_disabled_confirmed)
    // OneDrive keeps only the newest backups, so the ones holding it go as new ones come.
    EncryptionNotice.SYNC_STOPPED -> stringResource(R.string.notice_sync_stopped, CLOUD_BACKUP_RETENTION_COUNT)
}
