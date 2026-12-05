package dev.valnook.data.cloud

import androidx.room.withTransaction
import dev.valnook.data.database.CloudBackupAttemptEntity
import dev.valnook.data.database.CloudBackupIndexEntity
import dev.valnook.data.database.CloudBackupStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.cloud.BackupAttemptState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PersistentCloudBackupStore(private val database: ValnookDatabase) {
    private val mutex = Mutex()
    fun observe(): Flow<CloudBackupStateEntity> = database.cloudBackup().observeState()
    suspend fun state(): CloudBackupStateEntity = database.cloudBackup().state()
    suspend fun <T> updateReturning(block: (CloudBackupStateEntity) -> Pair<CloudBackupStateEntity, T>): T = mutex.withLock {
        database.withTransaction {
            val (next, result) = block(database.cloudBackup().state())
            database.cloudBackup().saveState(next)
            result
        }
    }
    suspend fun update(block: (CloudBackupStateEntity) -> CloudBackupStateEntity): Unit =
        updateReturning { block(it) to Unit }
    fun observeIndex(): Flow<List<CloudBackupIndexEntity>> = database.cloudBackup().observeIndex()
    /** For a change of connection: the saved list belongs to the old one and goes in the same transaction. */
    suspend fun updateClearingIndex(block: (CloudBackupStateEntity) -> CloudBackupStateEntity): Unit = mutex.withLock {
        database.withTransaction {
            val next = block(database.cloudBackup().state())
            database.cloudBackup().clearIndex()
            database.cloudBackup().saveState(next)
        }
    }
    /** Replaces the saved list. Returns false, changing nothing, if the connection changed while it was being fetched. */
    suspend fun replaceIndex(connectionGeneration: Long, values: List<CloudBackupIndexEntity>, refreshedAtUtcMs: Long): Boolean =
        mutex.withLock {
            database.withTransaction {
                val state = database.cloudBackup().state()
                if (state.connection_generation != connectionGeneration) return@withTransaction false
                database.cloudBackup().clearIndex()
                database.cloudBackup().insertIndex(values)
                database.cloudBackup().saveState(state.copy(backups_refreshed_at_utc_ms = refreshedAtUtcMs))
                true
            }
        }
    suspend fun removeFromIndex(fileId: String) = mutex.withLock { database.cloudBackup().removeFromIndex(fileId) }
    /**
     * Records [value] as its cycle's attempt. A cycle makes one attempt; one an earlier run of the same cycle left
     * behind gives way: WorkManager runs a cycle again after stopping it (no network, a kill). The run claiming has
     * tried to reconcile that attempt first; a copy it could not check stays unverified in OneDrive and is trashed
     * later like any other. False when another attempt holds the cycle all the same.
     */
    suspend fun claim(value: CloudBackupAttemptEntity): Boolean = mutex.withLock {
        database.withTransaction {
            val dao = database.cloudBackup()
            dao.attemptOfCycle(value.cycle_id)?.let { dao.deleteAttempt(it.attempt_id) }
            val claimed = dao.claimAttempt(value) != -1L
            if (claimed) dao.trimAttempts(32)
            claimed
        }
    }

    /**
     * Whether the cycle's attempt ended: the cycle is done, and running it again would back up twice. A plain backup
     * withdrawn for the folder's key file (cancelled with no error) is no end: the cycle goes on to back up again.
     */
    suspend fun cycleFinished(cycleId: String): Boolean = database.cloudBackup().attemptOfCycle(cycleId)?.let {
        it.finished_at_utc_ms != null && !(it.state == BackupAttemptState.CANCELLED.name && it.error == null)
    } == true
    suspend fun saveAttempt(value: CloudBackupAttemptEntity) = mutex.withLock {
        database.cloudBackup().saveAttempt(value)
    }
    suspend fun latestAttempt() = database.cloudBackup().latestAttempt()
    suspend fun attempt(attemptId: String) = database.cloudBackup().attempt(attemptId)
}
