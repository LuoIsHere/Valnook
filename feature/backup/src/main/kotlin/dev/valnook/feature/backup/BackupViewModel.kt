package dev.valnook.feature.backup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.app.Activity
import dev.valnook.domain.cloud.*
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.portability.*
import dev.valnook.domain.repository.SettingsRepository
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class OutputRequest(val id: String, val fileName: String)
data class CloudDownloadRequest(val fileId: String, val fileName: String)

data class BackupUiState(
    val busy: Boolean = false,
    val stage: PortabilityStage? = null,
    val processedRecords: Long = 0,
    val completedFile: PortableFileResult? = null,
    val preview: RestorePreview? = null,
    val challenge: RestoreChallenge? = null,
    val confirmation: String = "",
    val restoreResult: RestoreResult? = null,
    val error: PortabilityErrorCode? = null,
    val cloud: CloudBackupRuntimeState = CloudBackupRuntimeState(),
    val cloudBusy: Boolean = false,
    val cloudError: CloudBackupError? = null,
    val intervalDraft: String = DEFAULT_BACKUP_INTERVAL_HOURS.toString(),
    val selectedCloudBackupId: String? = null,
    val images: CloudImageStatus = CloudImageStatus(),
    /** The file just saved is a data backup (not a workbook), which holds no pictures. */
    val completedBackup: Boolean = false,
    /** Backup encryption of this data; null where it cannot be used (demo data). */
    val encryption: BackupEncryptionState? = null,
    /** An encrypted backup being restored waits for its passphrase or recovery key. */
    val secretPrompt: SecretPrompt? = null,
    /** The backup being restored brings another key than this device's: the user confirms before going on. */
    val keyReplacePrompt: Boolean = false,
    /** Fetching before disconnecting left pictures only in OneDrive, so it stayed connected. Until the next cloud job. */
    val disconnectHeld: Boolean = false
)

/** [wrong]: the last secret typed did not open the backup. */
data class SecretPrompt(val wrong: Boolean = false)

class BackupViewModel(
    private val portability: DataPortability,
    private val settings: SettingsRepository,
    private val demo: Boolean,
    private val cloudBackup: CloudBackupService = UnavailableCloudBackupService,
    private val authorization: CloudAuthorization = UnavailableCloudAuthorization,
    encryption: BackupEncryptionService = UnavailableBackupEncryptionService
) : ViewModel() {
    private val mutable = MutableStateFlow(BackupUiState())
    val state = mutable.asStateFlow()

    /** Reads the backup waiting in [BackupUiState.secretPrompt] again with what the user typed. */
    private var retryWithSecret: (suspend (BackupUnlock) -> RestorePreview)? = null
    /** The restore whose key change the user agreed to. */
    private var keyReplaceConfirmedFor: String? = null

    init {
        if (encryption.available) viewModelScope.launch {
            encryption.observeState().collect { value -> mutable.value = state.value.copy(encryption = value) }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(cloudBackup.observeState(), cloudBackup.observeImages()) { cloud, images -> cloud to images }
                .collect { (cloud, images) ->
                val current = state.value
                mutable.value = current.copy(cloud = cloud, images = images,
                    intervalDraft = if (current.cloud.intervalHours != cloud.intervalHours)
                        cloud.intervalHours.toString() else current.intervalDraft,
                    selectedCloudBackupId = current.selectedCloudBackupId?.takeIf { selectedId ->
                        cloud.backups.any { it.fileId == selectedId }
                    })
            }
        }
    }

    fun backupRequest(): OutputRequest = request("Valnook", ".val_backup")
    fun workbookRequest(): OutputRequest = request(if (demo) "Valnook_Demo" else "Valnook", ".xlsx")
    fun cloudDownloadRequest(value: CloudBackupDescriptor) = CloudDownloadRequest(value.fileId, value.fileName)

    fun connect(activity: Activity) = runCloudJob {
        when (val result = authorization.connect(activity)) {
            is CloudAuthorizationOutcome.Granted -> cloudBackup.connect(result.grant)
            CloudAuthorizationOutcome.Cancelled -> Unit
            is CloudAuthorizationOutcome.Failed -> throw CloudBackupException(result.error)
        }
    }

    fun backupToCloud() = runCloudJob { cloudBackup.manualBackup() }
    fun acknowledgeImageNotice() = cloudBackup.acknowledgeImageNotice()
    fun stopImageTransfer() = cloudBackup.stopImageTransfer()
    /** Brings back every picture bills hold that is only in OneDrive. */
    fun fetchAllImages() = runCloudJob { cloudBackup.fetchMissingImages(null) }
    /**
     * Fetches what is only in OneDrive, then disconnects. When the fetch was stopped or some pictures did not arrive,
     * it stays connected: the app could not fetch them afterwards.
     */
    fun fetchThenDisconnect() = runCloudJob {
        cloudBackup.fetchMissingImages(null)
        if (cloudBackup.observeImages().first().onlyInCloud > 0) mutable.value = state.value.copy(disconnectHeld = true)
        else disconnectAndSignOut()
    }
    fun refreshCloudBackups() = runCloudJob { cloudBackup.refresh() }
    fun setAutomatic(enabled: Boolean) = runCloudJob { cloudBackup.setAutomatic(enabled) }
    fun updateIntervalDraft(value: String) {
        mutable.value = state.value.copy(intervalDraft = value.filter(Char::isDigit).take(3), cloudError = null)
    }
    fun saveInterval() = runCloudJob {
        val hours = state.value.intervalDraft.toIntOrNull()
            ?: throw CloudBackupException(CloudBackupError.INVALID_INTERVAL)
        cloudBackup.setIntervalHours(hours)
    }
    fun resumeAutomatic() = runCloudJob { cloudBackup.resumeAfterRestore() }
    fun disconnect() = runCloudJob { disconnectAndSignOut() }
    private suspend fun disconnectAndSignOut() {
        cloudBackup.disconnect()
        if (!authorization.disconnect()) throw CloudBackupException(CloudBackupError.AUTH_FAILED)
    }
    fun manageAuthorization(open: (String) -> Unit) = runCloudJob { open(authorization.managementUrl()) }
    fun toggleCloudBackup(fileId: String) {
        val current = state.value
        mutable.value = current.copy(
            selectedCloudBackupId = fileId.takeUnless { it == current.selectedCloudBackupId },
            cloudError = null
        )
    }
    fun downloadCloudBackup(request: CloudDownloadRequest, openOutput: () -> OutputStream?) = runCloudJob {
        withContext(Dispatchers.IO) {
            openOutput()?.use { cloudBackup.downloadOriginal(request.fileId, it) }
                ?: throw CloudBackupException(CloudBackupError.DOWNLOAD_FAILED)
        }
    }
    /** Set while a cloud restore downloads and reads its archive, which a local job must not overlap. */
    @Volatile private var cloudRestoring = false

    fun prepareCloudRestore(value: CloudBackupDescriptor) {
        if (state.value.busy) return
        // Set inside the job: a cloud job already running refuses this one, which must then not block local work.
        runCloudJob { cloudRestoring = true; try { stageCloudRestore(value) } finally { cloudRestoring = false } }
    }

    private suspend fun stageCloudRestore(value: CloudBackupDescriptor) {
        releaseStagedCloud()
        try {
            val preview = cloudPreview(value, null)
            mutable.value = state.value.copy(busy = false, stage = null, preview = preview,
                selectedCloudBackupId = null, error = null)
        } catch (error: PortabilityException) {
            if (error.errorCode == PortabilityErrorCode.SECRET_REQUIRED) askSecret { cloudPreview(value, it) }
            else mutable.value = state.value.copy(busy = false, stage = null, error = error.errorCode)
        } catch (other: Exception) {
            // Progress made the screen busy; anything else still ends it.
            mutable.value = state.value.copy(busy = false, stage = null)
            throw other
        }
    }

    /** The cloud backup downloaded for a restore that waits for its passphrase or recovery key. */
    private var stagedCloud: CloudRestoreDownload? = null

    private fun releaseStagedCloud() {
        stagedCloud?.let { cloudBackup.releaseStagedRestore(it.localId) }
        stagedCloud = null
    }

    /**
     * Downloads [value] once. While its secret is asked for, the (still encrypted) copy stays for the next attempt; any
     * other outcome releases it as soon as it was read, and closing the prompt or the screen releases it too.
     */
    private suspend fun cloudPreview(value: CloudBackupDescriptor, unlock: BackupUnlock?): RestorePreview {
        val download = stagedCloud ?: cloudBackup.stageForRestore(value.fileId).also { stagedCloud = it }
        var waiting = false
        try {
            return withContext(Dispatchers.IO) {
                cloudBackup.openStagedRestore(download.localId).use {
                    val keyFile = download.keyFile
                    if (keyFile == null && unlock == null) portability.prepareRestore(it, download.fileName, ::progress)
                    else portability.prepareRestore(it, download.fileName, unlock, keyFile, ::progress)
                }
            }
        } catch (error: PortabilityException) {
            waiting = error.errorCode == PortabilityErrorCode.SECRET_REQUIRED ||
                error.errorCode == PortabilityErrorCode.WRONG_SECRET
            throw error
        } finally {
            if (!waiting) releaseStagedCloud()
        }
    }

    private fun askSecret(retry: suspend (BackupUnlock) -> RestorePreview) {
        retryWithSecret = retry
        mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = SecretPrompt(), error = null)
    }

    /**
     * Reads the waiting backup again with [unlock], whose characters are cleared as soon as that read ends, before
     * the screen shows its outcome. A wrong secret keeps the prompt open; any other failure closes it.
     */
    fun submitSecret(unlock: BackupUnlock) {
        val retry = retryWithSecret
        if (retry == null || state.value.busy || cloudRestoring) {
            unlock.clear()
            return
        }
        viewModelScope.launch {
            mutable.value = state.value.copy(busy = true, error = null, cloudError = null)
            fun close() { retryWithSecret = null }
            try {
                val preview = try { retry(unlock) } finally { unlock.clear() }
                close()
                mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = null, preview = preview,
                    selectedCloudBackupId = null, completedFile = null, challenge = null, restoreResult = null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PortabilityException) {
                if (error.errorCode == PortabilityErrorCode.WRONG_SECRET ||
                    error.errorCode == PortabilityErrorCode.SECRET_REQUIRED) {
                    mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = SecretPrompt(wrong = true))
                } else {
                    close()
                    mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = null, error = error.errorCode)
                }
            } catch (error: CloudBackupException) {
                close()
                mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = null, cloudError = error.error)
            } catch (_: Exception) {
                close()
                mutable.value = state.value.copy(busy = false, stage = null, secretPrompt = null,
                    error = PortabilityErrorCode.INTERNAL)
            }
        }
    }

    fun cancelSecret() {
        if (state.value.busy) return
        retryWithSecret = null
        releaseStagedCloud()
        mutable.value = state.value.copy(secretPrompt = null)
    }

    override fun onCleared() {
        releaseStagedCloud()
    }

    /** [savedName] is the name the file was saved under, shown in place of the suggested one. */
    fun createBackup(
        request: OutputRequest,
        openOutput: () -> OutputStream?,
        savedName: String? = null,
        openInput: () -> InputStream? = { null }
    ) = runJob {
        if (!portability.backupAndRestoreAllowed) throw PortabilityException(PortabilityErrorCode.DEMO_RESTRICTED)
        var result = withContext(Dispatchers.IO) {
            openOutput()?.use { portability.createBackup(request.id, it, ::progress) }
                ?: throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
        }
        result = result.copy(outputVerified = withContext(Dispatchers.IO) {
            verifyProviderCopy(result, openInput)
        }, fileName = savedName?.takeIf { it.isNotBlank() } ?: result.fileName)
        mutable.value = state.value.copy(busy = false, stage = null, completedFile = result, completedBackup = true,
            preview = null, challenge = null, restoreResult = null, error = null)
    }

    /** [savedName] is the name the file was saved under, shown in place of the suggested one. */
    fun exportWorkbook(
        request: OutputRequest,
        openOutput: () -> OutputStream?,
        savedName: String? = null,
        openInput: () -> InputStream? = { null }
    ) = runJob {
        val language = settings.observeSettings().first().language
        var result = withContext(Dispatchers.IO) {
            openOutput()?.use { portability.exportWorkbook(request.id, language, demo, it, ::progress) }
                ?: throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
        }
        result = result.copy(outputVerified = withContext(Dispatchers.IO) {
            verifyProviderCopy(result, openInput)
        }, fileName = savedName?.takeIf { it.isNotBlank() } ?: result.fileName)
        mutable.value = state.value.copy(busy = false, stage = null, completedFile = result,
            preview = null, challenge = null, restoreResult = null, error = null)
    }

    fun prepareRestore(sourceName: String, openInput: () -> InputStream?) = runJob {
        if (!portability.backupAndRestoreAllowed) throw PortabilityException(PortabilityErrorCode.DEMO_RESTRICTED)
        mutable.value.preview?.let { portability.cancelRestore(it.candidateId) }
        val preview = try {
            withContext(Dispatchers.IO) {
                openInput()?.use { portability.prepareRestore(it, sourceName, ::progress) }
                    ?: throw PortabilityException(PortabilityErrorCode.INPUT_UNAVAILABLE)
            }
        } catch (error: PortabilityException) {
            if (error.errorCode != PortabilityErrorCode.SECRET_REQUIRED) throw error
            // The file is opened again for each attempt; a restore from a file never changes this device's key.
            askSecret { unlock ->
                withContext(Dispatchers.IO) {
                    openInput()?.use { portability.prepareRestore(it, sourceName, unlock, null, ::progress) }
                        ?: throw PortabilityException(PortabilityErrorCode.INPUT_UNAVAILABLE)
                }
            }
            return@runJob
        }
        mutable.value = state.value.copy(busy = false, stage = null, completedFile = null,
            preview = preview, challenge = null, restoreResult = null, error = null)
    }

    fun requestChallenge() {
        val preview = state.value.preview ?: return
        if (state.value.busy) return
        if (preview.keyChange == RestoreKeyChange.REPLACE && keyReplaceConfirmedFor != preview.candidateId) {
            mutable.value = state.value.copy(keyReplacePrompt = true)
            return
        }
        viewModelScope.launch {
            mutable.value = state.value.copy(busy = true, error = null)
            try {
                val challenge = portability.issueRestoreChallenge(preview.candidateId)
                mutable.value = state.value.copy(busy = false, challenge = challenge, confirmation = "")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PortabilityException) {
                mutable.value = state.value.copy(busy = false, error = error.errorCode)
            }
        }
    }

    fun updateConfirmation(value: String) {
        mutable.value = state.value.copy(confirmation = value.uppercase().take(6), error = null)
    }

    fun commitRestore() {
        val current = state.value
        val preview = current.preview ?: return
        val challenge = current.challenge ?: return
        runJob {
            val result = portability.commitRestore(preview.candidateId, challenge.value,
                state.value.confirmation, ::progress)
            mutable.value = state.value.copy(busy = false, stage = null, preview = null,
                challenge = null, confirmation = "", restoreResult = result, error = null)
        }
    }

    /** The restore may replace this device's backup key; going on continues to the confirmation code. */
    fun confirmKeyReplace() {
        keyReplaceConfirmedFor = state.value.preview?.candidateId
        mutable.value = state.value.copy(keyReplacePrompt = false)
        requestChallenge()
    }

    /**
     * The question closed without an answer (tapped outside, or back): the preview stays, and confirming the
     * restore asks again.
     */
    fun dismissKeyReplace() {
        mutable.value = state.value.copy(keyReplacePrompt = false)
    }

    /** Keeping this device's key means not restoring this backup. */
    fun declineKeyReplace() {
        mutable.value = state.value.copy(keyReplacePrompt = false)
        cancelRestore()
    }

    /** Not while a job runs: a restore already confirmed carries on, so saying cancelled would be untrue. */
    fun cancelRestore() {
        if (state.value.busy) return
        val candidateId = state.value.preview?.candidateId
        mutable.value = state.value.copy(busy = false, stage = null, completedFile = null,
            preview = null, challenge = null, confirmation = "", restoreResult = null, error = null,
            keyReplacePrompt = false)
        if (candidateId != null) viewModelScope.launch { portability.cancelRestore(candidateId) }
    }

    private fun runJob(block: suspend () -> Unit) {
        if (state.value.busy || cloudRestoring) return
        viewModelScope.launch {
            mutable.value = state.value.copy(busy = true, error = null, completedFile = null, completedBackup = false, restoreResult = null)
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PortabilityException) {
                mutable.value = state.value.copy(busy = false, stage = null, error = error.errorCode)
            } catch (_: Exception) {
                mutable.value = state.value.copy(busy = false, stage = null, error = PortabilityErrorCode.INTERNAL)
            }
        }
    }

    private fun runCloudJob(block: suspend () -> Unit) {
        if (demo || state.value.cloudBusy) return
        viewModelScope.launch {
            mutable.value = state.value.copy(cloudBusy = true, cloudError = null, disconnectHeld = false)
            try {
                block()
                mutable.value = state.value.copy(cloudBusy = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: CloudBackupException) {
                mutable.value = state.value.copy(cloudBusy = false, cloudError = error.error)
            } catch (_: Exception) {
                mutable.value = state.value.copy(cloudBusy = false, cloudError = CloudBackupError.INTERNAL)
            }
        }
    }

    /** Stage and count only: a job ends busy itself, as reading the file back can take seconds after COMPLETE. */
    private fun progress(value: PortabilityProgress) {
        mutable.value = state.value.copy(busy = true, stage = value.stage, processedRecords = value.processedRecords,
            error = null)
    }

    private fun request(prefix: String, extension: String): OutputRequest {
        val id = UUID.randomUUID().toString()
        return OutputRequest(id, "${prefix}_${FILE_TIME.format(Instant.now())}_${id.take(8)}$extension")
    }

    private companion object {
        fun BackupUnlock.clear() = when (this) {
            is BackupUnlock.Passphrase -> chars.fill('\u0000')
            is BackupUnlock.RecoveryKey -> chars.fill('\u0000')
        }

        val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss'Z'").withZone(ZoneOffset.UTC)
    }
}

internal fun verifyProviderCopy(
    expected: PortableFileResult,
    openInput: () -> InputStream?
): Boolean {
    val input = try { openInput() } catch (_: Exception) { return false }
    input ?: return false
    val digest = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    input.use { source ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            bytes = try { Math.addExact(bytes, read.toLong()) } catch (_: ArithmeticException) {
                throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
            }
            digest.update(buffer, 0, read)
        }
    }
    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
    if (bytes != expected.byteCount || sha256 != expected.sha256) {
        throw PortabilityException(PortabilityErrorCode.OUTPUT_UNAVAILABLE)
    }
    return true
}
