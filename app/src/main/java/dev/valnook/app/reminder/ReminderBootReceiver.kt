package dev.valnook.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.valnook.app.ValnookApplication

/**
 * Restores scheduled work after device reboot or app update. Reminder rescheduling stays in its own branch so future
 * widget receivers can add an independent branch even when reminders are turned off.
 */
class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        reconcileRemindersOnBoot(context)
    }

    private fun reconcileRemindersOnBoot(context: Context) {
        if (!DeviceReminderPreferences.of(context).current().enabled) return
        val app = context.applicationContext as? ValnookApplication ?: return
        app.reconcileRemindersFromBoot()
    }
}
