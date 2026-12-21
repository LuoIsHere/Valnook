package dev.valnook.domain.model

import dev.valnook.domain.time.CivilDate

/**
 * Pure Gregorian calendar math for [RepeatRule], free of `java.time` and `BigDecimal`.
 * Every occurrence is computed directly from [RepeatRule.anchorEpochDay] so clamping 31 -> 28 never drifts.
 */
object RecurringSchedule {
    /** The date of the zero-based [index] occurrence without applying end limits. */
    fun dateAt(rule: RepeatRule, index: Int): Long {
        require(index >= 0) { "index must be non-negative" }
        require(rule.every in 1..RecurringBillRules.MAX_EVERY) { "every out of range" }
        val step = index.toLong() * rule.every.toLong()
        return when (rule.unit) {
            RepeatUnit.DAY -> rule.anchorEpochDay + step
            RepeatUnit.WEEK -> rule.anchorEpochDay + step * 7L
            RepeatUnit.MONTH -> addMonths(rule.anchorEpochDay, step, rule.monthEnd)
            RepeatUnit.YEAR -> addMonths(rule.anchorEpochDay, step * 12L, rule.monthEnd)
        }
    }

    fun isWithinEnd(rule: RepeatRule, index: Int, epochDay: Long): Boolean {
        if (index < 0) return false
        val endCount = rule.endCount
        if (endCount != null && index >= endCount) return false
        val endEpochDay = rule.endEpochDay
        if (endEpochDay != null && epochDay > endEpochDay) return false
        return true
    }

    fun occurrenceAt(rule: RepeatRule, index: Int): RecurringOccurrence? {
        if (index < 0) return null
        val endCount = rule.endCount
        if (endCount != null && index >= endCount) return null
        val day = dateAt(rule, index)
        return if (isWithinEnd(rule, index, day)) RecurringOccurrence(index, day) else null
    }

    /**
     * First occurrence with `index >= startIndex` and `epochDay >= minEpochDay` that still fits within end limits.
     * Returns null when the rule has ended before reaching [minEpochDay].
     */
    fun firstOnOrAfter(rule: RepeatRule, startIndex: Int = 0, minEpochDay: Long): RecurringOccurrence? {
        if (startIndex < 0) return null
        var k = maxOf(startIndex, estimateIndexForDay(rule, minEpochDay))
        while (k > startIndex && dateAt(rule, k - 1) >= minEpochDay) k--
        while (true) {
            val occ = occurrenceAt(rule, k) ?: return null
            if (occ.epochDay >= minEpochDay) return occ
            k++
        }
    }

    /** Number of valid occurrences with `index >= startIndex` and `epochDay < beforeEpochDay`. */
    fun countBefore(rule: RepeatRule, startIndex: Int = 0, beforeEpochDay: Long): Int {
        if (startIndex < 0) return 0
        val endCount = rule.endCount
        if (endCount != null && startIndex >= endCount) return 0
        val firstAfter = firstOnOrAfter(rule, startIndex, beforeEpochDay)
        if (firstAfter != null) return (firstAfter.index - startIndex).coerceAtLeast(0)
        // Rule ended before reaching beforeEpochDay; find the exact last valid index.
        val upper = endCount?.minus(1) ?: estimateIndexForDay(rule, rule.endEpochDay ?: beforeEpochDay) + 2
        var count = 0
        var k = startIndex
        while (k <= upper) {
            val occ = occurrenceAt(rule, k) ?: break
            if (occ.epochDay >= beforeEpochDay) break
            count++
            k++
        }
        return count
    }

    /** Number of valid occurrences with `index >= startIndex` and `epochDay <= throughEpochDay`. */
    fun countOnOrBefore(rule: RepeatRule, startIndex: Int = 0, throughEpochDay: Long): Int =
        countBefore(rule, startIndex, throughEpochDay + 1L)

    /** Up to [limit] upcoming occurrences starting at [startIndex]. */
    fun upcoming(rule: RepeatRule, startIndex: Int, limit: Int): List<RecurringOccurrence> {
        if (limit <= 0 || startIndex < 0) return emptyList()
        val result = ArrayList<RecurringOccurrence>(limit)
        var k = startIndex
        while (result.size < limit) {
            val occ = occurrenceAt(rule, k) ?: break
            result.add(occ)
            k++
        }
        return result
    }

    /** All valid occurrences with `index >= startIndex` in `[fromEpochDay, toEpochDay]`, capped at [limit]. */
    fun occurrencesInRange(
        rule: RepeatRule,
        startIndex: Int,
        fromEpochDay: Long,
        toEpochDay: Long,
        limit: Int = Int.MAX_VALUE,
    ): List<RecurringOccurrence> {
        if (limit <= 0 || toEpochDay < fromEpochDay || startIndex < 0) return emptyList()
        val first = firstOnOrAfter(rule, startIndex, fromEpochDay) ?: return emptyList()
        if (first.epochDay > toEpochDay) return emptyList()
        val result = ArrayList<RecurringOccurrence>()
        var k = first.index
        while (result.size < limit) {
            val occ = occurrenceAt(rule, k) ?: break
            if (occ.epochDay > toEpochDay) break
            result.add(occ)
            k++
        }
        return result
    }

    /**
     * Exact rational multiplier `(numerator, denominator)` converting one occurrence's amount into a monthly average:
     * DAY: `365 / (12 * every)`, WEEK: `52 / (12 * every)`, MONTH: `1 / every`, YEAR: `1 / (12 * every)`.
     */
    fun monthlyRatio(rule: RepeatRule): Pair<Long, Long> {
        val every = rule.every.toLong()
        return when (rule.unit) {
            RepeatUnit.DAY -> 365L to (12L * every)
            RepeatUnit.WEEK -> 52L to (12L * every)
            RepeatUnit.MONTH -> 1L to every
            RepeatUnit.YEAR -> 1L to (12L * every)
        }
    }

    private fun addMonths(anchorEpochDay: Long, monthsToAdd: Long, monthEnd: Boolean): Long {
        val anchor = CivilDate.of(anchorEpochDay)
        val totalMonths = anchor.year * 12L + (anchor.month - 1).toLong() + monthsToAdd
        val targetYear = totalMonths.floorDiv(12L)
        val targetMonth = totalMonths.mod(12L).toInt() + 1
        val maxDay = CivilDate.daysInMonth(targetYear, targetMonth)
        val targetDay = if (monthEnd) maxDay else minOf(anchor.day, maxDay)
        return CivilDate(targetYear, targetMonth, targetDay).epochDay()
    }

    private fun estimateIndexForDay(rule: RepeatRule, targetDay: Long): Int {
        val diff = targetDay - rule.anchorEpochDay
        if (diff <= 0L) return 0
        val every = rule.every.toLong()
        val approx = when (rule.unit) {
            RepeatUnit.DAY -> diff / every
            RepeatUnit.WEEK -> diff / (every * 7L)
            RepeatUnit.MONTH -> {
                val anchor = CivilDate.of(rule.anchorEpochDay)
                val target = CivilDate.of(targetDay)
                val monthDiff = (target.year - anchor.year) * 12L + (target.month - anchor.month)
                ((monthDiff / every) - 1L).coerceAtLeast(0L)
            }
            RepeatUnit.YEAR -> {
                val anchor = CivilDate.of(rule.anchorEpochDay)
                val target = CivilDate.of(targetDay)
                (((target.year - anchor.year) / every) - 1L).coerceAtLeast(0L)
            }
        }
        return approx.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
}
