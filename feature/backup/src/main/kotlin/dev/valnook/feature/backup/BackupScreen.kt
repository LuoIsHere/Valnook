package dev.valnook.feature.backup

import androidx.core.content.edit
import androidx.core.net.toUri
import dev.valnook.designsystem.SwitchRow
import dev.valnook.designsystem.PrimaryButton
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.GlassTextField
import androidx.compose.ui.text.input.KeyboardType
import dev.valnook.designsystem.HintMessage
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.valnook.designsystem.pageContentPadding
import dev.valnook.domain.cloud.*
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.RadioRow
import dev.valnook.designsystem.SecretField
import dev.valnook.designsystem.SecretMode
import dev.valnook.designsystem.ValnookDialog
import dev.valnook.designsystem.rememberSecretInput
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

internal val outputRequestSaver = listSaver<OutputRequest?, String>(
    save = { request -> request?.let { listOf(it.id, it.fileName) } ?: emptyList() },
    restore = { values -> values.takeIf { it.size == 2 }?.let { OutputRequest(it[0], it[1]) } })
internal val cloudDownloadSaver = listSaver<CloudDownloadRequest?, String>(
    save = { request -> request?.let { listOf(it.fileId, it.fileName) } ?: emptyList() },
    restore = { values -> values.takeIf { it.size == 2 }?.let { CloudDownloadRequest(it[0], it[1]) } })

/** The picker made an empty file for a request that no longer exists: remove it rather than leave it behind. */
private fun discardCreated(context: android.content.Context, uri: android.net.Uri?) {
    if (uri != null) runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
}

@Composable
fun BackupScreen(vm: BackupViewModel, demoMode: Boolean, onBillImages: (() -> Unit)? = null,
    onEncryption: (() -> Unit)? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    // Kept across a recreation while the system picker is open, or its answer would find nothing to write.
    var backupRequest by rememberSaveable(stateSaver = outputRequestSaver) { mutableStateOf<OutputRequest?>(null) }
    var workbookRequest by rememberSaveable(stateSaver = outputRequestSaver) { mutableStateOf<OutputRequest?>(null) }
    var cloudDownload by rememberSaveable(stateSaver = cloudDownloadSaver) { mutableStateOf<CloudDownloadRequest?>(null) }
    val activity = LocalContext.current.findActivity()
    // Not application/zip: an encrypted backup is not a ZIP, and with a ZIP type document providers append ".zip"
    // to the .val_backup name. The generic type keeps the name as offered.
    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val request = backupRequest
        if (request == null) discardCreated(context, uri)
        else if (uri != null) vm.createBackup(request,
            { context.contentResolver.openOutputStream(uri, "w") },
            savedName = savedName(context, uri),
            openInput = { context.contentResolver.openInputStream(uri) })
        backupRequest = null
    }
    val workbookLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri ->
        val request = workbookRequest
        if (request == null) discardCreated(context, uri)
        else if (uri != null) vm.exportWorkbook(request,
            { context.contentResolver.openOutputStream(uri, "w") },
            savedName = savedName(context, uri),
            openInput = { context.contentResolver.openInputStream(uri) })
        workbookRequest = null
    }
    val downloadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val request = cloudDownload
        if (request == null) discardCreated(context, uri)
        else if (uri != null) vm.downloadCloudBackup(request) { context.contentResolver.openOutputStream(uri, "w") }
        cloudDownload = null
    }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.prepareRestore(displayName(context, uri)) { context.contentResolver.openInputStream(uri) }
    }

    // Dialogs about OneDrive and pictures; "don't remind me" for the keep-the-screen-on reminder stays on this device.
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var reminder by rememberSaveable { mutableStateOf<String?>(null) }
    var disconnecting by rememberSaveable { mutableStateOf(false) }
    val prompts = remember(context) { context.getSharedPreferences("valnook_backup_prompts", android.content.Context.MODE_PRIVATE) }
    fun withReminder(kind: String, count: Int, action: () -> Unit) {
        if (count > FOREGROUND_REMINDER_ABOVE && !prompts.getBoolean("foreground_reminder_off", false)) reminder = kind else action()
    }
    var plainHintOff by remember(prompts) { mutableStateOf(prompts.getBoolean("plain_backups_hint_off", false)) }
    val encryptionOn = state.encryption is BackupEncryptionState.On
    val backupNow = { withReminder("upload", if (state.images.noticeNeeded) 0 else state.images.notUploaded, vm::backupToCloud) }
    val fetchAll = { withReminder("fetch", state.images.onlyInCloud, vm::fetchAllImages) }

    val listState = rememberLazyListState()
    // Local feedback follows the description, the create/restore buttons (non-demo) and the Excel button.
    val feedbackIndex = if (demoMode) 2 else 4
    val hasFeedback = state.busy || state.completedFile != null || state.preview != null ||
        state.restoreResult != null || state.error != null
    LaunchedEffect(state.preview?.candidateId, state.challenge, state.completedFile, state.restoreResult, state.error) {
        // Bring the feedback back only when the reader has scrolled past all of it, e.g. into the OneDrive list.
        val visible = listState.layoutInfo.visibleItemsInfo
        if (hasFeedback && listState.firstVisibleItemIndex > feedbackIndex &&
            visible.none { (it.key as? String)?.startsWith("feedback-") == true })
            listState.animateScrollToItem(feedbackIndex)
    }

    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = pageContentPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.md)) {
        item { Text(if (demoMode) stringResource(R.string.backup_demo_description)
            else stringResource(R.string.backup_description), style = MaterialTheme.typography.bodyMedium) }
        state.encryption?.let { encryption -> item { EncryptionRow(encryption, onEncryption) } }
        if (!demoMode) {
            item { PrimaryButton(onClick = {
                vm.backupRequest().also { backupRequest = it; backupLauncher.launch(it.fileName) }
            }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("backup-create")) {
                Text(stringResource(R.string.backup_create_local))
            } }
            item { PrimaryButton(onClick = {
                restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("backup-restore")) {
                Text(stringResource(R.string.backup_restore))
            } }
        }
        item { PrimaryButton(onClick = {
            vm.workbookRequest().also { workbookRequest = it; workbookLauncher.launch(it.fileName) }
        }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("backup-export-excel")) {
            Text(if (demoMode) stringResource(R.string.backup_export_demo_excel)
                else stringResource(R.string.backup_export_excel))
        } }
        if (onBillImages != null && !demoMode) item {
            TextButton(onBillImages, Modifier.fillMaxWidth().testTag("backup-bill-images")) { Text(stringResource(R.string.bill_images_title)) }
        }
        if (state.busy) item(key = "feedback-progress") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                CircularProgressIndicator(Modifier.padding(4.dp))
                Text(stageLabel(state.stage))
            }
        }
        state.completedFile?.let { result -> item(key = "feedback-completed") { Text(stringResource(
            if (result.outputVerified) R.string.backup_saved_verified else R.string.backup_saved_unverified,
            result.fileName), Modifier.testTag("backup-completed"), color = MaterialTheme.colorScheme.primary) } }
        if (state.completedFile != null && state.completedBackup && state.images.onDevice > 0) item(key = "feedback-no-pictures") {
            Text(stringResource(R.string.backup_local_no_pictures, state.images.onDevice), Modifier.testTag("backup-no-pictures"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.preview?.let { preview ->
            item(key = "feedback-preview-divider") { HorizontalDivider() }
            item(key = "feedback-preview-title") { Text(stringResource(R.string.backup_restore_preview), Modifier.testTag("backup-restore-preview"),
                style = MaterialTheme.typography.titleMedium) }
            item(key = "feedback-preview-source") { PreviewRow(stringResource(R.string.backup_source), preview.sourceName) }
            item(key = "feedback-preview-created") { PreviewRow(stringResource(R.string.backup_created), backupTimeText(preview.createdAtUtc)) }
            item(key = "feedback-preview-versions") { PreviewRow(stringResource(R.string.backup_versions),
                "${preview.appVersion} · ${preview.internalBuildRevision} · DB ${preview.databaseSchemaVersion} · F${preview.formatVersion}/D${preview.dataSchemaVersion}") }
            item(key = "feedback-preview-counts") { PreviewRow(stringResource(R.string.backup_counts),
                "${preview.accountCount} / ${preview.cashAccountCount} / ${preview.tradeCount} / ${preview.auditEventCount}") }
            item(key = "feedback-preview-warning") { Text(stringResource(
                if (preview.encrypted || encryptionOn) R.string.backup_overwrite_warning_encrypted
                else R.string.backup_overwrite_warning), color = MaterialTheme.colorScheme.error) }
            item(key = "feedback-preview-fx") { Text(stringResource(R.string.backup_fx_switch_kept),
                Modifier.testTag("backup-preview-fx"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item(key = "feedback-preview-pictures") { Text(stringResource(R.string.backup_preview_pictures),
                Modifier.testTag("backup-preview-pictures"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            // A plain backup from a folder that is encrypted now: its pictures need the folder's key to come back.
            if (!preview.encrypted && !encryptionOn && state.cloud.backups.any { it.encrypted })
                item(key = "feedback-preview-pictures-encrypted") {
                    Text(stringResource(R.string.backup_preview_pictures_encrypted),
                        Modifier.testTag("backup-preview-pictures-encrypted"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            if (!preview.auditCoverageComplete) item(key = "feedback-preview-audit") { Text(stringResource(R.string.backup_audit_incomplete),
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (state.challenge == null) item(key = "feedback-preview-actions") { Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                TextButton(vm::cancelRestore, enabled = !state.busy, modifier = Modifier.testTag("backup-cancel-restore")) {
                    Text(stringResource(R.string.backup_cancel)) }
                PrimaryButton(vm::requestChallenge, enabled = !state.busy, modifier = Modifier.testTag("backup-continue")) {
                    Text(stringResource(R.string.backup_continue))
                }
            } }
        }
        state.challenge?.let { challenge ->
            item(key = "feedback-challenge-code") { Text(stringResource(R.string.backup_confirmation_code, challenge.value),
                style = MaterialTheme.typography.titleLarge) }
            item(key = "feedback-challenge-input") { GlassTextField(state.confirmation, vm::updateConfirmation,
                stringResource(R.string.backup_confirmation_input), Modifier.fillMaxWidth(),
                // The code mixes letters and digits; the field turns letters upper case.
                enabled = !state.busy, keyboardType = KeyboardType.Ascii) }
            item(key = "feedback-challenge-actions") { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                TextButton(vm::cancelRestore, enabled = !state.busy, modifier = Modifier.testTag("backup-cancel-restore")) {
                    Text(stringResource(R.string.backup_cancel)) }
                PrimaryButton(vm::commitRestore, enabled = !state.busy && state.confirmation.length == 6,
                    modifier = Modifier.testTag("backup-confirm-restore")) {
                    Text(stringResource(R.string.backup_confirm_restore))
                }
            } }
        }
        state.restoreResult?.let { result ->
            item(key = "feedback-restored") {
                val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(stringResource(R.string.backup_restored, backupTimeText(result.committedAtUtc)),
                        color = MaterialTheme.colorScheme.primary)
                    result.ledgerTimeZoneChanged?.let { zoneId ->
                        val label = runCatching {
                            dev.valnook.designsystem.formatLedgerZoneShort(java.time.ZoneId.of(zoneId), locale)
                        }.getOrDefault(zoneId)
                        Text(stringResource(R.string.backup_tz_changed, label),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    result.ledgerTimeZoneFallback?.let { zoneId ->
                        val label = runCatching {
                            dev.valnook.designsystem.formatLedgerZoneShort(java.time.ZoneId.of(zoneId), locale)
                        }.getOrDefault(zoneId)
                        Text(stringResource(R.string.backup_tz_fallback, label),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        state.error?.let { item(key = "feedback-error") { HintMessage(errorLabel(it), Modifier.testTag("backup-error"), isError = true) } }
        if (state.error in ENCRYPTION_ERRORS && onEncryption != null) item(key = "feedback-encryption") {
            TextButton(onEncryption, Modifier.testTag("backup-open-encryption")) { Text(stringResource(R.string.cloud_open_encryption)) }
        }
        if (!demoMode) {
            item { HorizontalDivider() }
            item {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    // A plain cloud in blue, not the OneDrive logo; lighter on a dark page so it stays clear.
                    val cloudBlue = if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF4FA8F0)
                        else Color(0xFF0078D4)
                    FaIcon(FaIcons.cloud, modifier = Modifier.size(24.dp).testTag("cloud-title-icon"), tint = cloudBlue)
                    Text(stringResource(R.string.cloud_title), style = MaterialTheme.typography.titleLarge)
                }
            }
            if (!state.cloud.connected) {
                item { PrimaryButton({ notice = "connect" },
                    enabled = !state.cloudBusy, modifier = Modifier.fillMaxWidth().testTag("cloud-connect")) {
                    Text(stringResource(R.string.cloud_connect))
                } }
            } else {
                item { Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(state.cloud.accountDisplay.orEmpty(), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.fillMaxWidth().testTag("cloud-account-display"),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(state.cloud.folderName.orEmpty(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton({ notice = "read" }, Modifier.testTag("cloud-notice-open"),
                        contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.cloud_notice_open)) }
                } }
                // A tap while a backup runs, pictures included, would start nothing: that run goes on.
                val backupRunning = state.cloud.attemptState in RUNNING_ATTEMPTS || state.images.checking ||
                    state.images.uploading != null || state.images.moving != null
                // Uploads and moves show their counts with the pictures below; the rest of the check shows here.
                val checkingPictures = state.images.checking && state.images.uploading == null && state.images.moving == null
                item { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    PrimaryButton(backupNow, enabled = !state.cloudBusy && !backupRunning,
                        modifier = Modifier.weight(1f).testTag("cloud-backup-now")) {
                        Text(stringResource(R.string.cloud_backup_now))
                    }
                    TextButton(vm::refreshCloudBackups, enabled = !state.cloudBusy,
                        modifier = Modifier.weight(1f)) { Text(stringResource(R.string.cloud_refresh)) }
                } }
                if (state.cloud.attemptState in RUNNING_ATTEMPTS || checkingPictures) item(key = "cloud-backup-progress") {
                    Column(Modifier.fillMaxWidth().testTag("cloud-backup-progress"),
                        verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (state.cloud.attemptState in RUNNING_ATTEMPTS) statusLabel(state.cloud.attemptState)
                            else stringResource(R.string.cloud_status_checking_pictures), Modifier.testTag("cloud-backup-step"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                item { SwitchRow(stringResource(R.string.cloud_automatic), state.cloud.automaticEnabled, vm::setAutomatic,
                    enabled = !state.cloudBusy && state.cloud.pauseReason == BackupPauseReason.NONE,
                    contentPadding = PaddingValues(vertical = Space.xs)) {
                    pauseLabel(state.cloud.pauseReason)?.let { Text(it, Modifier.testTag("cloud-pause-reason"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                } }
                if (state.cloud.pauseReason.fromKey && onEncryption != null) item {
                    PrimaryButton(onEncryption, modifier = Modifier.fillMaxWidth().testTag("cloud-open-encryption")) {
                        Text(stringResource(R.string.cloud_open_encryption))
                    }
                }
                if (state.cloud.plainBackupsSinceEncryption) item {
                    HintMessage(stringResource(R.string.cloud_plain_uploads_warning), Modifier.testTag("cloud-plain-uploads"),
                        isError = true)
                }
                if (state.cloud.pauseReason == BackupPauseReason.AFTER_RESTORE) item {
                    PrimaryButton(vm::resumeAutomatic, enabled = !state.cloudBusy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cloud_resume_automatic))
                    }
                }
                item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                    GlassTextField(state.intervalDraft, vm::updateIntervalDraft,
                        stringResource(R.string.cloud_interval_hours), Modifier.weight(1f),
                        enabled = !state.cloudBusy, keyboardType = KeyboardType.Number)
                    PrimaryButton(vm::saveInterval, enabled = !state.cloudBusy) {
                        Text(stringResource(R.string.cloud_save_interval))
                    }
                } }
                if (state.cloud.latestError == CloudBackupError.AUTH_REQUIRED || state.cloudError == CloudBackupError.AUTH_REQUIRED) item {
                    PrimaryButton({ activity?.let(vm::connect) }, enabled = !state.cloudBusy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cloud_connect))
                    }
                }
                item { CloudStatus(state.cloud.attemptState, state.cloud.latestError, state.cloud.lastSuccessAtUtc,
                    state.cloud.nextDueAtUtc, state.cloud.cleanupIncomplete) }
                item { CloudImagesSection(state.images, state.encryption, state.cloudBusy,
                    onNotice = { notice = "read" },
                    onStop = vm::stopImageTransfer, onFetchAll = fetchAll) }
                item { HorizontalDivider() }
                item { Text(stringResource(R.string.cloud_backups), style = MaterialTheme.typography.titleMedium) }
                // Once an encrypted backup is checked in OneDrive, the plain ones left there are worth deleting.
                if (encryptionOn && !plainHintOff &&
                    state.cloud.backups.any { it.encrypted && it.verificationState == "verified" } &&
                    state.cloud.backups.any { !it.encrypted }) item {
                    Column(Modifier.testTag("cloud-plain-backups-left")) {
                        HintMessage(stringResource(R.string.cloud_plain_backups_left))
                        TextButton({
                            prompts.edit { putBoolean("plain_backups_hint_off", true) }
                            plainHintOff = true
                        }) { Text(stringResource(R.string.cloud_plain_backups_dismiss)) }
                    }
                }
                state.cloud.backupsRefreshedAtUtc?.let { refreshed -> item {
                    Text(stringResource(R.string.cloud_backups_refreshed, backupTimeText(refreshed)),
                        Modifier.testTag("cloud-backups-refreshed"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } }
                if (state.cloud.backups.isEmpty()) item {
                    Text(stringResource(if (state.cloud.backupsRefreshedAtUtc == null) R.string.cloud_backups_not_fetched
                        else R.string.cloud_no_backups), Modifier.testTag("cloud-backups-empty"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(state.cloud.backups.size, key = { state.cloud.backups[it].fileId }) { index ->
                    val value = state.cloud.backups[index]
                    CloudBackupItem(
                        value = value,
                        expanded = state.selectedCloudBackupId == value.fileId,
                        // A cloud restore fills the same preview as a local one: not while a local job runs.
                        busy = state.cloudBusy || state.busy,
                        onToggle = { vm.toggleCloudBackup(value.fileId) },
                        onDownload = {
                            vm.cloudDownloadRequest(value).also {
                                cloudDownload = it
                                downloadLauncher.launch(it.fileName)
                            }
                        },
                        onRestore = { vm.prepareCloudRestore(value) }
                    )
                }
                item { TextButton({ if (state.images.onlyInCloud > 0) disconnecting = true else vm.disconnect() }, enabled = !state.cloudBusy,
                    modifier = Modifier.fillMaxWidth().testTag("cloud-disconnect")) { Text(stringResource(R.string.cloud_disconnect)) } }
                item { TextButton({ vm.manageAuthorization { url -> context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, url.toUri()).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }, enabled = !state.cloudBusy,
                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cloud_revoke)) } }
            }
        }
        if (state.cloudBusy) item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                CircularProgressIndicator(Modifier.padding(4.dp))
                Text(stringResource(R.string.cloud_working))
            }
        }
        state.cloudError?.let { item { HintMessage(cloudErrorLabel(it), isError = true) } }
        val notFetched = state.images.onlyInCloud
        if (state.disconnectHeld && notFetched > 0) item {
            HintMessage(pluralStringResource(R.plurals.cloud_disconnect_held, notFetched, notFetched),
                Modifier.testTag("cloud-disconnect-held"))
        }
        if (!demoMode) item {
            Text(stringResource(R.string.cloud_microsoft_attribution),
                modifier = Modifier.fillMaxWidth().padding(top = Space.lg).testTag("cloud-microsoft-attribution"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    notice?.let { kind ->
        OneDriveNoticeDialog(connecting = kind == "connect", encrypted = encryptionOn, onCancel = { notice = null }, onAccept = {
            notice = null
            vm.acknowledgeImageNotice()
            if (kind == "connect") activity?.let(vm::connect)
        })
    }
    reminder?.let { kind ->
        ForegroundReminderDialog(if (kind == "fetch") state.images.onlyInCloud else state.images.notUploaded, fetching = kind == "fetch",
            onCancel = { reminder = null }, onContinue = { off ->
                if (off) prompts.edit { putBoolean("foreground_reminder_off", true) }
                reminder = null
                if (kind == "fetch") vm.fetchAllImages() else vm.backupToCloud()
            })
    }
    state.secretPrompt?.let { prompt -> RestoreSecretDialog(prompt, state.busy, vm) }
    if (state.keyReplacePrompt) ValnookDialog(vm::dismissKeyReplace, confirmButton = {
        TextButton(vm::confirmKeyReplace, Modifier.testTag("backup-key-replace-confirm")) {
            Text(stringResource(R.string.backup_key_replace_confirm))
        }
    }, Modifier.testTag("backup-key-replace"), dismissButton = {
        TextButton(vm::declineKeyReplace, Modifier.testTag("backup-key-replace-cancel")) {
            Text(stringResource(R.string.backup_cancel))
        }
    }, title = { Text(stringResource(R.string.backup_key_replace_title)) },
        text = { Text(stringResource(R.string.backup_key_replace_body)) })
    if (disconnecting) DisconnectPicturesDialog(state.images.onlyInCloud,
        onFetch = { disconnecting = false; vm.fetchThenDisconnect() },
        onDisconnect = { disconnecting = false; vm.disconnect() },
        onCancel = { disconnecting = false })
}

@Composable private fun CloudBackupItem(value: CloudBackupDescriptor, expanded: Boolean, busy: Boolean,
    onToggle: () -> Unit, onDownload: () -> Unit, onRestore: () -> Unit) {
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        CloudBackupRow(value, expanded, onToggle)
        AnimatedVisibility(visible = expanded,
            enter = expandVertically(animationSpec = tween(160)) + fadeIn(tween(100)),
            exit = shrinkVertically(animationSpec = tween(130)) + fadeOut(tween(80))) {
            CloudBackupDetail(value, busy, onDownload, onRestore)
        }
        HorizontalDivider()
    }
}

@Composable private fun CloudBackupRow(value: CloudBackupDescriptor, expanded: Boolean, onClick: () -> Unit) {
    val arrowRotation by animateFloatAsState(if (expanded) 180f else 0f, tween(160),
        label = "cloud-backup-arrow")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
        .testTag("cloud-backup-${value.fileId}").padding(vertical = Space.sm),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(backupTimeText(value.snapshotCreatedAtUtc.ifBlank { value.driveCreatedAtUtc }), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(value.fileName, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(if (value.verificationState == "verified") stringResource(R.string.cloud_verified)
            else stringResource(R.string.cloud_unverified), style = MaterialTheme.typography.labelMedium,
            color = if (value.verificationState == "verified") MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error)
        FaIcon(FaIcons.chevronDown,
            contentDescription = stringResource(if (expanded) R.string.cloud_collapse_detail
                else R.string.cloud_expand_detail),
            modifier = Modifier.padding(start = Space.sm).size(16.dp).rotate(arrowRotation))
    }
}

@Composable private fun CloudBackupDetail(value: CloudBackupDescriptor, busy: Boolean,
    onDownload: () -> Unit, onRestore: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("cloud-backup-detail-${value.fileId}")
        .padding(start = Space.md, end = Space.md, bottom = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        PreviewRow(stringResource(R.string.backup_created), backupTimeText(value.snapshotCreatedAtUtc))
        PreviewRow(stringResource(R.string.cloud_drive_created), backupTimeText(value.driveCreatedAtUtc))
        PreviewRow(stringResource(R.string.cloud_file_size), value.byteCount.toString())
        PreviewRow(stringResource(R.string.backup_versions),
            "${value.appVersion} · ${value.internalBuildRevision} · DB ${value.databaseSchemaVersion} · F${value.formatVersion}/D${value.dataSchemaVersion}")
        if (!value.compatible) Text(stringResource(R.string.cloud_incompatible), color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
            TextButton(onDownload, enabled = !busy, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.cloud_download))
            }
            PrimaryButton(onRestore,
                enabled = !busy && value.compatible && value.verificationState == "verified",
                modifier = Modifier.weight(1f).testTag("cloud-restore-${value.fileId}")) {
                Text(stringResource(R.string.cloud_restore))
            }
        }
    }
}

@Composable private fun CloudStatus(status: BackupAttemptState, latestError: CloudBackupError?,
    lastSuccess: String?, next: String?, cleanupIncomplete: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        PreviewRow(stringResource(R.string.cloud_latest_result), statusLabel(status))
        if (latestError != null && status in FAILED_ATTEMPTS) Text(cloudFailureReason(latestError),
            Modifier.testTag("cloud-latest-reason"),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        PreviewRow(stringResource(R.string.cloud_last_success), lastSuccess?.let(::backupTimeText) ?: stringResource(R.string.cloud_never))
        PreviewRow(stringResource(R.string.cloud_next_estimated), next?.let(::backupTimeText) ?: stringResource(R.string.cloud_not_scheduled))
        if (cleanupIncomplete) Text(stringResource(R.string.cloud_cleanup_incomplete),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun PreviewRow(label: String, value: String) {
    Column { Text(label, style = MaterialTheme.typography.labelMedium); Text(value) }
}

@Composable private fun statusLabel(value: BackupAttemptState): String = when (value) {
    BackupAttemptState.IDLE -> stringResource(R.string.cloud_status_idle)
    BackupAttemptState.CONNECTING -> stringResource(R.string.cloud_status_connecting)
    BackupAttemptState.PREPARING -> stringResource(R.string.cloud_status_preparing)
    BackupAttemptState.WAITING_NETWORK -> stringResource(R.string.cloud_status_waiting_network)
    BackupAttemptState.WAITING_NETWORK_TIME -> stringResource(R.string.cloud_status_waiting_time)
    BackupAttemptState.AUTH_REQUIRED -> stringResource(R.string.cloud_status_auth)
    BackupAttemptState.UPLOADING -> stringResource(R.string.cloud_status_uploading)
    BackupAttemptState.VERIFYING -> stringResource(R.string.cloud_status_verifying)
    BackupAttemptState.SUCCEEDED -> stringResource(R.string.cloud_status_success)
    BackupAttemptState.PREPARATION_FAILED, BackupAttemptState.FAILED -> stringResource(R.string.cloud_status_failed)
    BackupAttemptState.UNKNOWN_RESULT -> stringResource(R.string.cloud_status_unknown)
    BackupAttemptState.CANCELLED -> stringResource(R.string.cloud_status_cancelled)
}

@Composable private fun stageLabel(stage: dev.valnook.domain.portability.PortabilityStage?): String = when (stage) {
    dev.valnook.domain.portability.PortabilityStage.PREPARING_SNAPSHOT -> stringResource(R.string.backup_stage_snapshot)
    dev.valnook.domain.portability.PortabilityStage.WRITING_PACKAGE -> stringResource(R.string.backup_stage_package)
    dev.valnook.domain.portability.PortabilityStage.VALIDATING_PACKAGE,
    dev.valnook.domain.portability.PortabilityStage.VALIDATING_INPUT -> stringResource(R.string.backup_stage_validate)
    dev.valnook.domain.portability.PortabilityStage.COPYING_OUTPUT,
    dev.valnook.domain.portability.PortabilityStage.COPYING_INPUT -> stringResource(R.string.backup_stage_copy)
    dev.valnook.domain.portability.PortabilityStage.RESTORING -> stringResource(R.string.backup_stage_restore)
    dev.valnook.domain.portability.PortabilityStage.WRITING_WORKBOOK -> stringResource(R.string.backup_stage_workbook)
    else -> stringResource(R.string.backup_stage_working)
}

@Composable private fun pauseLabel(reason: BackupPauseReason): String? = when (reason) {
    BackupPauseReason.NONE -> null
    BackupPauseReason.AFTER_RESTORE -> stringResource(R.string.cloud_paused_after_restore)
    BackupPauseReason.KEY_REQUIRED -> stringResource(R.string.cloud_paused_key_required)
    BackupPauseReason.KEY_DISABLED_ELSEWHERE -> stringResource(R.string.cloud_paused_key_disabled_elsewhere)
    BackupPauseReason.KEY_DISABLED_UNCONFIRMED -> stringResource(R.string.cloud_paused_key_disabled_unconfirmed)
    BackupPauseReason.KEY_TAMPERED -> stringResource(R.string.cloud_paused_key_tampered)
    BackupPauseReason.KEY_MISSING -> stringResource(R.string.cloud_paused_key_missing)
    BackupPauseReason.KEY_UNAVAILABLE -> stringResource(R.string.cloud_paused_key_unavailable)
}

/** Backup encryption in a word, opening the Encryption page; the switch itself lives only there. */
@Composable private fun EncryptionRow(encryption: BackupEncryptionState, onEncryption: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .then(if (onEncryption != null) Modifier.clickable(onClick = onEncryption) else Modifier)
        .testTag("backup-encryption-row").padding(vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically) {
        FaIcon(dev.valnook.core.designsystem.R.drawable.fa_shield_halved, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(Space.md))
        Text(stringResource(R.string.backup_encryption_row), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(when (encryption) {
            BackupEncryptionState.Off -> R.string.backup_encryption_off
            is BackupEncryptionState.On -> R.string.backup_encryption_on
            BackupEncryptionState.Syncing -> R.string.backup_encryption_syncing
            is BackupEncryptionState.NeedsAction -> R.string.backup_encryption_needs_action
        }), style = MaterialTheme.typography.bodyMedium, color = if (encryption is BackupEncryptionState.NeedsAction)
            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (onEncryption != null) FaIcon(FaIcons.chevronRight, modifier = Modifier.padding(start = Space.sm).size(14.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Asks for the secret of an encrypted backup being restored; a wrong one keeps the dialog open. */
@Composable private fun RestoreSecretDialog(prompt: SecretPrompt, busy: Boolean, vm: BackupViewModel) {
    val input = rememberSecretInput()
    var recovery by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { input.clear() } }
    val open = {
        val chars = input.chars()
        vm.submitSecret(if (recovery) BackupUnlock.RecoveryKey(chars) else BackupUnlock.Passphrase(chars))
    }
    ValnookDialog(vm::cancelSecret, confirmButton = {
        TextButton(open, Modifier.testTag("backup-secret-open"), enabled = !busy && !input.isEmpty) {
            Text(stringResource(R.string.backup_secret_open))
        }
    }, Modifier.testTag("backup-secret"), dismissButton = {
        TextButton(vm::cancelSecret, Modifier.testTag("backup-secret-cancel"), enabled = !busy) {
            Text(stringResource(R.string.backup_cancel))
        }
    }, title = { Text(stringResource(R.string.backup_secret_title)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(stringResource(R.string.backup_secret_body))
            Column(Modifier.selectableGroup()) {
                RadioRow(stringResource(R.string.backup_secret_passphrase), !recovery, { recovery = false; input.clear() },
                    Modifier.testTag("backup-secret-kind-passphrase"), enabled = !busy)
                RadioRow(stringResource(R.string.backup_secret_recovery_key), recovery, { recovery = true; input.clear() },
                    Modifier.testTag("backup-secret-kind-recovery-key"), enabled = !busy)
            }
            SecretField(input, stringResource(if (recovery) R.string.backup_secret_recovery_key
                else R.string.backup_secret_passphrase), mode = if (recovery) SecretMode.RECOVERY_KEY else SecretMode.PASSPHRASE,
                enabled = !busy, error = stringResource(R.string.backup_secret_wrong).takeIf { prompt.wrong },
                tag = "backup-secret-input")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn))
}

@Composable private fun errorLabel(error: PortabilityErrorCode): String = when (error) {
    PortabilityErrorCode.INVALID_ARCHIVE, PortabilityErrorCode.MISSING_FILE,
    PortabilityErrorCode.UNEXPECTED_FILE, PortabilityErrorCode.DUPLICATE_ENTRY -> stringResource(R.string.backup_error_invalid)
    PortabilityErrorCode.INCOMPATIBLE_VERSION, PortabilityErrorCode.UNKNOWN_FEATURE -> stringResource(R.string.backup_error_version)
    PortabilityErrorCode.HASH_MISMATCH, PortabilityErrorCode.RECORD_COUNT_MISMATCH,
    PortabilityErrorCode.SUMMARY_MISMATCH -> stringResource(R.string.backup_error_corrupt)
    PortabilityErrorCode.STALE_PREVIEW -> stringResource(R.string.backup_error_stale)
    PortabilityErrorCode.CONFIRMATION_MISMATCH, PortabilityErrorCode.CONFIRMATION_REQUIRED -> stringResource(R.string.backup_error_confirmation)
    PortabilityErrorCode.LIMIT_EXCEEDED, PortabilityErrorCode.WORKBOOK_LIMIT -> stringResource(R.string.backup_error_limit)
    PortabilityErrorCode.STORAGE_FULL -> stringResource(R.string.backup_error_space)
    PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE -> stringResource(R.string.backup_error_key_unavailable)
    PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING -> stringResource(R.string.backup_error_encryption_change_pending)
    PortabilityErrorCode.WRONG_SECRET -> stringResource(R.string.backup_error_wrong_secret)
    else -> stringResource(R.string.backup_error_generic)
}

/** Errors the Encryption page deals with; the message links to it. */
private val ENCRYPTION_ERRORS =
    setOf(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE, PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING)

private val FAILED_ATTEMPTS = setOf(BackupAttemptState.FAILED, BackupAttemptState.PREPARATION_FAILED,
    BackupAttemptState.UNKNOWN_RESULT)

/** A backup run on its way, before its pictures; those show their own progress with the pictures. */
private val RUNNING_ATTEMPTS = setOf(BackupAttemptState.CONNECTING, BackupAttemptState.PREPARING,
    BackupAttemptState.UPLOADING, BackupAttemptState.VERIFYING)

/** Reason for a finished backup attempt; the failure kinds the coordinator records get their own wording. */
@Composable fun cloudFailureReason(error: CloudBackupError): String = when (error) {
    CloudBackupError.UPLOAD_FAILED -> stringResource(R.string.cloud_reason_upload)
    CloudBackupError.UPLOAD_UNKNOWN -> stringResource(R.string.cloud_reason_unknown)
    CloudBackupError.VERIFY_FAILED -> stringResource(R.string.cloud_reason_verify)
    CloudBackupError.LOCAL_PREPARATION_FAILED -> stringResource(R.string.cloud_reason_prepare)
    else -> cloudErrorLabel(error)
}

@Composable private fun cloudErrorLabel(error: CloudBackupError): String = when (error) {
    CloudBackupError.NO_NETWORK -> stringResource(R.string.cloud_error_no_network)
    CloudBackupError.NETWORK_TIME_UNAVAILABLE -> stringResource(R.string.cloud_error_network_time)
    CloudBackupError.AUTH_REQUIRED -> stringResource(R.string.cloud_error_auth_required)
    CloudBackupError.AUTH_NOT_CONFIGURED -> stringResource(R.string.cloud_error_config)
    CloudBackupError.CLOUD_QUOTA -> stringResource(R.string.cloud_error_quota)
    CloudBackupError.RATE_LIMITED -> stringResource(R.string.cloud_error_rate)
    CloudBackupError.AUTH_FAILED -> stringResource(R.string.cloud_error_auth_failed)
    CloudBackupError.DRIVE_PERMISSION -> stringResource(R.string.cloud_error_drive_permission)
    CloudBackupError.DRIVE_FOLDER_NOT_FOUND -> stringResource(R.string.cloud_error_drive_missing)
    CloudBackupError.INVALID_INTERVAL -> stringResource(R.string.cloud_error_interval)
    CloudBackupError.BACKUP_INCOMPATIBLE -> stringResource(R.string.cloud_incompatible)
    CloudBackupError.BACKUP_NOT_FOUND -> stringResource(R.string.cloud_error_backup_gone)
    CloudBackupError.LOW_STORAGE -> stringResource(R.string.backup_error_space)
    CloudBackupError.RETENTION_CLEANUP_FAILED -> stringResource(R.string.cloud_cleanup_incomplete)
    else -> stringResource(R.string.cloud_error_generic)
}

// The name the provider gives the document; the picker may have changed the suggested one.
private fun savedName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }

private fun displayName(context: android.content.Context, uri: Uri): String =
    savedName(context, uri) ?: uri.lastPathSegment.orEmpty()

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
