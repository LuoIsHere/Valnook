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
}
