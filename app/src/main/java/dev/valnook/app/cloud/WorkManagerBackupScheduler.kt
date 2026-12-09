package dev.valnook.app.cloud

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.domain.cloud.BackupScheduler
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

class WorkManagerBackupScheduler(context: Context) : BackupScheduler {
    private val work = WorkManager.getInstance(context.applicationContext)
    init { work.cancelUniqueWork("valnook-cloud-backup") }
    override suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
        connectionGeneration: Long, scheduleGeneration: Long) {
        // What the run depends on; the data generation is passed along but not checked by the run.
        val identity = "$CYCLE_TAG$cycleId:$connectionGeneration:$scheduleGeneration:$nextDueAtUtcMs"
        val input = Data.Builder()
            .putString(KEY_CYCLE, cycleId)
            .putLong(KEY_DATA_GENERATION, dataGeneration)
            .putLong(KEY_CONNECTION_GENERATION, connectionGeneration)
            .putLong(KEY_SCHEDULE_GENERATION, scheduleGeneration)
            .build()
        val request = OneTimeWorkRequestBuilder<CloudBackupWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay((nextDueAtUtcMs - referenceUtcMs).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setInputData(input)
            .addTag(WORK_NAME)
            .addTag(identity)
            .build()
        // Each start of the app asks for the same cycle again. Replacing it would cancel a run WorkManager has just
        // started for it (and reset its retries), so the same cycle, still waiting or running, is kept as it is.
        val same = work.getWorkInfosForUniqueWorkFlow(WORK_NAME).first().any { !it.state.isFinished && identity in it.tags }
        work.enqueueUniqueWork(WORK_NAME, if (same) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, request)
    }
    override suspend fun cancel() { work.cancelUniqueWork(WORK_NAME) }

    /**
     * A manual backup already waiting or running is kept, so tapping again does not start a second one; unless none
     * runs ([replace]), when one waiting is replaced and the backup starts now.
     */
    override suspend fun runNow(cycleId: String, replace: Boolean): Boolean {
        work.enqueueUniqueWork(MANUAL_WORK_NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            manualRequest(cycleId))
        return true
    }

    override suspend fun cancelManual() { work.cancelUniqueWork(MANUAL_WORK_NAME) }

    /**
     * One run finishes every key step left and asks to be tried again while OneDrive cannot be reached. A run going on
     * now may have looked before this request's step was saved, so the new one follows it; one still waiting (perhaps
     * backing off after failures) is replaced, so it runs as soon as there is a network.
     */
    override suspend fun syncKeysWhenOnline() {
        val running = work.getWorkInfosForUniqueWorkFlow(KEY_SYNC_WORK_NAME).first()
            .any { it.state == WorkInfo.State.RUNNING }
        work.enqueueUniqueWork(KEY_SYNC_WORK_NAME,
            if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<CloudBackupWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(Data.Builder().putBoolean(KEY_KEY_SYNC, true).build())
                .addTag(KEY_SYNC_WORK_NAME)
                .build())
    }

    companion object {
        const val WORK_NAME = "valnook-onedrive-backup"
        const val MANUAL_WORK_NAME = "valnook-onedrive-manual"
        const val KEY_SYNC_WORK_NAME = "valnook-onedrive-key-sync"
        const val KEY_MANUAL = "manual"
        const val KEY_KEY_SYNC = "key_sync"
        /** Retries back off, to some 4 hours apart; after these the next app start or backup run takes the steps on. */
        const val KEY_SYNC_ATTEMPTS = 10

        /**
         * Expedited, so it starts at once and is not deferred like other background work; when the app's expedited
         * quota is used up it runs as ordinary work. From Android 12 (the app needs 13) that takes no notification.
         */
        internal fun manualRequest(cycleId: String): OneTimeWorkRequest = OneTimeWorkRequestBuilder<CloudBackupWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString(KEY_CYCLE, cycleId).putBoolean(KEY_MANUAL, true).build())
            .addTag(MANUAL_WORK_NAME)
            .build()

        const val CYCLE_TAG = "valnook-backup-cycle:"
        const val KEY_CYCLE = "cycle_id"
        const val KEY_DATA_GENERATION = "data_generation"
        const val KEY_CONNECTION_GENERATION = "connection_generation"
        const val KEY_SCHEDULE_GENERATION = "schedule_generation"
    }
}

interface CloudBackupWorkerOwner { val cloudBackupCoordinator: CloudBackupCoordinator }

class CloudBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val owner = applicationContext as? CloudBackupWorkerOwner ?: return Result.failure()
        if (inputData.getBoolean(WorkManagerBackupScheduler.KEY_KEY_SYNC, false)) {
            val waiting = try {
                owner.cloudBackupCoordinator.runKeySync()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true
            }
            return if (waiting && runAttemptCount < WorkManagerBackupScheduler.KEY_SYNC_ATTEMPTS) Result.retry()
                else Result.success()
        }
        val cycle = inputData.getString(WorkManagerBackupScheduler.KEY_CYCLE) ?: return Result.failure()
        if (inputData.getBoolean(WorkManagerBackupScheduler.KEY_MANUAL, false)) {
            // The run records its own outcome; a manual backup is never tried again on its own.
            try {
                owner.cloudBackupCoordinator.runManual(cycle)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
            return Result.success()
        }
        val waiting = try {
            owner.cloudBackupCoordinator.executeScheduled(
                cycle,
                inputData.getLong(WorkManagerBackupScheduler.KEY_DATA_GENERATION, -1),
                inputData.getLong(WorkManagerBackupScheduler.KEY_CONNECTION_GENERATION, -1),
                inputData.getLong(WorkManagerBackupScheduler.KEY_SCHEDULE_GENERATION, -1)
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Anything left (the database, for one): try the cycle again later rather than stop for good.
            true
        }
        // Waiting happens before any upload side effect. A failed upload returns success so this cycle is never retried.
        return if (waiting) Result.retry() else Result.success()
    }
}
