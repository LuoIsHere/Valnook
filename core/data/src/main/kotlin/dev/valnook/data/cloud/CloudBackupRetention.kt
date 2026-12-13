package dev.valnook.data.cloud

import dev.valnook.data.database.CloudBackupAttemptEntity
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.CLOUD_BACKUP_RETENTION_COUNT
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupException
import java.time.Instant
import kotlinx.coroutines.CancellationException

/**
 * Which backups stay in the OneDrive folder, for [CloudBackupCoordinator]: verified backups beyond
 * [CLOUD_BACKUP_RETENTION_COUNT] go, this app's copies whose check never finished go once they are old enough, and an
 * upload whose result was not known is found and checked. Every call belongs to a backup run and stops through
 * [RunCheck.ensureCurrent] once that run is stale.
 */
internal class CloudBackupRetention(
    private val drive: CloudDriveApi,
    private val store: PersistentCloudBackupStore,
    /** This app's backups in the folder, newest first. */
    private val listManaged: suspend (token: String, folderId: String) -> List<RemoteBackupFile>,
    /** The network time, or null when none can be trusted now. */
    private val trustedNow: suspend (token: String) -> Long?,
) {
    /**
     * Trashes verified backups beyond the retention count, then this app's copies still unverified after
     * [UNVERIFIED_COPY_GRACE_MS], and returns the managed backups left.
     */
    suspend fun rotate(token: String, folderId: String, check: RunCheck): List<RemoteBackupFile> {
        val managed = listManaged(token, folderId)
        val valid = managed.filter {
            it.properties["verificationState"] == "verified"
        }.sortedWith(compareByDescending<RemoteBackupFile> { it.createdTime }.thenByDescending { it.id })
        val trashed = valid.drop(CLOUD_BACKUP_RETENTION_COUNT).map { old ->
            check.ensureCurrent()
            drive.trash(token, old.id) { check.ensureCurrent() }
            old.id
        }.toMutableSet()
        trashed += trashStaleUnverified(token, managed, check)
        return managed.filterNot { it.id in trashed }
    }

    /**
     * A copy whose check was cut short and never reconciled stays unverified, and the verified-only rotation
     * would keep it for good. Wait long enough that another device still checking its own upload is never
     * touched; without a trusted time, wait for a later cycle. Best effort: a copy that cannot go now is
     * tried again next time, and does not make this backup's cleanup incomplete.
     */
    private suspend fun trashStaleUnverified(token: String, managed: List<RemoteBackupFile>, check: RunCheck): Set<String> {
        val stale = managed.filter { it.properties["verificationState"] == "uploaded-unverified" }
        if (stale.isEmpty()) return emptySet()
        val now = try { trustedNow(token) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            ?: return emptySet()
        val trashed = mutableSetOf<String>()
        stale.filter { file ->
            runCatching { Instant.parse(file.createdTime).toEpochMilli() }.getOrNull()
                ?.let { now - it >= UNVERIFIED_COPY_GRACE_MS } == true
        }.forEach { file ->
            check.ensureCurrent()
            try {
                drive.trashUnverified(token, file.id) { check.ensureCurrent() }
                trashed += file.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: CloudBackupException) {
                if (error.error == CloudBackupError.SESSION_EXPIRED) throw error
            } catch (_: Exception) {
                // Left for the next rotation.
            }
        }
        return trashed
    }

    /** The latest attempt, when its upload turns out to be there and checked, with the file it uploaded. */
    suspend fun reconcileUnknown(token: String, folderId: String,
        check: RunCheck): Pair<CloudBackupAttemptEntity, RemoteBackupFile>? {
        // Also an upload or check a cancel or a kill cut short: no cycle runs now, so those states are stale.
        val attempt = store.latestAttempt()?.takeIf {
            it.provider == drive.provider.name && it.state in RECONCILED_STATES && it.folder_id == folderId
        } ?: return null
        val found = listManaged(token, folderId).firstOrNull {
            it.id == attempt.drive_file_id || it.properties["attemptId"] == attempt.attempt_id
        } ?: return null
        if (runCatching { assertRemote(found, attempt) }.isFailure) return null
        try { drive.verify(token, found, attempt.archive_sha256, attempt.archive_size) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return null }
        val confirmed = try {
            when (found.properties["verificationState"]) {
                // Already marked: reread it, so a change after the listing is still caught.
                "verified" -> drive.metadata(token, found.id)
                "uploaded-unverified" -> drive.markVerified(token, found,
                    found.properties + ("verificationState" to "verified")) {
                    check.ensureCurrent()
                }
                else -> return null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        if (runCatching { assertRemote(confirmed, attempt) }.isFailure ||
            confirmed.properties["verificationState"] != "verified") return null
        return attempt.copy(drive_file_id = confirmed.id, state = BackupAttemptState.VERIFYING.name,
            error = null) to confirmed
    }

    private companion object {
        val RECONCILED_STATES = setOf(BackupAttemptState.UNKNOWN_RESULT.name, BackupAttemptState.UPLOADING.name,
            BackupAttemptState.VERIFYING.name)
    }
}

/**
 * Throws [CloudBackupError.VERIFY_FAILED] unless [file] is the upload [attempt] describes: in its folder, not trashed,
 * of its size and checksums, and carrying its backup and attempt ids.
 */
internal fun assertRemote(file: RemoteBackupFile, attempt: CloudBackupAttemptEntity) {
    if (file.trashed || attempt.folder_id !in file.parents || file.size != attempt.archive_size ||
        (file.md5Checksum != null && !file.md5Checksum.equals(attempt.archive_md5, ignoreCase = true)) ||
        file.properties["app"] != "valnook" || file.properties["role"] != "backup" ||
        file.properties["backupId"] != attempt.backup_id ||
        file.properties["attemptId"] != attempt.attempt_id ||
        file.properties["archiveSha256"] != attempt.archive_sha256) {
        throw CloudBackupException(CloudBackupError.VERIFY_FAILED)
    }
}
