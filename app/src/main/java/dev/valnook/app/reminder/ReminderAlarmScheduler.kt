package dev.valnook.app.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import dev.valnook.domain.reminder.ReminderSettings
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * Schedules one inexact idle-friendly alarm (`setAndAllowWhileIdle`) for the next reminder time in the ledger time
 * zone, and delegates actual database reading to an expedited WorkManager job.
 */
object ReminderAlarmScheduler {
    const val WORK_NAME = "valnook-calendar-reminders"
    private const val REQUEST_CODE = 2204

    /** Next UTC trigger millisecond matching [timeMinutes] in [ledgerZone], strictly after [nowMs]. */
    fun nextTriggerUtcMs(nowMs: Long, ledgerZone: ZoneId, timeMinutes: Int): Long {
        val nowZoned = Instant.ofEpochMilli(nowMs).atZone(ledgerZone)
        val clamped = timeMinutes.coerceIn(0, 23 * 60 + 59)
        val targetTime = LocalTime.of(clamped / 60, clamped % 60)
        var candidate = nowZoned.toLocalDate().atTime(targetTime).atZone(ledgerZone)
        if (!candidate.toInstant().toEpochMilli().let { it > nowMs }) {
            candidate = nowZoned.toLocalDate().plusDays(1).atTime(targetTime).atZone(ledgerZone)
        }
        return candidate.toInstant().toEpochMilli()
    }

    /** True when today's scheduled time has already passed and today has not been checked yet. */
    fun shouldCatchUpToday(
        nowMs: Long,
        ledgerZone: ZoneId,
        timeMinutes: Int,
        lastCheckedEpochDay: Long?,
    ): Boolean {
        val nowZoned = Instant.ofEpochMilli(nowMs).atZone(ledgerZone)
        val today = nowZoned.toLocalDate()
        if (lastCheckedEpochDay == today.toEpochDay()) return false
        val clamped = timeMinutes.coerceIn(0, 23 * 60 + 59)
        val scheduledToday = today.atTime(LocalTime.of(clamped / 60, clamped % 60)).atZone(ledgerZone)
        return nowMs >= scheduledToday.toInstant().toEpochMilli()
    }

    fun scheduleNext(
        context: Context,
        nowMs: Long,
        ledgerZone: ZoneId,
        settings: ReminderSettings,
    ) {
        val app = context.applicationContext
        val alarm = app.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = nextTriggerUtcMs(nowMs, ledgerZone, settings.timeMinutes)
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, alarmPendingIntent(app))
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        app.getSystemService(AlarmManager::class.java)?.cancel(alarmPendingIntent(app))
        WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
    }

    fun enqueueImmediateCheck(context: Context) {
        val request = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun reconcile(context: Context, ledgerZone: ZoneId, nowMs: Long = System.currentTimeMillis()) {
        val prefs = DeviceReminderPreferences.of(context)
        val settings = prefs.current()
        if (!settings.enabled) {
            cancel(context)
            return
        }
        scheduleNext(context, nowMs, ledgerZone, settings)
        if (shouldCatchUpToday(nowMs, ledgerZone, settings.timeMinutes, prefs.lastCheckedEpochDay())) {
            enqueueImmediateCheck(context)
        }
    }

    fun todayEpochDay(nowMs: Long, ledgerZone: ZoneId): Long =
        Instant.ofEpochMilli(nowMs).atZone(ledgerZone).toLocalDate().toEpochDay()

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
