package dev.valnook.app.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * What this installation knows about app versions: whose release notes were last closed, and the daily check for
 * updates. It belongs to the app on this device, not to the financial data, so it is never backed up and clearing all
 * data keeps it: like the price sources' switches, it decides what this device does online. Clearing the app's storage
 * in the system settings removes it, and onboarding then starts again as on a new install.
 */
class AppUpdatePreferences(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(NAME, Context.MODE_PRIVATE))

    /** The version whose release notes were last closed, or recorded without showing them; null when none was. */
    val lastSeenVersion: String? get() = preferences.getString(LAST_SEEN, null)

    fun markSeen(version: String) = preferences.edit { putString(LAST_SEEN, version) }

    /** Whether to check for updates once a day; off unless turned on. */
    val autoCheck: Boolean get() = preferences.getBoolean(AUTO_CHECK, false)

    /** The local epoch day the daily check last finished, or was turned on; null when never. */
    val autoCheckedDay: Long? get() = if (preferences.contains(CHECKED_DAY)) preferences.getLong(CHECKED_DAY, 0) else null

    /** The newer release the daily check last asked about with a dialog. */
    val announcedVersion: String? get() = preferences.getString(ANNOUNCED, null)

    /** Turning it on on [today] counts as that day's check, so the first comes the next day. */
    fun setAutoCheck(on: Boolean, today: Long) = preferences.edit {
        putBoolean(AUTO_CHECK, on)
        if (on) putLong(CHECKED_DAY, today)
    }

    fun markAutoChecked(day: Long) = preferences.edit { putLong(CHECKED_DAY, day) }

    fun markAnnounced(version: String) = preferences.edit { putString(ANNOUNCED, version) }

    private companion object {
        const val NAME = "app_updates"
        const val LAST_SEEN = "last_seen_version"
        const val AUTO_CHECK = "auto_check"
        const val CHECKED_DAY = "auto_checked_day"
        const val ANNOUNCED = "announced_version"
    }
}
