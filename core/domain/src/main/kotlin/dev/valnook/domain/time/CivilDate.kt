package dev.valnook.domain.time

/**
 * A date of the proleptic Gregorian calendar, converted to and from days since 1970-01-01 on plain numbers (after
 * Howard Hinnant's "chrono-Compatible Low-Level Date Algorithms").
 */
data class CivilDate(val year: Long, val month: Int, val day: Int) {
    /** [month] is 1..12 and [day] 1..31; a day past the month's end runs on into the next month. */
    fun epochDay(): Long {
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400L)
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    companion object {
        fun of(epochDay: Long): CivilDate {
            val z = epochDay + 719_468
            val era = z.floorDiv(146_097L)
            val dayOfEra = z - era * 146_097
            val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
            val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
            val mp = (5 * dayOfYear + 2) / 153
            val day = (dayOfYear - (153 * mp + 2) / 5 + 1).toInt()
            val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
            return CivilDate(year, month, day)
        }

        fun isLeapYear(year: Long): Boolean = (year % 4L == 0L && year % 100L != 0L) || year % 400L == 0L

        fun daysInMonth(year: Long, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeapYear(year)) 29 else 28
            else -> error("Invalid month: $month")
        }

        /** 0 for Monday through 6 for Sunday; 1970-01-01 was a Thursday. */
        fun dayOfWeek(epochDay: Long): Int = (epochDay + 3).mod(7L).toInt()
    }
}
