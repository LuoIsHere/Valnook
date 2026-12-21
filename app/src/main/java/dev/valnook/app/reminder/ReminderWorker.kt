package dev.valnook.app.reminder

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** Implemented by `ValnookApplication` so WorkManager workers run without Hilt-Work dependencies. */
interface ReminderWorkerOwner {
    suspend fun runReminderCheck()
}

class ReminderWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val owner = applicationContext as? ReminderWorkerOwner ?: return Result.failure()
        return try {
            owner.runReminderCheck()
            Result.success()
        } catch (_: IllegalStateException) {
            Result.retry()
        }
    }
}
