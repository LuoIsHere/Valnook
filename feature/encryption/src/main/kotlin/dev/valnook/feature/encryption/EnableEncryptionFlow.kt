package dev.valnook.feature.encryption

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.valnook.designsystem.GlassCard
import dev.valnook.designsystem.HintMessage
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.RadioRow
import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.SecretField
import dev.valnook.designsystem.SecretMode
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.ValnookTextButton
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import java.util.UUID
import kotlinx.coroutines.delay

/** Turning encryption on, one [SetupStep] at a time. */
@Composable
internal fun EnableEncryptionFlow(setup: SetupState, busy: Boolean, error: EncryptionError?, vm: EncryptionViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
        when (setup.step) {
            SetupStep.INTRO -> Intro(setup.mode, vm)
            SetupStep.PASSPHRASE -> NewPassphrase(setup, busy, vm)
            SetupStep.SECRET -> ExistingSecret(setup.mode, busy, vm)
            SetupStep.SHOW_KEY -> ShowKey(requireNotNull(setup.key), vm)
            SetupStep.CHECK_KEY -> CheckKey(requireNotNull(setup.key), setup.checkFailed, vm)
        }
        if (error != null) HintMessage(errorText(error), Modifier.testTag("encryption-error"), isError = true)
    }
}

@Composable
internal fun StepTitle(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun Buttons(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.md, Alignment.End),
        verticalAlignment = Alignment.CenterVertically) { content() }
}

@Composable
internal fun Working(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.md),
        modifier = Modifier.testTag("setup-working")) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun Paragraphs(vararg texts: String) {
    GlassCard {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.md)) {
            texts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun Intro(mode: EncryptionSetupMode, vm: EncryptionViewModel) {
    StepTitle(stringResource(R.string.setup_intro_title))
    val first = when (mode) {
        EncryptionSetupMode.NEW -> null
        EncryptionSetupMode.REENABLE -> stringResource(R.string.setup_intro_reenable)
        EncryptionSetupMode.JOIN -> stringResource(R.string.setup_intro_join)
    }
    Paragraphs(*listOfNotNull(first, stringResource(R.string.setup_intro_what), stringResource(R.string.setup_intro_loss),
        stringResource(R.string.setup_intro_devices), stringResource(R.string.setup_intro_local_backup)).toTypedArray())
    Buttons {
        SecondaryButton(stringResource(R.string.setup_cancel), vm::back, Modifier.testTag("setup-cancel"))
        PrimaryButton(stringResource(R.string.setup_continue), vm::continueFromIntro, Modifier.testTag("setup-continue"))
    }
}

@Composable
private fun NewPassphrase(setup: SetupState, busy: Boolean, vm: EncryptionViewModel) {
    val (passphrase, again) = rememberFormSecrets(vm, 2)
    StepTitle(stringResource(R.string.setup_passphrase_title))
    if (setup.newKey) HintMessage(stringResource(R.string.setup_new_key_note))
    SecretField(passphrase, stringResource(R.string.setup_passphrase), enabled = !busy,
        error = setup.issue?.let { issueText(it) },
        supporting = stringResource(R.string.setup_passphrase_rules).takeIf { setup.issue == null },
        tag = "secret-passphrase", onChange = { vm.passphraseChanged(passphrase.chars()) })
    SecretField(again, stringResource(R.string.setup_passphrase_again), enabled = !busy,
        error = stringResource(R.string.setup_passphrase_mismatch).takeIf { setup.mismatch },
        tag = "secret-passphrase-again", onChange = { if (setup.mismatch) vm.passphraseChanged(passphrase.chars()) })
    if (busy) Working(stringResource(R.string.setup_working))
    Buttons {
        SecondaryButton(stringResource(R.string.setup_back), vm::back, Modifier.testTag("setup-back"), enabled = !busy)
        PrimaryButton(stringResource(R.string.setup_turn_on), { vm.submitPassphrase(passphrase.chars(), again.chars()) },
            Modifier.testTag("setup-turn-on"),
            enabled = !busy && setup.issue == null && !passphrase.isEmpty && !again.isEmpty)
    }
}

@Composable
private fun ExistingSecret(mode: EncryptionSetupMode, busy: Boolean, vm: EncryptionViewModel) {
    val (input) = rememberFormSecrets(vm, 1)
    var recovery by remember { mutableStateOf(false) }
    StepTitle(stringResource(R.string.setup_secret_title))
    SecretKindChoice(recovery, enabled = !busy) { recovery = it; input.clear() }
    SecretField(input, stringResource(if (recovery) R.string.secret_kind_recovery_key else R.string.secret_kind_passphrase),
        mode = if (recovery) SecretMode.RECOVERY_KEY else SecretMode.PASSPHRASE, enabled = !busy, tag = "secret-existing",
        onChange = vm::secretEdited)
    if (busy) Working(stringResource(R.string.setup_opening))
    if (mode == EncryptionSetupMode.REENABLE) {
        ValnookTextButton(stringResource(R.string.setup_use_new_key), vm::useNewKey, Modifier.testTag("setup-use-new-key"),
            enabled = !busy)
    }
    Buttons {
        SecondaryButton(stringResource(R.string.setup_back), vm::back, Modifier.testTag("setup-back"), enabled = !busy)
        // Opening the key here also turns encryption on for this device.
        PrimaryButton(stringResource(R.string.setup_turn_on), {
            val chars = input.chars()
            vm.submitSecret(if (recovery) BackupUnlock.RecoveryKey(chars) else BackupUnlock.Passphrase(chars))
        }, Modifier.testTag("setup-unlock"), enabled = !busy && !input.isEmpty)
    }
}

/** Passphrase or recovery key, for every place that asks for one. */
@Composable
internal fun SecretKindChoice(recovery: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.selectableGroup()) {
        RadioRow(stringResource(R.string.secret_kind_passphrase), !recovery, { onChange(false) },
            Modifier.testTag("secret-kind-passphrase"), enabled = enabled)
        RadioRow(stringResource(R.string.secret_kind_recovery_key), recovery, { onChange(true) },
            Modifier.testTag("secret-kind-recovery-key"), enabled = enabled)
    }
}

@Composable
internal fun ShowKey(key: NewRecoveryKey, vm: EncryptionViewModel) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf<Boolean?>(null) }
    // A copy that is still on the clipboard goes a minute after copying, and when this step is left. The view model
    // keeps track of it, so recreating the activity (a rotation) is not leaving: the copy stays, and its minute goes on.
    val clip = remember(vm) { vm.keyClip(context) }
    var copies by remember { mutableIntStateOf(0) }
    DisposableEffect(clip) {
        onDispose { if (context.findActivity()?.isChangingConfigurations != true) clip.clear() }
    }
    // Each copy starts its own minute; a copy made before the activity was recreated keeps what is left of its own.
    // In the background the clipboard cannot be read, so a copy whose minute ran out there goes when the app is back.
    LaunchedEffect(clip, copies) {
        val left = clip.untilDue() ?: return@LaunchedEffect
        delay(left)
        clip.clearIfDue()
    }
    LifecycleResumeEffect(clip) {
        clip.clearIfDue()
        onPauseOrDispose {}
    }
    StepTitle(stringResource(R.string.setup_key_title))
    Text(stringResource(R.string.setup_key_body), style = MaterialTheme.typography.bodyMedium)
    RecoveryKeyGroups(key)
    when (copied) {
        true -> HintMessage(stringResource(R.string.setup_key_copied), Modifier.testTag("setup-key-copied"))
        false -> HintMessage(stringResource(R.string.setup_key_copy_failed), isError = true)
        null -> Unit
    }
    Buttons {
        SecondaryButton(stringResource(R.string.setup_key_copy), { copied = clip.copy(key.text); copies++ },
            Modifier.testTag("setup-key-copy"))
        PrimaryButton(stringResource(R.string.setup_key_saved), vm::keySaved, Modifier.testTag("setup-key-saved"))
    }
}

/** The groups three to a line, each after its number, so "group 4" can be found when checking. */
@Composable
internal fun RecoveryKeyGroups(key: NewRecoveryKey) {
    GlassCard(Modifier.testTag("recovery-key")) {
        Column(Modifier.padding(Space.cardInset), verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            key.groups.withIndex().chunked(3).forEach { line ->
                Row(Modifier.fillMaxWidth()) {
                    line.forEach { (index, group) ->
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}", Modifier.width(22.dp), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(group, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
                        }
                    }
                    repeat(3 - line.size) { Row(Modifier.weight(1f)) {} }
                }
            }
        }
    }
}

@Composable
internal fun CheckKey(key: NewRecoveryKey, failed: Boolean, vm: EncryptionViewModel) {
    // Typed like any secret: hidden, kept out of saved state and of the keyboard's learning.
    val answers = rememberFormSecrets(vm, key.checkGroups.size)
    StepTitle(stringResource(R.string.setup_check_title))
    Text(stringResource(R.string.setup_check_body, key.checkGroups[0] + 1, key.checkGroups[1] + 1),
        style = MaterialTheme.typography.bodyMedium)
    key.checkGroups.forEachIndexed { position, group ->
        SecretField(answers[position], stringResource(R.string.setup_check_group, group + 1),
            mode = SecretMode.RECOVERY_KEY, isError = failed, tag = "check-group-$position")
    }
    if (failed) HintMessage(stringResource(R.string.setup_check_failed), Modifier.testTag("setup-check-failed"), isError = true)
    Buttons {
        SecondaryButton(stringResource(R.string.setup_check_show_again), vm::back, Modifier.testTag("setup-show-again"))
        PrimaryButton(stringResource(R.string.setup_check_done), { vm.checkKey(answers.map { it.chars() }) },
            Modifier.testTag("setup-check-done"), enabled = answers.none { it.isEmpty })
    }
}

/**
 * Copies text marked as sensitive, so the system hides it in the clipboard preview, and takes it off the clipboard
 * again on [clear] while it is still this copy there. Each copy gets its own label to tell it from anything copied
 * since. Only on a tap.
 */
internal class SensitiveClip(context: Context) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private var label: String? = null
    private var copiedAt = 0L

    fun copy(text: String): Boolean = try {
        val own = "Valnook ${UUID.randomUUID()}"
        val clip = ClipData.newPlainText(own, text)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        clipboard.setPrimaryClip(clip)
        label = own
        copiedAt = SystemClock.elapsedRealtime()
        true
    } catch (_: Exception) {
        false
    }

    /** [clear] once the last copy has been there for [KEEP_MS]. */
    fun clearIfDue() {
        if (label != null && SystemClock.elapsedRealtime() - copiedAt >= KEEP_MS) clear()
    }

    /** How long until [clearIfDue] clears the last copy: 0 when it is due, null when there is none to clear. */
    fun untilDue(): Long? =
        if (label == null) null else (KEEP_MS - (SystemClock.elapsedRealtime() - copiedAt)).coerceAtLeast(0)

    /**
     * Clears the clipboard when it still holds the last copy; something copied since stays. While the app is in the
     * background the clipboard reads as empty, so the copy is kept in mind for a later call.
     */
    fun clear() {
        val own = label ?: return
        try {
            val current = clipboard.primaryClipDescription ?: return
            if (current.label == own) clipboard.clearPrimaryClip()
        } catch (_: Exception) {
            return
        }
        label = null
    }

    companion object {
        const val KEEP_MS = 60_000L
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

