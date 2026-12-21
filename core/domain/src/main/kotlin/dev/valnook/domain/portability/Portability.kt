package dev.valnook.domain.portability

import dev.valnook.domain.model.AppLanguage
import java.io.InputStream
import java.io.OutputStream

const val BACKUP_FORMAT_VERSION = 1
const val BACKUP_DATA_SCHEMA_VERSION = 24
const val AUDIT_PROTOCOL_VERSION = 1

enum class PortabilityStage {
    PREPARING_SNAPSHOT,
    WRITING_PACKAGE,
    VALIDATING_PACKAGE,
    COPYING_OUTPUT,
    COPYING_INPUT,
    VALIDATING_INPUT,
    RESTORING,
    WRITING_WORKBOOK,
    COMPLETE
}

data class PortabilityProgress(val stage: PortabilityStage, val processedRecords: Long = 0)

data class PortableFileResult(
    val fileName: String,
    val byteCount: Long,
    val sha256: String,
    val recordCount: Long,
    val createdAtUtc: String,
    val outputVerified: Boolean
)

data class RestorePreview(
    val candidateId: String,
    val sourceName: String,
    val packageSha256: String,
    val backupId: String,
    val createdAtUtc: String,
    val appVersion: String,
    val appVersionCode: Long,
    val internalBuildRevision: String,
    val databaseSchemaVersion: Int,
    val formatVersion: Int,
    val dataSchemaVersion: Int,
    val accountCount: Long,
    val cashAccountCount: Long,
    val tradeCount: Long,
    val totalRecordCount: Long,
    val auditEventCount: Long,
    val auditCoverageStartUtc: String?,
    val auditCoverageComplete: Boolean,
    val warnings: List<String>,
    /** The file was an encrypted backup; [keyId] names the root key it was made with. */
    val encrypted: Boolean = false,
    val keyId: String? = null,
    /** What committing this restore does to this device's backup key. */
    val keyChange: RestoreKeyChange = RestoreKeyChange.NONE
)

/**
 * A cloud restore opened with a passphrase or recovery key can take over the folder's key: [SAVE] when this device had
 * no key or lost its copy, [REPLACE] when it holds another key, which the user confirms before committing.
 */
enum class RestoreKeyChange { NONE, SAVE, REPLACE }

data class RestoreChallenge(val candidateId: String, val value: String)

data class RestoreResult(
    val restoreAttemptId: String,
    val datasetGeneration: Long,
    val committedAtUtc: String,
    /** Set when the backup carried a different valid ledger time zone that replaced the previous one. */
    val ledgerTimeZoneChanged: String? = null,
    /** Set to the device fallback zone ID when the backup's ledger time zone was unrecognized. */
    val ledgerTimeZoneFallback: String? = null,
)

enum class PortabilityErrorCode {
    DEMO_RESTRICTED,
    SESSION_EXPIRED,
    JOB_IN_PROGRESS,
    INPUT_UNAVAILABLE,
    OUTPUT_UNAVAILABLE,
    INVALID_ARCHIVE,
    LIMIT_EXCEEDED,
    INCOMPATIBLE_VERSION,
    UNKNOWN_FEATURE,
    MISSING_FILE,
    UNEXPECTED_FILE,
    DUPLICATE_ENTRY,
    HASH_MISMATCH,
    RECORD_COUNT_MISMATCH,
    INVALID_DATA,
    RELATIONSHIP_ERROR,
    SUMMARY_MISMATCH,
    STALE_PREVIEW,
    CONFIRMATION_REQUIRED,
    CONFIRMATION_MISMATCH,
    STORAGE_FULL,
    WORKBOOK_LIMIT,
    WEB_ADMIN_ACTIVE,
    /** An encrypted backup made with another key: ask for its passphrase or recovery key and try again. */
    SECRET_REQUIRED,
    /** The passphrase or recovery key does not open this backup. */
    WRONG_SECRET,
    /** Backup encryption is on, but this device's key cannot be read: nothing is exported in the clear. */
    ENCRYPTION_KEY_UNAVAILABLE,
    /** A change of backup encryption is still on its way to OneDrive; a restore that brings a key waits for it. */
    ENCRYPTION_CHANGE_PENDING,
    INTERNAL
}

class PortabilityException(
    val errorCode: PortabilityErrorCode,
    cause: Throwable? = null
) : IllegalStateException(errorCode.name, cause)

/** Session-bound local backup, overwrite restore, and analysis export capability. */
interface DataPortability {
    val backupAndRestoreAllowed: Boolean

    suspend fun createBackup(
        backupId: String,
        output: OutputStream,
        progress: (PortabilityProgress) -> Unit = {}
    ): PortableFileResult

    suspend fun prepareRestore(
        input: InputStream,
        sourceName: String,
        progress: (PortabilityProgress) -> Unit = {}
    ): RestorePreview

    /**
     * [prepareRestore] for an encrypted backup that needs [unlock], after it failed with
     * [PortabilityErrorCode.SECRET_REQUIRED]; [input] is the same file opened again. Clears [unlock]'s characters.
     * [cloudKeyFile] is [dev.valnook.domain.cloud.CloudRestoreDownload.keyFile] for a cloud backup, null for a file.
     */
    suspend fun prepareRestore(
        input: InputStream,
        sourceName: String,
        unlock: dev.valnook.domain.encryption.BackupUnlock?,
        cloudKeyFile: ByteArray? = null,
        progress: (PortabilityProgress) -> Unit = {}
    ): RestorePreview = if (unlock == null) prepareRestore(input, sourceName, progress)
        else throw PortabilityException(PortabilityErrorCode.WRONG_SECRET)

    suspend fun issueRestoreChallenge(candidateId: String): RestoreChallenge

    suspend fun commitRestore(
        candidateId: String,
        challenge: String,
        confirmation: String,
        progress: (PortabilityProgress) -> Unit = {}
    ): RestoreResult

    suspend fun cancelRestore(candidateId: String)

    suspend fun exportWorkbook(
        reportId: String,
        language: AppLanguage,
        demo: Boolean,
        output: OutputStream,
        progress: (PortabilityProgress) -> Unit = {}
    ): PortableFileResult
}

object UnavailableDataPortability : DataPortability {
    override val backupAndRestoreAllowed: Boolean = false
    private fun unavailable(): Nothing = throw PortabilityException(PortabilityErrorCode.SESSION_EXPIRED)
    override suspend fun createBackup(backupId: String, output: OutputStream,
        progress: (PortabilityProgress) -> Unit): PortableFileResult = unavailable()
    override suspend fun prepareRestore(input: InputStream, sourceName: String,
        progress: (PortabilityProgress) -> Unit): RestorePreview = unavailable()
    override suspend fun issueRestoreChallenge(candidateId: String): RestoreChallenge = unavailable()
    override suspend fun commitRestore(candidateId: String, challenge: String, confirmation: String,
        progress: (PortabilityProgress) -> Unit): RestoreResult = unavailable()
    override suspend fun cancelRestore(candidateId: String) = Unit
    override suspend fun exportWorkbook(reportId: String, language: AppLanguage, demo: Boolean,
        output: OutputStream, progress: (PortabilityProgress) -> Unit): PortableFileResult = unavailable()
}
