package dev.valnook.domain.quote

/**
 * Why a request to a price service failed. The status decides it where there is one; a request that never got an
 * answer is told apart by what went wrong. None of these carry the address asked or the key.
 */
enum class QuoteError {
    /** 401: the key is wrong or was revoked. */
    KEY_INVALID,
    /** EODHD's 402: today's calls are used up; they start again at 00:00 UTC. */
    QUOTA_EXCEEDED,
    /** EODHD's 404, or Finnhub's answer of all zeros: the service does not know the code. */
    NOT_FOUND,
    /** Finnhub's 403: the free plan does not cover this market. */
    NOT_COVERED,
    /** 429: too many calls in a short time. */
    RATE_LIMITED,
    /** Any other 4xx. */
    CLIENT,
    /** 5xx, or a redirect, which is never followed. */
    SERVER,
    TIMEOUT,
    DNS,
    NETWORK,
    /** An answer that was not what the service sends, or one too large to read. */
    PARSE,
}

/** A price service request that failed with [error]. Its message names only the error, never the request. */
class QuoteException(val error: QuoteError, val status: Int? = null) :
    Exception("Price service request failed: $error") {
    override fun toString(): String = "QuoteException($error${status?.let { ", status=$it" } ?: ""})"
}

/**
 * An EODHD account as `/api/user` reports it, which costs no call. [usedToday] counts the whole account's calls, so it
 * is right even with several devices on one key. [extraLeft] are bonus calls, spent once the daily ones are gone; they
 * do not come back at the reset, so they are never added to [leftToday].
 */
data class QuoteAccount(val paid: Boolean, val usedToday: Int, val dailyLimit: Int, val extraLeft: Int) {
    /** What is left of today's calls until 00:00 UTC. */
    val leftToday: Int get() = (dailyLimit - usedToday).coerceAtLeast(0)
}

/**
 * One match a service's search found. [symbol] is the code to ask that service for ("SPY.US" at EODHD, "SPY" at
 * Finnhub); [code] the bare code shown. EODHD names the [currency] and the last close; Finnhub covers US listings
 * only, which are in USD, and gives no close with a search.
 */
data class QuoteSearchResult(
    val provider: QuoteProviderId,
    val symbol: String,
    val code: String,
    val name: String,
    val type: String,
    val exchange: String,
    val currency: String?,
    val previousClose: QuotedClose? = null,
)

/**
 * Closes from EODHD for one code, in day order. [truncated] is set when the service said it left older days out,
 * which a free account does past one year. [servedAtMs] is the service's own time when it answered; null when it gave
 * none.
 */
data class QuotedSeries(val closes: List<QuotedClose>, val truncated: Boolean, val servedAtMs: Long? = null)

/**
 * Finnhub's quote: the latest price [priceE5] and its time [tSeconds], which is the close once the day is final.
 * [previousCloseE5] is the close of the trading day before; null when Finnhub gave none. [servedAtMs] is Finnhub's own
 * time when it answered; null when it gave none.
 */
data class FinnhubQuote(val priceE5: Long, val tSeconds: Long, val previousCloseE5: Long? = null,
    val servedAtMs: Long? = null)
