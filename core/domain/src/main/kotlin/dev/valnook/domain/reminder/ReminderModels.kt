package dev.valnook.domain.reminder

import dev.valnook.domain.model.Currency
import kotlinx.coroutines.flow.Flow

enum class ReminderChannel { CREDIT, RECURRING, DEPOSIT }

enum class ReminderKind {
    CREDIT_DUE,
    CREDIT_STATEMENT,
    CREDIT_TEMP_LIMIT,
    RECURRING,
    DEPOSIT,
}

/** Device-local reminder configuration; never included in portable backups. */
data class ReminderSettings(
    val enabled: Boolean = false,
    val hideDetails: Boolean = true,
    val timeMinutes: Int = DEFAULT_TIME_MINUTES,
    val creditDueEnabled: Boolean = false,
    val creditDueOffsets: Set<Int> = DEFAULT_CREDIT_DUE_OFFSETS,
    val creditDueSkipPaidOff: Boolean = true,
    val creditStatementEnabled: Boolean = false,
    val creditTempLimitEnabled: Boolean = false,
    val creditTempLimitOffsets: Set<Int> = DEFAULT_TEMP_LIMIT_OFFSETS,
    val recurringEnabled: Boolean = false,
    val recurringOffsets: Set<Int> = DEFAULT_RECURRING_OFFSETS,
    val depositEnabled: Boolean = false,
    val depositOffsets: Set<Int> = DEFAULT_DEPOSIT_OFFSETS,
) {
    companion object {
        const val DEFAULT_TIME_MINUTES = 9 * 60
        val DEFAULT_CREDIT_DUE_OFFSETS = setOf(3, 1, 0)
        val DEFAULT_TEMP_LIMIT_OFFSETS = setOf(1, 0)
        val DEFAULT_RECURRING_OFFSETS = setOf(1, 0)
        val DEFAULT_DEPOSIT_OFFSETS = setOf(3, 1, 0)
    }
}

/** Pure domain reminder item ready for platform notification delivery or future local scheduling. */
data class PlannedReminder(
    val dedupKey: String,
    val channel: ReminderChannel,
    val kind: ReminderKind,
    val triggerEpochDay: Long,
    val targetEpochDay: Long,
    val offsetDays: Int,
    val title: String,
    val currency: Currency,
    val amountMinor: Long?,
    val hideDetails: Boolean,
)

/** Abstraction for device-local reminder preferences so feature modules stay platform-free. */
interface ReminderSettingsStore {
    val settings: Flow<ReminderSettings>

    fun current(): ReminderSettings

    suspend fun update(transform: (ReminderSettings) -> ReminderSettings)

    suspend fun clear()
}
