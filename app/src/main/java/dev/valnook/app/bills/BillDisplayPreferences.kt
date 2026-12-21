package dev.valnook.app.bills

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local bill list display preferences, stored on this device only and excluded from backups and clear-data resets.
 */
class BillDisplayPreferences private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val showGroup = MutableStateFlow(preferences.getBoolean(SHOW_ACCOUNT_GROUP, false))

    val showAccountGroup: StateFlow<Boolean> = showGroup.asStateFlow()

    fun setShowAccountGroup(on: Boolean) {
        preferences.edit { putBoolean(SHOW_ACCOUNT_GROUP, on) }
        showGroup.value = on
    }

    companion object {
        private const val PREFS_NAME = "bill_display"
        private const val SHOW_ACCOUNT_GROUP = "show_account_group"

        // Holds only the process-scoped application context via SharedPreferences.
        @Volatile private var instance: BillDisplayPreferences? = null

        fun of(context: Context): BillDisplayPreferences =
            instance ?: synchronized(this) { instance ?: BillDisplayPreferences(context).also { instance = it } }
    }
}
