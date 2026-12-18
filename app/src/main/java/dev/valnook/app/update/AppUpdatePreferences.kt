package dev.valnook.app.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * What this installation knows about app versions: whose release notes were last closed. It belongs to the app on
 * this device, not to the financial data, so it is never backed up and clearing all data keeps it. Clearing the app's
 * storage in the system settings removes it, and onboarding then starts again as on a new install.
 */
class AppUpdatePreferences(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(NAME, Context.MODE_PRIVATE))

    /** The version whose release notes were last closed, or recorded without showing them; null when none was. */
    val lastSeenVersion: String? get() = preferences.getString(LAST_SEEN, null)

    fun markSeen(version: String) = preferences.edit { putString(LAST_SEEN, version) }

    private companion object {
        const val NAME = "app_updates"
        const val LAST_SEEN = "last_seen_version"
    }
}
