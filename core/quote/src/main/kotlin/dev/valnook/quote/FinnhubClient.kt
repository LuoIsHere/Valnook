package dev.valnook.quote

import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSearchResult
import io.ktor.client.request.header
import io.ktor.http.URLProtocol
import io.ktor.http.appendPathSegments
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray

/**
 * Finnhub's quote and symbol search, used for US stocks and funds only. The free plan has no daily limit but allows
 * 60 calls a minute; this client keeps to [PER_MINUTE] across all its callers, of which the daily update may use only
 * [BACKGROUND_PER_MINUTE], so a long list of instruments never holds up a search. When Finnhub still answers 429, it
 * waits until the time its `X-Ratelimit-Reset` names (at most [MAX_WAIT_MS]) and tries once more. The key goes in the
 * `X-Finnhub-Token` header.
 *
 * [nowMs] is the device's clock, [elapsedMs] one that setting the time never moves, and [sleep] the wait; tests
 * replace them.
 */
class FinnhubClient(
    private val http: QuoteHttp,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val elapsedMs: () -> Long = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val gate = Mutex()
    private val sent = ArrayDeque<Long>()

    /**
     * The latest price of [symbol] ("SPY") and its time, after the close that is the day's close, and the close of the
     * trading day before. Finnhub answers an unknown code with 200 and zeros, which is reported as
     * [QuoteError.NOT_FOUND]. An empty [key] is sent as none, which Finnhub answers with [QuoteError.KEY_INVALID].
     * [background] is set by the daily update.
     */
    suspend fun quote(key: String, symbol: String, background: Boolean = false): FinnhubQuote {
        val text = symbol.trim()
        require(QuoteRules.isSymbol(text))
        val answer = fetch(key, "quote", listOf("symbol" to text), background)
        val row = QuoteJson.obj(QuoteJson.parse(answer.body))
        val price = QuoteJson.number(row, "c")?.let(::priceE5) ?: QuoteJson.fail()
        val time = QuoteJson.long(row, "t") ?: QuoteJson.fail()
        if (price == 0L || time == 0L) throw QuoteException(QuoteError.NOT_FOUND)
        if (time < 0) QuoteJson.fail()
        return FinnhubQuote(price, time, QuoteJson.number(row, "pc")?.let(::priceE5)?.takeIf { it > 0 }, answer.servedAtMs)
    }

    /**
     * US listings matching [query]. Codes with an exchange suffix ("AAPL.MX") are dropped; a class share's single
     * letter after the dot ("BRK.B") is not a suffix and stays.
     */
    suspend fun search(key: String, query: String): List<QuoteSearchResult> {
        val text = query.trim()
        require(text.isNotEmpty() && text.length <= MAX_QUERY)
        val body = QuoteJson.obj(QuoteJson.parse(fetch(key, "search", listOf("q" to text, "exchange" to "US")).body))
        val rows = body["result"] as? JsonArray ?: QuoteJson.fail()
        return rows.take(MAX_RESULTS).mapNotNull { element ->
            val row = QuoteJson.obj(element)
            val symbol = QuoteJson.text(row, "symbol")?.trim()?.takeIf { US_SYMBOL.matches(it) } ?: return@mapNotNull null
            QuoteSearchResult(
                provider = QuoteProviderId.FINNHUB,
                symbol = symbol,
                code = QuoteJson.text(row, "displaySymbol")?.trim()?.takeIf { it.isNotEmpty() } ?: symbol,
                name = QuoteJson.text(row, "description").orEmpty(),
                type = QuoteJson.text(row, "type").orEmpty(),
                exchange = US,
                currency = QuoteRules.FINNHUB_CURRENCY,
            )
        }
    }

    private suspend fun fetch(key: String, endpoint: String, query: List<Pair<String, String>>,
        background: Boolean = false): QuoteResponse {
        repeat(2) { attempt ->
            awaitSlot(if (background) BACKGROUND_PER_MINUTE else PER_MINUTE)
            val response = http.get(MAX_BYTES) {
                url {
                    protocol = URLProtocol.HTTPS
                    host = HOST
                    appendPathSegments("api", "v1", endpoint)
                    query.forEach { (name, value) -> parameters.append(name, value) }
                }
                if (key.isNotBlank()) header(TOKEN_HEADER, key.trim())
            }
            val status = response.status
            when {
                status in 200..299 -> return response
                status == 429 && attempt == 0 ->
                    sleep(waitAfterLimit(response.headers[QuoteHttp.RATE_RESET], response.servedAtMs ?: nowMs()))
                else -> throw QuoteException(statusError(status), status)
            }
        }
        throw QuoteException(QuoteError.RATE_LIMITED, 429)
    }

    /**
     * Waits until fewer than [limit] calls went out in the last minute, then counts this one. Nothing is held while
     * waiting, so a caller with a higher limit goes first.
     */
    private suspend fun awaitSlot(limit: Int) {
        while (true) {
            val wait = gate.withLock {
                val now = elapsedMs()
                while (sent.isNotEmpty() && now - sent.first() >= MINUTE_MS) sent.removeFirst()
                if (sent.size < limit) {
                    sent.addLast(now)
                    return
                }
                // Enough of the oldest calls have to be a minute old to leave fewer than the limit.
                sent[sent.size - limit] + MINUTE_MS - now
            }
            sleep(wait)
        }
    }

    /**
     * From [now] until the reset time Finnhub gave, in epoch seconds; a missing or odd value waits one second. [now] is
     * Finnhub's own time when it named it, like the reset.
     */
    private fun waitAfterLimit(reset: String?, now: Long): Long {
        val untilMs = reset?.trim()?.toLongOrNull()?.times(1000) ?: return DEFAULT_WAIT_MS
        return (untilMs - now).coerceIn(DEFAULT_WAIT_MS, MAX_WAIT_MS)
    }

    override fun toString() = "FinnhubClient"

    companion object {
        /** Calls per minute this client allows itself, under Finnhub's 60 for the free plan. */
        const val PER_MINUTE = 55
        /** How many of them the daily update may use, leaving some for what the user does meanwhile. */
        const val BACKGROUND_PER_MINUTE = 45
        const val MAX_WAIT_MS = 60_000L
        private const val DEFAULT_WAIT_MS = 1_000L
        private const val MINUTE_MS = 60_000L
        private const val HOST = "finnhub.io"
        private const val TOKEN_HEADER = "X-Finnhub-Token"
        private const val US = "US"
        private const val MAX_QUERY = 64
        private const val MAX_RESULTS = 50
        private const val MAX_BYTES = 1024 * 1024
        // A bare code or one with a share class letter ("SPY", "BRK.B"); not "AAPL.MX". Searches ask for US listings
        // only, so a one-letter suffix is a share class, not an exchange.
        private val US_SYMBOL = Regex("""[A-Z0-9]{1,10}(?:\.[A-Z])?""")
    }
}
