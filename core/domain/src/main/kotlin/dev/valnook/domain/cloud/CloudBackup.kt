package dev.valnook.domain.cloud

import dev.valnook.domain.encryption.BackupEncryptionState
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.Flow

const val DEFAULT_BACKUP_INTERVAL_HOURS = 24
const val MAX_BACKUP_INTERVAL_HOURS = 720
const val CLOUD_BACKUP_FOLDER_NAME = "Valnook_backup"
const val CLOUD_BACKUP_RETENTION_COUNT = 5

enum class CloudProvider { ONEDRIVE, GOOGLE_DRIVE }

/**
 * Why cloud backups wait. The reasons with [fromKey] come from the backup key file in the cloud folder and wait for the
 * user on the Encryption page: [KEY_REQUIRED] the folder is encrypted with a key this device lacks (enter its
 * passphrase); [KEY_DISABLED_ELSEWHERE] another device turned encryption off; [KEY_DISABLED_UNCONFIRMED] encryption is
 * off here and the folder holds a turned-off key file this device has not checked; [KEY_TAMPERED] the key file fails
 * its signature check or is older than the one this device took; [KEY_MISSING] the key file this device uploaded is
 * gone; [KEY_UNAVAILABLE] this device's own copy of the key cannot be read.
 *
 * Stored by name: never rename a value.
 */
enum class BackupPauseReason(val fromKey: Boolean = false) {
    NONE,
    AFTER_RESTORE,
    KEY_REQUIRED(fromKey = true),
    KEY_DISABLED_ELSEWHERE(fromKey = true),
    KEY_DISABLED_UNCONFIRMED(fromKey = true),
    KEY_TAMPERED(fromKey = true),
    KEY_MISSING(fromKey = true),
    KEY_UNAVAILABLE(fromKey = true),
}

enum class BackupAttemptState {
    IDLE,
    /**
     * A run started (or was asked for) and is checking OneDrive before it writes the backup: access, time, the key
     * file. Shown over the last result, which comes back when the run ends without one of its own.
     */
    CONNECTING,
    PREPARING,
    WAITING_NETWORK,
    WAITING_NETWORK_TIME,
    AUTH_REQUIRED,
    UPLOADING,
    VERIFYING,
    SUCCEEDED,
    PREPARATION_FAILED,
    FAILED,
    UNKNOWN_RESULT,
    CANCELLED
}

enum class CloudBackupError {
    NO_NETWORK,
    NETWORK_TIME_UNAVAILABLE,
    AUTH_REQUIRED,
    AUTH_FAILED,
    AUTH_NOT_CONFIGURED,
    CLOUD_QUOTA,
    RATE_LIMITED,
    DRIVE_PERMISSION,
    DRIVE_FOLDER_NOT_FOUND,
    UPLOAD_FAILED,
    UPLOAD_UNKNOWN,
    VERIFY_FAILED,
    DOWNLOAD_FAILED,
    BACKUP_INCOMPATIBLE,
    BACKUP_NOT_FOUND,
    LOCAL_PREPARATION_FAILED,
    LOW_STORAGE,
    RETENTION_CLEANUP_FAILED,
    SESSION_EXPIRED,
    DEMO_RESTRICTED,
    INVALID_INTERVAL,
    WEB_ADMIN_ACTIVE,
    INTERNAL
}

class CloudBackupException(
    val error: CloudBackupError,
    cause: Throwable? = null
) : IllegalStateException(error.name, cause)

data class CloudAuthorizationGrant(
    val accessToken: String,
    val provider: CloudProvider = CloudProvider.ONEDRIVE,
    val accountReference: String? = null
) {
    override fun toString() = "CloudAuthorizationGrant(provider=$provider)"
}

sealed interface CloudAccessResult {
    data class Granted(val accessToken: String) : CloudAccessResult {
        override fun toString() = "Granted([redacted])"
    }
    data object AuthorizationRequired : CloudAccessResult
    data object Unavailable : CloudAccessResult
}

/** Obtains a short-lived token in memory. Business code must never persist or log it; the authentication SDK owns its secure cache. */
fun interface CloudAccessProvider {
    suspend fun access(accountReference: String): CloudAccessResult

    /**
     * Like [access], but never a token kept from before: a new one from the account's sign-in, for when the service
     * turned the last one down. A provider that keeps no tokens of its own gives [access].
     */
    suspend fun freshAccess(accountReference: String): CloudAccessResult = access(accountReference)
}

data class CloudBackupDescriptor(
    val fileId: String,
    val fileName: String,
    val snapshotCreatedAtUtc: String,
    val driveCreatedAtUtc: String,
    val byteCount: Long,
    val appVersion: String,
    val internalBuildRevision: String,
    val databaseSchemaVersion: Int,
    val formatVersion: Int,
    val dataSchemaVersion: Int,
    val verificationState: String,
    val compatible: Boolean,
    /** Made with backup encryption on; opening it needs the key it was made with. */
    val encrypted: Boolean = false
)

data class CloudBackupRuntimeState(
    val connected: Boolean = false,
    val accountReference: String? = null,
    val accountDisplay: String? = null,
    val folderName: String? = null,
    val automaticEnabled: Boolean = false,
    val intervalHours: Int = DEFAULT_BACKUP_INTERVAL_HOURS,
    val pauseReason: BackupPauseReason = BackupPauseReason.NONE,
    val attemptState: BackupAttemptState = BackupAttemptState.IDLE,
    val latestError: CloudBackupError? = null,
    val lastAttemptAtUtc: String? = null,
    val lastSuccessAtUtc: String? = null,
    val nextDueAtUtc: String? = null,
    val cleanupIncomplete: Boolean = false,
    val backups: List<CloudBackupDescriptor> = emptyList(),
    /** Null until the list has been fetched for this connection. An empty list then really means no backups. */
    val backupsRefreshedAtUtc: String? = null,
    val pendingBannerEventId: String? = null,
    val pendingBannerError: CloudBackupError? = null,
    /**
     * Encryption is on here, yet the folder holds a plain backup made after it was turned on: a device that does not
     * encrypt, such as an older app version, still backs up to this folder.
     */
    val plainBackupsSinceEncryption: Boolean = false
)

/**
 * A cloud backup downloaded for a restore. [keyFile] is the folder's backup key file when the backup is encrypted, so
 * the restore can take over the folder's key; null for a plain backup or when the folder has none.
 */
class CloudRestoreDownload(val localId: String, val fileName: String, val keyFile: ByteArray? = null)

/**
 * Why bill pictures did not all reach OneDrive: a picture folder (bill_images, or bill_images_encrypted while backups
 * are encrypted) Valnook did not make, or the transfer stopped.
 */
enum class CloudImageProblem { FOLDER_CONFLICT, INCOMPLETE }

/** Which way pictures already in OneDrive move after backup encryption is turned on or off. */
enum class CloudImageMove {
    /** From the plain picture folder into the encrypted one. */
    ENCRYPT,

    /** From the encrypted picture folders back into the plain one. */
    DECRYPT,
}

/** Bill pictures and OneDrive: what moves now, what went wrong last, what is still only on this device. */
data class CloudImageStatus(
    /** Pictures uploaded so far of those to upload, while a backup sends them. */
    val uploading: Pair<Int, Int>? = null,
    /** Pictures fetched so far of those asked for, while they come back from OneDrive. */
    val fetching: Pair<Int, Int>? = null,
    /**
     * A backup run is past its data and works on the pictures in OneDrive: listing, uploading, moving, cleaning up.
     * Set for all of it; [uploading] and [moving] add counts while those steps run.
     */
    val checking: Boolean = false,
    /** Pictures moved so far of those this backup moves, while it moves them the way [move] says. */
    val moving: Pair<Int, Int>? = null,
    /**
     * Pictures in OneDrive left to move the way [move] says after the last backup that could, so later backups go on
     * with them. Kept until the next such backup, so it can belong to an encryption setting changed since: shown only
     * while the setting matches [move].
     */
    val toMove: Int = 0,
    val move: CloudImageMove? = null,
    val problem: CloudImageProblem? = null,
    /** Pictures bills hold that are on this device but not in OneDrive yet. */
    val notUploaded: Int = 0,
    /** Pictures bills hold that are only in OneDrive, not on this device. */
    val onlyInCloud: Int = 0,
    /** Pictures bills hold that are on this device. */
    val onDevice: Int = 0,
    /** Pictures bills hold that are neither here nor known to be in OneDrive. */
    val missing: Int = 0,
    /** Connected, but the OneDrive notice has not been read yet: pictures wait for it. */
    val noticeNeeded: Boolean = false,
) {
    /** [toMove] while it fits [encryption]: moving in while encryption is on, back out while it is off; else 0. */
    fun toMoveFor(encryption: BackupEncryptionState?): Int = when (move) {
        CloudImageMove.ENCRYPT -> toMove.takeIf { encryption is BackupEncryptionState.On }
        CloudImageMove.DECRYPT -> toMove.takeIf { encryption is BackupEncryptionState.Off }
        null -> null
    } ?: 0
}

interface BackupScheduler {
    suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
        connectionGeneration: Long, scheduleGeneration: Long)
    suspend fun cancel()

    /**
     * Starts manual backup [cycleId] as background work that goes on when the user leaves the app, and returns true.
     * False when this scheduler cannot; the caller then runs the backup itself. With [replace], a manual backup still
     * waiting is replaced instead of kept: the caller knows none runs now (one a killed process left waits for the
     * system to start it again, which can take minutes).
     */
    suspend fun runNow(cycleId: String, replace: Boolean): Boolean = false

    /** Stops the manual backup [runNow] started, waiting or running: the connection it was for has ended. */
    suspend fun cancelManual() {}

    /**
     * Asks for background work that finishes key file steps OneDrive could not take just now, once the network is
     * there. Asking again while it waits adds nothing. A scheduler without background work leaves them to the next
     * backup or app start.
     */
    suspend fun syncKeysWhenOnline() {}
}

interface NetworkUtcClock {
    suspend fun nowUtcMs(): Long?
}

interface CloudBackupService {
    val cloudAllowed: Boolean
    fun observeState(): Flow<CloudBackupRuntimeState>
    suspend fun connect(grant: CloudAuthorizationGrant)
    suspend fun disconnect()
    suspend fun manualBackup()
    suspend fun refresh()
    suspend fun setAutomatic(enabled: Boolean)
    suspend fun setIntervalHours(hours: Int)
    suspend fun resumeAfterRestore()
    suspend fun reconcileSchedule()
    suspend fun downloadOriginal(fileId: String, output: OutputStream)
    suspend fun stageForRestore(fileId: String): CloudRestoreDownload
    fun openStagedRestore(localId: String): InputStream
    fun releaseStagedRestore(localId: String)
    suspend fun consumeBanner(eventId: String)
    fun observeImages(): Flow<CloudImageStatus> = kotlinx.coroutines.flow.flowOf(CloudImageStatus())
    /** Brings [keys] back from OneDrive's picture folder onto this device; returns how many arrived. */
    suspend fun fetchImages(keys: Collection<String>): Int = 0
    /**
     * After a restore: finds what OneDrive holds and brings back the pictures bills hold that are not on this device,
     * those put on a bill since [attachedSinceMs] only when it is given. Returns how many arrived.
     */
    suspend fun fetchMissingImages(attachedSinceMs: Long?): Int = 0
    /** Stops an upload or fetch of pictures; what arrived stays, the rest waits for next time. */
    fun stopImageTransfer() = Unit
    /** The OneDrive notice was read: pictures go up from the next backup. */
    fun acknowledgeImageNotice() = Unit
    /** Finds what OneDrive's picture folder holds, without fetching anything. */
    suspend fun refreshImages() = Unit
}

object UnavailableCloudBackupService : CloudBackupService {
    override val cloudAllowed = false
    private fun unavailable(): Nothing = throw CloudBackupException(CloudBackupError.SESSION_EXPIRED)
    override fun observeState(): Flow<CloudBackupRuntimeState> =
        kotlinx.coroutines.flow.flowOf(CloudBackupRuntimeState())
    override suspend fun connect(grant: CloudAuthorizationGrant) = unavailable()
    override suspend fun disconnect() = unavailable()
    override suspend fun manualBackup() = unavailable()
    override suspend fun refresh() = unavailable()
    override suspend fun setAutomatic(enabled: Boolean) = unavailable()
    override suspend fun setIntervalHours(hours: Int) = unavailable()
    override suspend fun resumeAfterRestore() = unavailable()
    override suspend fun reconcileSchedule() = Unit
    override suspend fun downloadOriginal(fileId: String, output: OutputStream) = unavailable()
    override suspend fun stageForRestore(fileId: String): CloudRestoreDownload = unavailable()
    override fun openStagedRestore(localId: String): InputStream = unavailable()
    override fun releaseStagedRestore(localId: String) = Unit
    override suspend fun consumeBanner(eventId: String) = unavailable()
}
