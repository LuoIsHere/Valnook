package dev.valnook.app.reminder

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.valnook.app.MainActivity
import dev.valnook.app.R
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.reminder.PlannedReminder
import dev.valnook.domain.reminder.ReminderChannel
import dev.valnook.domain.reminder.ReminderKind

object ReminderNotifier {
    const val CHANNEL_CREDIT = "reminders_credit"
    const val CHANNEL_RECURRING = "reminders_recurring"
    const val CHANNEL_DEPOSIT = "reminders_deposit"
    const val EXTRA_CALENDAR_DAY = "dev.valnook.app.EXTRA_CALENDAR_DAY"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channels = listOf(
            NotificationChannel(CHANNEL_CREDIT, context.getString(R.string.reminder_channel_credit),
                NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHANNEL_RECURRING, context.getString(R.string.reminder_channel_recurring),
                NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHANNEL_DEPOSIT, context.getString(R.string.reminder_channel_deposit),
                NotificationManager.IMPORTANCE_DEFAULT),
        )
        channels.forEach(manager::createNotificationChannel)
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** Posts grouped local notifications per channel and returns the dedup keys that were actually posted. */
    fun notify(context: Context, items: List<PlannedReminder>): List<String> {
        if (items.isEmpty() || !hasPermission(context)) return emptyList()
        ensureChannels(context)
        val manager = NotificationManagerCompat.from(context)
        val posted = mutableListOf<String>()
        items.groupBy { it.channel }.forEach { (channel, group) ->
            val targetDay = group.minOf { it.targetEpochDay }
            val channelId = when (channel) {
                ReminderChannel.CREDIT -> CHANNEL_CREDIT
                ReminderChannel.RECURRING -> CHANNEL_RECURRING
                ReminderChannel.DEPOSIT -> CHANNEL_DEPOSIT
            }
            val notificationId = when (channel) {
                ReminderChannel.CREDIT -> 22041
                ReminderChannel.RECURRING -> 22042
                ReminderChannel.DEPOSIT -> 22043
            }
            val lines = group.map { formatLine(context, it) }
            val title = context.getString(
                when (channel) {
                    ReminderChannel.CREDIT -> R.string.reminder_channel_credit
                    ReminderChannel.RECURRING -> R.string.reminder_channel_recurring
                    ReminderChannel.DEPOSIT -> R.string.reminder_channel_deposit
                },
            )
            val intent = Intent(context, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_CALENDAR_DAY, targetDay)
            val pending = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(dev.valnook.core.designsystem.R.drawable.ic_bell)
                .setContentTitle(title)
                .setContentText(lines.first())
                .setAutoCancel(true)
                .setContentIntent(pending)
            if (lines.size > 1) {
                val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
                lines.forEach(style::addLine)
                builder.setStyle(style)
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                manager.notify(notificationId, builder.build())
                posted += group.map { it.dedupKey }
            }
        }
        return posted
    }

    private fun formatLine(context: Context, item: PlannedReminder): String {
        val res = context.resources
        if (item.hideDetails) {
            return when (item.kind) {
                ReminderKind.CREDIT_DUE -> when (item.offsetDays) {
                    0 -> res.getQuantityString(R.plurals.reminder_masked_credit_due_today, 1, 1)
                    1 -> res.getQuantityString(R.plurals.reminder_masked_credit_due_tomorrow, 1, 1)
                    else -> res.getQuantityString(R.plurals.reminder_masked_credit_due_in, 1, 1, item.offsetDays)
                }
                ReminderKind.CREDIT_STATEMENT -> res.getQuantityString(R.plurals.reminder_masked_credit_stmt, 1, 1)
                ReminderKind.CREDIT_TEMP_LIMIT -> res.getQuantityString(R.plurals.reminder_masked_credit_temp, 1, 1)
                ReminderKind.RECURRING -> res.getQuantityString(R.plurals.reminder_masked_recurring, 1, 1)
                ReminderKind.DEPOSIT -> res.getQuantityString(R.plurals.reminder_masked_deposit, 1, 1)
            }
        }
        val money = item.amountMinor?.let {
            "${DecimalRules.format_display(it, item.currency.fraction_digits)} ${item.currency.code}"
        }.orEmpty()
        return when (item.kind) {
            ReminderKind.CREDIT_DUE -> context.getString(R.string.reminder_detail_credit_due, item.title, money)
            ReminderKind.CREDIT_STATEMENT -> context.getString(R.string.reminder_detail_credit_stmt, item.title, money)
            ReminderKind.CREDIT_TEMP_LIMIT -> context.getString(R.string.reminder_detail_credit_temp, item.title, money)
            ReminderKind.RECURRING -> context.getString(R.string.reminder_detail_recurring, item.title, money)
            ReminderKind.DEPOSIT -> context.getString(R.string.reminder_detail_deposit, item.title, money)
        }
    }
}
