package dev.valnook.domain.quote

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Why a price data action or the daily update stopped; stored by name. */
enum class QuoteSyncError {
    /** No key saved for the service the action needs. */
    NO_KEY,
    KEY_INVALID,
    /** EODHD's calls for today are used up; they start again at 08:00 Beijing time. */
    QUOTA_EXCEEDED,
    /** The service does not know the instrument's code. */
    NOT_FOUND,
    /** Finnhub's free plan does not cover the instrument's market. */
    NOT_COVERED,
    RATE_LIMITED,
    NETWORK,
    TIMEOUT,
    /** The service failed or answered something it should not. */
    SERVICE,
    PARSE,
    STORAGE,
    /** The instrument, its codes or the data changed while the request was out, so the answer was not stored. */
    CHANGED;

    companion object {
        fun of(error: QuoteError): QuoteSyncError = when (error) {
            QuoteError.KEY_INVALID -> KEY_INVALID
            QuoteError.QUOTA_EXCEEDED -> QUOTA_EXCEEDED
            QuoteError.NOT_FOUND -> NOT_FOUND
            QuoteError.NOT_COVERED -> NOT_COVERED
            QuoteError.RATE_LIMITED -> RATE_LIMITED
            QuoteError.TIMEOUT -> TIMEOUT
            QuoteError.DNS, QuoteError.NETWORK -> NETWORK
            QuoteError.CLIENT, QuoteError.SERVER -> SERVICE
            QuoteError.PARSE -> PARSE
        }

        fun named(name: String?): QuoteSyncError? = entries.firstOrNull { it.name == name }
    }
}

/** A price data action that failed with [error]. Like [QuoteException] it never names the request or a key. */
class QuoteSyncException(val error: QuoteSyncError) : Exception("Price data action failed: $error")

/** One linked instrument's daily-update record on this device. */
data class InstrumentQuoteStatus(
    /** The latest trading day a close was stored for, from either service. */
    val lastCloseDay: Long? = null,
    val lastCheckedAtMs: Long? = null,
    /** Why the last request for this instrument failed; null after a success. */
    val lastError: QuoteSyncError? = null,
)

data class QuoteSyncStatus(
    /** False in the demo, which never goes online. */
    val available: Boolean = false,
    val savedKeys: Set<QuoteProviderId> = emptySet(),
    /** Keys a request has accepted since they were saved; a restored key counts as unchecked. */
    val verifiedKeys: Set<QuoteProviderId> = emptySet(),
    /** The switch for the daily Finnhub update. Off, instruments set to update daily keep their price locked. */
    val autoEnabled: Boolean = false,
    /** "Don't show again" for the note on what the daily update sends. */
    val noticeDismissed: Boolean = false,
    val running: Boolean = false,
    /** The latest trading day the daily update has asked about. */
    val lastCheckedDay: Long? = null,
    val lastRunAtMs: Long? = null,
    /** Why the last daily update stopped; null after one that finished. */
    val lastError: QuoteSyncError? = null,
    val instruments: Map<Long, InstrumentQuoteStatus> = emptyMap(),
)

/**
 * Something the daily update needs the user to see: it stopped ([error]), or the services refused some instruments
 * ([instruments], by name, with the error each got).
 */
data class QuoteSyncNotice(val id: String, val error: QuoteSyncError?, val instruments: Map<String, QuoteSyncError>)

/**
 * Weekdays an instrument set to update daily may have no close for, because the app was not opened on them. Some
 * may be market holidays. [eodhdSymbol] is set when the instrument has an EODHD code to fill them from.
 */
data class QuoteGap(val ids: List<Long>, val instrumentId: Long, val instrumentName: String, val days: List<Long>,
    val eodhdSymbol: String?)

/** What an EODHD fetch stored: [stored] closes from [firstDay] to [lastDay]; [truncated] when EODHD left days out. */
data class QuoteFetchResult(val stored: Int, val firstDay: Long?, val lastDay: Long?, val truncated: Boolean)

/**
 * Price data for the real data: the two keys, the daily Finnhub update and the EODHD actions. Every EODHD call but
 * [account] counts against the user's daily calls, so the screens confirm each one first, showing what [account]
 * says is left. Actions throw [QuoteSyncException]; none of them is available in the demo.
 */
interface QuoteSync {
    fun observeStatus(): Flow<QuoteSyncStatus>
    /** The latest notice not yet consumed. Actions the user starts report by throwing instead. */
    fun observeNotice(): Flow<QuoteSyncNotice?>
    suspend fun consumeNotice(id: String)
    /** Pending gaps, one entry per instrument. */
    fun observeGaps(): Flow<List<QuoteGap>>

    /** Saves [key] for [provider] as unchecked; a blank key or one with spaces is refused. */
    suspend fun saveKey(provider: QuoteProviderId, key: String)
    suspend fun clearKey(provider: QuoteProviderId)
    /**
     * Checks the saved key with one free request: EODHD's account, Finnhub's quote for SPY. Returns the EODHD account,
     * null for Finnhub.
     */
    suspend fun verifyKey(provider: QuoteProviderId): QuoteAccount?
    suspend fun setAutoEnabled(on: Boolean)
    suspend fun dismissNotice()
    /** Runs the daily update now, even when today's has run. */
    suspend fun refreshNow()

    /** EODHD's account and today's calls left. Free. */
    suspend fun account(): QuoteAccount
    /** US listings at Finnhub. Free. */
    suspend fun searchFinnhub(query: String): List<QuoteSearchResult>
    /** Every market at EODHD. One call. */
    suspend fun searchEodhd(query: String): List<QuoteSearchResult>
    /** Finnhub's latest price for [symbol], for the confirmation before linking. Free. */
    suspend fun finnhubQuote(symbol: String): FinnhubQuote

    /**
     * All the history EODHD gives for the instrument's code, replacing the prices typed or set from trades from its
     * first day on. One call.
     */
    suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult
    /** EODHD's closes after the latest one stored, replacing typed prices from the first new day on. One call. */
    suspend fun updateFromEodhd(instrumentId: Long): QuoteFetchResult
    /** Fills the gaps [ids] from EODHD, one call per instrument; the days EODHD has no close for were holidays. */
    suspend fun fillGaps(ids: List<Long>): QuoteFetchResult
    suspend fun ignoreGaps(ids: List<Long>)
}

/** The demo and tests: nothing saved, nothing fetched. */
object UnavailableQuoteSync : QuoteSync {
    override fun observeStatus(): Flow<QuoteSyncStatus> = flowOf(QuoteSyncStatus())
    override fun observeNotice(): Flow<QuoteSyncNotice?> = flowOf(null)
    override suspend fun consumeNotice(id: String) = Unit
    override fun observeGaps(): Flow<List<QuoteGap>> = flowOf(emptyList())
    override suspend fun saveKey(provider: QuoteProviderId, key: String) = unavailable()
    override suspend fun clearKey(provider: QuoteProviderId) = Unit
    override suspend fun verifyKey(provider: QuoteProviderId): QuoteAccount? = unavailable()
    override suspend fun setAutoEnabled(on: Boolean) = Unit
    override suspend fun dismissNotice() = Unit
    override suspend fun refreshNow() = Unit
    override suspend fun account(): QuoteAccount = unavailable()
    override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> = unavailable()
    override suspend fun searchEodhd(query: String): List<QuoteSearchResult> = unavailable()
    override suspend fun finnhubQuote(symbol: String): FinnhubQuote = unavailable()
    override suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult = unavailable()
    override suspend fun updateFromEodhd(instrumentId: Long): QuoteFetchResult = unavailable()
    override suspend fun fillGaps(ids: List<Long>): QuoteFetchResult = unavailable()
    override suspend fun ignoreGaps(ids: List<Long>) = Unit

    private fun unavailable(): Nothing = throw QuoteSyncException(QuoteSyncError.NO_KEY)
}
