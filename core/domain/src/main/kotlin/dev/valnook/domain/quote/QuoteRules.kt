package dev.valnook.domain.quote

import dev.valnook.domain.time.CivilDate

/**
 * When a US close counts as final, and which days are missing, worked out in UTC on plain numbers: days count from
 * 1970-01-01, moments are epoch milliseconds, and Finnhub's quote time is epoch seconds. Which days the markets trade
 * is [UsMarketCalendar]'s.
 *
 * US markets close at 20:00 UTC in summer time and 21:00 UTC in winter time. Two hours after the summer close, 22:00
 * UTC, a day's close is taken as final all year round; before that a quote may still be moving, so it is not stored.
 */
object QuoteRules {
    const val DAY_MS = 86_400_000L
    private const val DAY_SECONDS = 86_400L
    /** 22:00 UTC: from here a day's close is final. */
    const val FINAL_AFTER_MS = 22L * 60 * 60 * 1000
    private const val MAX_KEY = 256
    /** The longest code either service is asked for, as long as an instrument's own symbol may be. */
    const val MAX_SYMBOL = 100
    /** Finnhub's free plan covers US listings only, all priced in dollars. */
    const val FINNHUB_CURRENCY = "USD"

    /** The UTC calendar day of [atMs]. */
    fun utcDay(atMs: Long): Long = atMs.floorDiv(DAY_MS)

    /** 0 for Monday through 6 for Sunday; 1970-01-01 was a Thursday. */
    fun dayOfWeek(epochDay: Long): Int = (epochDay + 3).mod(7L).toInt()

    fun isWeekday(epochDay: Long): Boolean = dayOfWeek(epochDay) < 5

    /**
     * The latest US trading day whose close is final at [nowMs]: today after 22:00 UTC, otherwise the trading day
     * before. Once its close is stored, nothing new can be there until [nextCloseAt].
     */
    fun eligibleTradingDay(nowMs: Long): Long {
        val today = utcDay(nowMs)
        return if (UsMarketCalendar.isTradingDay(today) && isFinal(today, nowMs)) today
            else UsMarketCalendar.tradingDayBefore(today)
    }

    /** When the close after [eligibleTradingDay]'s becomes final. */
    fun nextCloseAt(nowMs: Long): Long =
        UsMarketCalendar.tradingDayAfter(eligibleTradingDay(nowMs)) * DAY_MS + FINAL_AFTER_MS

    /** The trading day a Finnhub quote belongs to: the UTC day of its time [tSeconds]. */
    fun closeDay(tSeconds: Long): Long = tSeconds.floorDiv(DAY_SECONDS)

    /** Whether [epochDay]'s close is final at [nowMs]. An early close (18:00 UTC) waits for 22:00 like any other day. */
    fun isFinal(epochDay: Long, nowMs: Long): Boolean = nowMs >= epochDay * DAY_MS + FINAL_AFTER_MS

    /**
     * The latest final close [quote] holds: its own price once that day's close is final. While the day's session
     * still runs, that price is not a close, but the quote also carries the close before it, which belongs to the
     * trading day before. Null when it carries none. What time it is comes from the answer itself, so a device clock
     * that runs ahead never turns a moving price into a close; [nowMs], the device's, stands in when it named none.
     */
    fun finalClose(quote: FinnhubQuote, nowMs: Long): QuotedClose? {
        val day = closeDay(quote.tSeconds)
        if (isFinal(day, quote.servedAtMs ?: nowMs)) return QuotedClose(day, quote.priceE5)
        return quote.previousCloseE5?.let { QuotedClose(UsMarketCalendar.tradingDayBefore(day), it) }
    }

    /** The US trading days strictly between [lastDay] and [newDay]: each had a close nobody fetched. */
    fun missingTradingDays(lastDay: Long, newDay: Long): List<Long> =
        if (newDay - lastDay <= 1) emptyList() else (lastDay + 1 until newDay).filter(UsMarketCalendar::isTradingDay)

    /**
     * Whether [text] could be a service's key: up to [MAX_KEY] visible ASCII characters. Anything else would break the
     * request's header or address.
     */
    fun isKey(text: String): Boolean = text.length in 1..MAX_KEY && text.all { it in '!'..'~' }

    /**
     * Whether [text] could be a service's code: printable ASCII with a letter or digit in it, no space around it and
     * none of the characters that separate an address's parts. Codes come from a search, or from a restored backup.
     */
    fun isSymbol(text: String): Boolean = text.length in 1..MAX_SYMBOL && text == text.trim() &&
        text.all { it in ' '..'~' && it !in ADDRESS_SEPARATORS } &&
        text.any { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }

    /**
     * Whether [text] could be a currency as a service names it: a few capital letters, not only ISO codes ("GBX").
     * EODHD writes "Unknown" where it has none, which is too long to be one.
     */
    fun isCurrency(text: String): Boolean = text.length in 1..MAX_CURRENCY && text.all { it in 'A'..'Z' }

    private const val ADDRESS_SEPARATORS = "/\\?#%"
    private const val MAX_CURRENCY = 5

    /**
     * The EODHD code of a US stock or fund Finnhub calls [finnhubSymbol]: "SPY" is "SPY.US". A class share's dot
     * becomes a dash ("BRK.B" is "BRK-B.US"), since EODHD keeps the dot for the exchange.
     */
    fun eodhdSymbolFor(finnhubSymbol: String): String = finnhubSymbol.trim().uppercase().replace('.', '-') + ".US"

    /**
     * The Finnhub code of a US listing EODHD calls [eodhdSymbol] ("SPY.US" is "SPY", "BRK-B.US" is "BRK.B"). Null for
     * other markets, which Finnhub's free plan does not cover, and for a dash before more than one letter, as in a
     * preferred share ("BAC-PL.US"), which the two services write in unrelated ways.
     */
    fun finnhubSymbolFor(eodhdSymbol: String): String? {
        val code = eodhdSymbol.trim().uppercase()
        if (!code.endsWith(".US") || code.length <= 3) return null
        val bare = code.removeSuffix(".US")
        val dash = bare.indexOf('-')
        if (dash >= 0 && dash != bare.length - 2) return null
        return bare.replace('-', '.')
    }

    /**
     * What to search the services for, from an instrument's own code: its market suffix goes, as the services write
     * markets their own way ("600519.SH" searches "600519"). A class share's letter stays ("BRK.B").
     */
    fun searchTextFor(symbol: String): String =
        symbol.trim().replace(Regex("\\.(SH|SZ|SS|SHG|SHE|HK|US)$", RegexOption.IGNORE_CASE), "")

    /** [epochDay] as the services write dates, YYYY-MM-DD (proleptic Gregorian, years 0 to 9999). */
    fun isoDate(epochDay: Long): String {
        val (year, month, day) = CivilDate.of(epochDay)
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
        val date = CivilDate(year.toLong(), month, day)
        // A day its month does not have runs on into the next one, so it comes back as another date.
        return date.epochDay().takeIf { CivilDate.of(it) == date }
    }
}
