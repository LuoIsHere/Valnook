package dev.valnook.domain.quote

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Why a price data action or the daily update stopped; stored by name. */
enum class QuoteSyncError {
    /** No key saved for the service the action needs. */
    NO_KEY,
    KEY_INVALID,
    /** EODHD's calls for today are used up; they start again at 00:00 UTC. */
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
    /** The service prices the code in another currency than the instrument's, so its closes are not stored. */
    CURRENCY,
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
    /**
     * The switch for the daily Finnhub update. Off, no instrument updates daily and every price can be typed by hand;
     * those in [daily] keep their setting and start again once it is on.
     */
    val autoEnabled: Boolean = false,
    /** "Don't show again" for the note on what the daily update sends. */
    val noticeDismissed: Boolean = false,
    val running: Boolean = false,
    /** The latest trading day the daily update is done with: every close stored, or refused by the service. */
    val lastCheckedDay: Long? = null,
    val lastRunAtMs: Long? = null,
    /** Why the last daily update stopped; null after one that finished. */
    val lastError: QuoteSyncError? = null,
    val instruments: Map<Long, InstrumentQuoteStatus> = emptyMap(),
    /** The instruments set to update daily, whether or not the switch and the key let them. */
    val daily: Set<Long> = emptySet(),
    /** The instruments whose history is being fetched from EODHD now, also when the page that asked is gone. */
    val fetching: Set<Long> = emptySet(),
)

/**
 * Something the daily update needs the user to see: it stopped ([error]), or the services refused some instruments
 * ([instruments], by name, with the error each got).
 */
data class QuoteSyncNotice(val id: String, val error: QuoteSyncError?, val instruments: Map<String, QuoteSyncError>)

/**
 * US trading days an instrument set to update daily has no close for, because the app was not opened on them.
 * [eodhdSymbol] is set when the instrument has an EODHD code to fill them from.
 */
data class QuoteGap(val ids: List<Long>, val instrumentId: Long, val instrumentName: String, val days: List<Long>,
    val eodhdSymbol: String?)

/** What an EODHD fetch stored: [stored] closes from [firstDay] to [lastDay]; [truncated] when EODHD left days out. */
data class QuoteFetchResult(val stored: Int, val firstDay: Long?, val lastDay: Long?, val truncated: Boolean)

/**
 * What filling gaps came to: [filled] instruments were asked about and [left] were not, because of [error]. [result]
 * adds up what the first ones got.
 */
data class QuoteGapFill(val filled: Int, val left: Int, val result: QuoteFetchResult, val error: QuoteSyncError? = null)

/**
 * A key that was saved. [unchecked] is why the service could not be asked about it, in which case it waits unchecked;
 * null once the service took it, with EODHD's [account].
 */
data class QuoteKeySave(val unchecked: QuoteSyncError? = null, val account: QuoteAccount? = null)

/**
 * A service that answered a connection check after [millis]. [keyAccepted] tells whether it took the saved key, null
 * when none is saved; [account] is EODHD's, once it took one.
 */
data class QuoteConnection(val millis: Long, val keyAccepted: Boolean? = null, val account: QuoteAccount? = null)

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

    /**
     * Asks [provider] whether it takes [key], with one free request, and saves it then. A refused key, or one no
     * service could have given, throws [QuoteSyncError.KEY_INVALID] and changes nothing. When the service cannot be
     * asked, a first key is saved unchecked, but one already saved stays and the reason is thrown: a key that may be
     * wrong never takes the place of one that works.
     */
    suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave
    /** Removes [provider]'s key; without Finnhub's the daily update is turned off too, as it could only fail. */
    suspend fun clearKey(provider: QuoteProviderId)
    /**
     * One free request to [provider], with the saved key or with none: any answer about the key shows the service can
     * be reached. The result is not stored, only whether the key was taken. Throws when no such answer came.
     */
    suspend fun checkConnection(provider: QuoteProviderId): QuoteConnection
    suspend fun setAutoEnabled(on: Boolean)
    suspend fun dismissNotice()
    /** Runs the daily update now, even when today's has run. */
    suspend fun refreshNow()
    /**
     * The first update of an instrument just set to update daily. Returns why it has no close yet; null when it does,
     * or when the switch for all daily updates is off and nothing is asked.
     */
    suspend fun startDaily(instrumentId: Long): QuoteSyncError?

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
     * first day on. One call, which is stored even when the caller is cancelled meanwhile.
     */
    suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult
    /**
     * Fills the gaps [ids] from EODHD, one call per instrument. Days EODHD has no close for are settled too, unless
     * the answer stopped before them: those stay missing. Throws when nothing could be filled.
     */
    suspend fun fillGaps(ids: List<Long>): QuoteGapFill
    suspend fun ignoreGaps(ids: List<Long>)
}

/** The demo and tests: nothing saved, nothing fetched. */
object UnavailableQuoteSync : QuoteSync {
    override fun observeStatus(): Flow<QuoteSyncStatus> = flowOf(QuoteSyncStatus())
    override fun observeNotice(): Flow<QuoteSyncNotice?> = flowOf(null)
    override suspend fun consumeNotice(id: String) = Unit
    override fun observeGaps(): Flow<List<QuoteGap>> = flowOf(emptyList())
    override suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave = unavailable()
    override suspend fun clearKey(provider: QuoteProviderId) = Unit
    override suspend fun checkConnection(provider: QuoteProviderId): QuoteConnection = unavailable()
    override suspend fun setAutoEnabled(on: Boolean) = Unit
    override suspend fun dismissNotice() = Unit
    override suspend fun refreshNow() = Unit
    override suspend fun startDaily(instrumentId: Long): QuoteSyncError? = null
    override suspend fun account(): QuoteAccount = unavailable()
    override suspend fun searchFinnhub(query: String): List<QuoteSearchResult> = unavailable()
    override suspend fun searchEodhd(query: String): List<QuoteSearchResult> = unavailable()
    override suspend fun finnhubQuote(symbol: String): FinnhubQuote = unavailable()
    override suspend fun fetchHistory(instrumentId: Long): QuoteFetchResult = unavailable()
    override suspend fun fillGaps(ids: List<Long>): QuoteGapFill = unavailable()
    override suspend fun ignoreGaps(ids: List<Long>) = Unit

    private fun unavailable(): Nothing = throw QuoteSyncException(QuoteSyncError.NO_KEY)
}
