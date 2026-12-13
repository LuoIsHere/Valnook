package dev.valnook.domain.quote

/**
 * When a US close counts as final, and which days are missing, worked out in UTC on plain numbers: days count from
 * 1970-01-01, moments are epoch milliseconds, and Finnhub's quote time is epoch seconds.
 *
 * US markets close at 20:00 UTC in summer time and 21:00 UTC in winter time. Two hours after the summer close, 22:00
 * UTC, a day's close is taken as final all year round; before that a quote may still be moving, so it is not stored.
 */
object QuoteRules {
    const val DAY_MS = 86_400_000L
    private const val DAY_SECONDS = 86_400L
    /** 22:00 UTC: from here a day's close is final. */
    const val FINAL_AFTER_MS = 22L * 60 * 60 * 1000

    /** The UTC calendar day of [atMs]. */
    fun utcDay(atMs: Long): Long = atMs.floorDiv(DAY_MS)

    /** 0 for Monday through 6 for Sunday; 1970-01-01 was a Thursday. */
    fun dayOfWeek(epochDay: Long): Int = (epochDay + 3).mod(7L).toInt()

    fun isWeekday(epochDay: Long): Boolean = dayOfWeek(epochDay) < 5

    /**
     * The latest weekday whose close is final at [nowMs]: today after 22:00 UTC, otherwise the day before, and over a
     * weekend the Friday. Once this day has been checked, nothing new can be there until it moves on.
     */
    fun eligibleTradingDay(nowMs: Long): Long {
        var day = utcDay(nowMs)
        if (nowMs - day * DAY_MS < FINAL_AFTER_MS) day--
        while (!isWeekday(day)) day--
        return day
    }

    /** The trading day a Finnhub quote belongs to: the UTC day of its time [tSeconds]. */
    fun closeDay(tSeconds: Long): Long = tSeconds.floorDiv(DAY_SECONDS)

    /** Whether [epochDay]'s close is final at [nowMs]. An early close (18:00 UTC) waits for 22:00 like any other day. */
    fun isFinal(epochDay: Long, nowMs: Long): Boolean = nowMs >= epochDay * DAY_MS + FINAL_AFTER_MS

    /**
     * The weekdays strictly between [lastDay] and [newDay] that could have had a close nobody fetched. Market holidays
     * are counted too, since no holiday calendar is kept; the user is told those can be ignored.
     */
    fun missingWeekdays(lastDay: Long, newDay: Long): List<Long> =
        if (newDay - lastDay <= 1) emptyList() else (lastDay + 1 until newDay).filter(::isWeekday)

    /**
     * The EODHD code of a US stock or fund Finnhub calls [finnhubSymbol]: "SPY" is "SPY.US". A class share's dot
     * becomes a dash ("BRK.B" is "BRK-B.US"), since EODHD keeps the dot for the exchange.
     */
    fun eodhdSymbolFor(finnhubSymbol: String): String = finnhubSymbol.trim().uppercase().replace('.', '-') + ".US"

    /**
     * The Finnhub code of a US listing EODHD calls [eodhdSymbol] ("SPY.US" is "SPY", "BRK-B.US" is "BRK.B"); null for
     * other markets, which Finnhub's free plan does not cover.
     */
    fun finnhubSymbolFor(eodhdSymbol: String): String? {
        val code = eodhdSymbol.trim().uppercase()
        if (!code.endsWith(".US") || code.length <= 3) return null
        return code.removeSuffix(".US").replace('-', '.')
    }

    /**
     * What to search the services for, from an instrument's own code: its market suffix goes, as the services write
     * markets their own way ("600519.SH" searches "600519"). A class share's letter stays ("BRK.B").
     */
    fun searchTextFor(symbol: String): String =
        symbol.trim().replace(Regex("\\.(SH|SZ|SS|SHG|SHE|HK|US)$", RegexOption.IGNORE_CASE), "")

    /** [epochDay] as the services write dates, YYYY-MM-DD (proleptic Gregorian, years 0 to 9999). */
    fun isoDate(epochDay: Long): String {
        val (year, month, day) = civil(epochDay)
        require(year in 0..9999) { "year out of range" }
        return year.toString().padStart(4, '0') + "-" + month.toString().padStart(2, '0') + "-" +
            day.toString().padStart(2, '0')
    }

    /** The day a YYYY-MM-DD date names; null for any other text or a day that does not exist. */
    fun parseIsoDate(text: String): Long? {
        if (text.length != 10 || text[4] != '-' || text[7] != '-') return null
        val parts = listOf(text.substring(0, 4), text.substring(5, 7), text.substring(8, 10))
        if (parts.any { part -> part.any { it !in '0'..'9' } }) return null
        val (year, month, day) = parts.map { it.toInt() }
        if (month !in 1..12 || day < 1) return null
        val day0 = days(year.toLong(), month, day)
        return day0.takeIf { civil(it) == Triple(year.toLong(), month, day) }
    }

    // Civil calendar conversions after Howard Hinnant's "chrono-Compatible Low-Level Date Algorithms".
    private fun days(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400L)
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    private fun civil(epochDay: Long): Triple<Long, Int, Int> {
        val z = epochDay + 719_468
        val era = z.floorDiv(146_097L)
        val dayOfEra = z - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val mp = (5 * dayOfYear + 2) / 153
        val day = (dayOfYear - (153 * mp + 2) / 5 + 1).toInt()
        val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return Triple(year, month, day)
    }
}
