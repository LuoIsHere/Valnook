package dev.valnook.app.bills

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-local unread counter of bills automatically recorded by recurring bills.
 * Excluded from backups and cleared when real data is wiped.
 */
class RecurringPreferences private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val unread = MutableStateFlow(preferences.getInt(UNREAD_RECORDED, 0).coerceAtLeast(0))

    val unreadRecorded: StateFlow<Int> = unread.asStateFlow()

    fun addRecorded(count: Int) {
        if (count <= 0) return
        val next = (unread.value + count).coerceAtLeast(0)
        preferences.edit { putInt(UNREAD_RECORDED, next) }
        unread.value = next
    }

    fun consumeUnread() {
        if (unread.value == 0) return
        preferences.edit { putInt(UNREAD_RECORDED, 0) }
        unread.value = 0
    }

    fun clear() {
        preferences.edit { clear() }
        unread.value = 0
    }

    companion object {
        private const val PREFS_NAME = "recurring_bills"
        private const val UNREAD_RECORDED = "unread_recorded"

        @Volatile private var instance: RecurringPreferences? = null

        fun of(context: Context): RecurringPreferences =
            instance ?: synchronized(this) { instance ?: RecurringPreferences(context).also { instance = it } }
    }
}
