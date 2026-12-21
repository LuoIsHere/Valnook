package dev.valnook.domain.model

enum class RepeatUnit { DAY, WEEK, MONTH, YEAR }

enum class RecurringState { ACTIVE, PAUSED, ENDED }

enum class RecurringPauseReason { USER, ACCOUNT_DELETED, CATEGORY_DELETED, FAILED }

/**
 * The repeat rule of a recurring bill. Dates are epoch days in the ledger time zone; [timeMinutes] is the minute of
 * that day (0..1439) at which the bill falls due. At most one of [endEpochDay] and [endCount] may be set.
 */
data class RepeatRule(
    val unit: RepeatUnit,
    val every: Int = 1,
    val anchorEpochDay: Long,
    val monthEnd: Boolean = false,
    val timeMinutes: Int = 0,
    val endEpochDay: Long? = null,
    val endCount: Int? = null,
)

/** One scheduled occurrence: zero-based [index] from the anchor date, falling on [epochDay]. */
data class RecurringOccurrence(val index: Int, val epochDay: Long)

/**
 * Input to creating or editing a recurring bill.
 *
 * When creating with [startFromBillId] set, that existing bill becomes occurrence 0 and scheduling begins at index 1.
 * When creating with [anchorEpochDay] before today, [backfill] controls whether past occurrences before today are
 * recorded immediately on saving.
 */
data class RecurringBillDraft(
    val name: String,
    val type: BillType,
    val amountMinor: Long,
    val currencyCode: String,
    val cashAccountId: Long?,
    val toCashAccountId: Long? = null,
    val transferKind: TransferKind? = null,
    val counterparty: String = "",
    val categoryId: Long? = null,
    val subCategoryId: Long? = null,
    val note: String = "",
    val countInStats: Boolean = true,
    val reimbursable: Boolean = false,
    val tagIds: List<Long>? = null,
    val rule: RepeatRule,
    val backfill: Boolean = false,
    val startFromBillId: Long? = null,
)

data class RecurringBill(
    val id: Long,
    val uid: String,
    val name: String,
    val type: BillType,
    val amountMinor: Long,
    val currency: Currency,
    val cashAccountId: Long?,
    val toCashAccountId: Long?,
    val transferKind: TransferKind?,
    val counterparty: String,
    val categoryId: Long?,
    val subCategoryId: Long?,
    val note: String,
    val countInStats: Boolean,
    val reimbursable: Boolean,
    val rule: RepeatRule,
    val nextIndex: Int,
    val nextDueEpochDay: Long?,
    val state: RecurringState,
    val pauseReason: RecurringPauseReason?,
    val lastError: String?,
    val revision: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val tagIds: List<Long> = emptyList(),
    val recordedCount: Int = 0,
) {
    /** Number of occurrences missed so far when an active bill is waiting on an exchange rate. */
    fun waitingCount(todayEpochDay: Long): Int =
        if (state == RecurringState.ACTIVE && nextDueEpochDay != null && nextDueEpochDay <= todayEpochDay) {
            RecurringSchedule.countOnOrBefore(rule, nextIndex, todayEpochDay)
        } else 0
}

/** Source link carried by a bill generated from a recurring bill. */
data class RecurringBillSource(val id: Long, val name: String, val index: Int)

object RecurringBillRules {
    const val MAX_NAME_LENGTH = 30
    const val MAX_ITEMS = 200
    const val MAX_EVERY = 99
    const val MAX_END_COUNT = 999
    const val MAX_BATCH_PER_RUN = 500
    const val MAX_TIME_MINUTES = 23 * 60 + 59

    fun name(value: String): String {
        val trimmed = value.trim()
        val length = trimmed.codePointCount(0, trimmed.length)
        if (length !in 1..MAX_NAME_LENGTH) throw DomainException(ErrorCode.FORMAT)
        return trimmed
    }

    fun truncateName(value: String): String {
        val trimmed = value.trim()
        val count = trimmed.codePointCount(0, trimmed.length)
        return if (count <= MAX_NAME_LENGTH) trimmed
        else trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_NAME_LENGTH))
    }

    fun validateRule(rule: RepeatRule) {
        if (rule.every !in 1..MAX_EVERY) throw DomainException(ErrorCode.FORMAT)
        if (rule.timeMinutes !in 0..MAX_TIME_MINUTES) throw DomainException(ErrorCode.FORMAT)
        if (rule.monthEnd && rule.unit != RepeatUnit.MONTH && rule.unit != RepeatUnit.YEAR) {
            throw DomainException(ErrorCode.FORMAT)
        }
        if (rule.endEpochDay != null && rule.endCount != null) throw DomainException(ErrorCode.FORMAT)
        if (rule.endEpochDay != null && rule.endEpochDay < rule.anchorEpochDay) throw DomainException(ErrorCode.FORMAT)
        if (rule.endCount != null && rule.endCount !in 1..MAX_END_COUNT) throw DomainException(ErrorCode.FORMAT)
    }

    fun isSupportedType(type: BillType): Boolean =
        type == BillType.EXPENSE || type == BillType.INCOME || type == BillType.TRANSFER

    fun sameSchedule(a: RepeatRule, b: RepeatRule): Boolean =
        a.unit == b.unit && a.every == b.every && a.anchorEpochDay == b.anchorEpochDay && a.monthEnd == b.monthEnd
}
