package dev.valnook.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Hands the idle-friendly alarm straight to WorkManager to avoid ANR inside the broadcast window. */
class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!DeviceReminderPreferences.of(context).current().enabled) return
        ReminderAlarmScheduler.enqueueImmediateCheck(context)
    }
}
