package dev.valnook.app.reminder

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.valnook.domain.reminder.ReminderSettings
import dev.valnook.domain.reminder.ReminderSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Device-local reminder settings and 60-day delivery deduplication log.
 * Stored in its own SharedPreferences file and never included in portable backups.
 */
class DeviceReminderPreferences private constructor(
    private val prefs: SharedPreferences,
) : ReminderSettingsStore {
    private val mutable = MutableStateFlow(readSettings())
    override val settings: StateFlow<ReminderSettings> = mutable.asStateFlow()

    override fun current(): ReminderSettings = mutable.value

    override suspend fun update(transform: (ReminderSettings) -> ReminderSettings) {
        val next = transform(current())
        writeSettings(next)
        mutable.value = next
    }

    override suspend fun clear() {
        prefs.edit { clear() }
        mutable.value = ReminderSettings()
    }

    fun lastCheckedEpochDay(): Long? =
        if (prefs.contains(KEY_LAST_CHECKED_DAY)) prefs.getLong(KEY_LAST_CHECKED_DAY, 0L) else null

    fun setLastCheckedEpochDay(epochDay: Long) {
        prefs.edit { putLong(KEY_LAST_CHECKED_DAY, epochDay) }
    }

    fun readSentKeys(todayEpochDay: Long): Set<String> = readSentMap(todayEpochDay).keys

    fun recordSentKeys(keys: Collection<String>, todayEpochDay: Long) {
        if (keys.isEmpty()) return
        val map = readSentMap(todayEpochDay).toMutableMap()
        keys.forEach { map[it] = todayEpochDay }
        val pruned = pruneSentEntries(map, todayEpochDay)
        val json = JSONObject()
        pruned.forEach { (key, day) -> json.put(key, day) }
        prefs.edit { putString(KEY_SENT_LOG, json.toString()) }
    }

    private fun readSentMap(todayEpochDay: Long): Map<String, Long> {
        val raw = prefs.getString(KEY_SENT_LOG, null) ?: return emptyMap()
        val parsed = runCatching {
            val json = JSONObject(raw)
            buildMap {
                json.keys().forEachRemaining { key ->
                    put(key, json.optLong(key, todayEpochDay))
                }
            }
        }.getOrDefault(emptyMap())
        return pruneSentEntries(parsed, todayEpochDay)
    }

    private fun readSettings(): ReminderSettings = ReminderSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        hideDetails = prefs.getBoolean(KEY_HIDE_DETAILS, true),
        timeMinutes = prefs.getInt(KEY_TIME_MINUTES, ReminderSettings.DEFAULT_TIME_MINUTES)
            .coerceIn(0, 23 * 60 + 59),
        creditDueEnabled = prefs.getBoolean(KEY_CREDIT_DUE_ENABLED, false),
        creditDueOffsets = readOffsets(KEY_CREDIT_DUE_OFFSETS, ReminderSettings.DEFAULT_CREDIT_DUE_OFFSETS),
        creditDueSkipPaidOff = prefs.getBoolean(KEY_CREDIT_DUE_SKIP_PAID, true),
        creditStatementEnabled = prefs.getBoolean(KEY_CREDIT_STMT_ENABLED, false),
        creditTempLimitEnabled = prefs.getBoolean(KEY_CREDIT_TEMP_ENABLED, false),
        creditTempLimitOffsets = readOffsets(KEY_CREDIT_TEMP_OFFSETS, ReminderSettings.DEFAULT_TEMP_LIMIT_OFFSETS),
        recurringEnabled = prefs.getBoolean(KEY_RECURRING_ENABLED, false),
        recurringOffsets = readOffsets(KEY_RECURRING_OFFSETS, ReminderSettings.DEFAULT_RECURRING_OFFSETS),
        depositEnabled = prefs.getBoolean(KEY_DEPOSIT_ENABLED, false),
        depositOffsets = readOffsets(KEY_DEPOSIT_OFFSETS, ReminderSettings.DEFAULT_DEPOSIT_OFFSETS),
    )

    private fun writeSettings(value: ReminderSettings) {
        prefs.edit {
            putBoolean(KEY_ENABLED, value.enabled)
            putBoolean(KEY_HIDE_DETAILS, value.hideDetails)
            putInt(KEY_TIME_MINUTES, value.timeMinutes.coerceIn(0, 23 * 60 + 59))
            putBoolean(KEY_CREDIT_DUE_ENABLED, value.creditDueEnabled)
            putString(KEY_CREDIT_DUE_OFFSETS, value.creditDueOffsets.sorted().joinToString(","))
            putBoolean(KEY_CREDIT_DUE_SKIP_PAID, value.creditDueSkipPaidOff)
            putBoolean(KEY_CREDIT_STMT_ENABLED, value.creditStatementEnabled)
            putBoolean(KEY_CREDIT_TEMP_ENABLED, value.creditTempLimitEnabled)
            putString(KEY_CREDIT_TEMP_OFFSETS, value.creditTempLimitOffsets.sorted().joinToString(","))
            putBoolean(KEY_RECURRING_ENABLED, value.recurringEnabled)
            putString(KEY_RECURRING_OFFSETS, value.recurringOffsets.sorted().joinToString(","))
            putBoolean(KEY_DEPOSIT_ENABLED, value.depositEnabled)
            putString(KEY_DEPOSIT_OFFSETS, value.depositOffsets.sorted().joinToString(","))
        }
    }

    private fun readOffsets(key: String, default: Set<Int>): Set<Int> {
        val raw = prefs.getString(key, null) ?: return default
        if (raw.isBlank()) return emptySet()
        return raw.split(',').mapNotNull { it.toIntOrNull() }.filter { it in 0..30 }.toSet()
    }

    companion object {
        const val PREFS_NAME = "valnook_reminders"
        const val DEDUP_RETENTION_DAYS = 60L

        private const val KEY_ENABLED = "enabled"
        private const val KEY_HIDE_DETAILS = "hide_details"
        private const val KEY_TIME_MINUTES = "time_minutes"
        private const val KEY_CREDIT_DUE_ENABLED = "credit_due_enabled"
        private const val KEY_CREDIT_DUE_OFFSETS = "credit_due_offsets"
        private const val KEY_CREDIT_DUE_SKIP_PAID = "credit_due_skip_paid"
        private const val KEY_CREDIT_STMT_ENABLED = "credit_stmt_enabled"
        private const val KEY_CREDIT_TEMP_ENABLED = "credit_temp_enabled"
        private const val KEY_CREDIT_TEMP_OFFSETS = "credit_temp_offsets"
        private const val KEY_RECURRING_ENABLED = "recurring_enabled"
        private const val KEY_RECURRING_OFFSETS = "recurring_offsets"
        private const val KEY_DEPOSIT_ENABLED = "deposit_enabled"
        private const val KEY_DEPOSIT_OFFSETS = "deposit_offsets"
        private const val KEY_LAST_CHECKED_DAY = "last_checked_epoch_day"
        private const val KEY_SENT_LOG = "sent_keys_log"

        @Volatile private var instance: DeviceReminderPreferences? = null

        fun of(context: Context): DeviceReminderPreferences =
            instance ?: synchronized(this) {
                instance ?: DeviceReminderPreferences(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }

        /** Keeps only keys recorded within [DEDUP_RETENTION_DAYS] of [todayEpochDay]. */
        fun pruneSentEntries(entries: Map<String, Long>, todayEpochDay: Long): Map<String, Long> {
            val cutoff = todayEpochDay - DEDUP_RETENTION_DAYS
            return entries.filterValues { it >= cutoff }
        }
    }
}
