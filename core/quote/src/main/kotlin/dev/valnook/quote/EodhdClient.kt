package dev.valnook.quote

import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuoteSearchResult
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.quote.QuotedSeries
import io.ktor.http.URLProtocol
import io.ktor.http.appendPathSegments
import kotlinx.serialization.json.JsonArray

/**
 * EODHD's end-of-day API. Every call but [user] costs one of the account's daily calls, so the app makes them only
 * when the user asks and has confirmed. The key goes in the `api_token` query parameter, the only way EODHD takes it;
 * that is why no request, address or response of this class is ever logged or put into an exception.
 */
class EodhdClient(private val http: QuoteHttp) {
    /** The account and today's use. Free: EODHD does not count this call. */
    suspend fun user(key: String): QuoteAccount {
        val row = QuoteJson.obj(QuoteJson.parse(fetch(key, listOf("api", "user"))))
        val plan = QuoteJson.text(row, "subscriptionType") ?: QuoteJson.fail()
        return QuoteAccount(
            paid = !plan.equals(FREE_PLAN, ignoreCase = true),
            usedToday = QuoteJson.int(row, "apiRequests") ?: 0,
            dailyLimit = QuoteJson.int(row, "dailyRateLimit") ?: QuoteJson.fail(),
            extraLeft = QuoteJson.int(row, "extraLimit") ?: 0,
        )
    }

    /** Listings matching [query] in every market EODHD covers. One call. */
    suspend fun search(key: String, query: String): List<QuoteSearchResult> {
        val text = query.trim()
        require(text.isNotEmpty() && text.length <= MAX_QUERY)
        val rows = QuoteJson.parse(fetch(key, listOf("api", "search", text))) as? JsonArray ?: QuoteJson.fail()
        return rows.take(MAX_RESULTS).mapNotNull { element ->
            val row = QuoteJson.obj(element)
            val code = QuoteJson.text(row, "Code")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val exchange = QuoteJson.text(row, "Exchange")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val close = QuoteJson.number(row, "previousClose")?.let { priceE5(it, round = true) }?.takeIf { it > 0 }
            val closeDay = QuoteJson.text(row, "previousCloseDate")?.let(QuoteRules::parseIsoDate)
            QuoteSearchResult(
                provider = QuoteProviderId.EODHD,
                symbol = "$code.$exchange",
                code = code,
                name = QuoteJson.text(row, "Name").orEmpty(),
                type = QuoteJson.text(row, "Type").orEmpty(),
                exchange = exchange,
                currency = QuoteJson.text(row, "Currency")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
                previousClose = if (close != null && closeDay != null) QuotedClose(closeDay, close) else null,
            )
        }
    }

    /**
     * The daily closes of [symbol] ("SPY.US") from [fromDay] to [toDay], both optional, in day order. One call.
     * Only `close` is read, never the adjusted close: the app records what the market printed that day. Days with no
     * close are left out. A free account gets one year; EODHD then says so in a `warning`, either as a row of its own
     * or on the last row, and the series is marked truncated.
     */
    suspend fun eod(key: String, symbol: String, fromDay: Long? = null, toDay: Long? = null): QuotedSeries {
        require(symbol.isNotBlank() && symbol.length <= MAX_SYMBOL)
        require(fromDay == null || toDay == null || fromDay <= toDay)
        val extra = buildList {
            add("period" to "d")
            add("order" to "a")
            fromDay?.let { add("from" to QuoteRules.isoDate(it)) }
            toDay?.let { add("to" to QuoteRules.isoDate(it)) }
        }
        val rows = QuoteJson.parse(fetch(key, listOf("api", "eod", symbol.trim()), extra, MAX_SERIES_BYTES))
            as? JsonArray ?: QuoteJson.fail()
        var truncated = false
        val closes = mutableListOf<QuotedClose>()
        for (element in rows) {
            val row = QuoteJson.obj(element)
            if (row.containsKey("warning")) truncated = true
            val date = QuoteJson.text(row, "date")
            val close = QuoteJson.number(row, "close")
            if (date == null && close == null) continue
            val day = QuoteRules.parseIsoDate(date ?: QuoteJson.fail()) ?: QuoteJson.fail()
            val price = priceE5(close ?: continue, round = false)
            if (price == 0L) continue
            if (closes.isNotEmpty() && closes.last().epochDay >= day) QuoteJson.fail()
            closes += QuotedClose(day, price)
        }
        return QuotedSeries(closes, truncated)
    }

    private suspend fun fetch(key: String, path: List<String>, extra: List<Pair<String, String>> = emptyList(),
        maxBytes: Int = MAX_BYTES): ByteArray {
        require(key.isNotBlank())
        val response = http.get(maxBytes) {
            url {
                protocol = URLProtocol.HTTPS
                host = HOST
                // Each part is one segment: a "/" typed into a search is encoded, not a new path level.
                appendPathSegments(path, encodeSlash = true)
                parameters.append("api_token", key.trim())
                parameters.append("fmt", "json")
                extra.forEach { (name, value) -> parameters.append(name, value) }
            }
        }
        return when (val status = response.status) {
            in 200..299 -> response.body
            402 -> throw QuoteException(QuoteError.QUOTA_EXCEEDED, status)
            404 -> throw QuoteException(QuoteError.NOT_FOUND, status)
            else -> throw QuoteException(statusError(status), status)
        }
    }

    override fun toString() = "EodhdClient"

    private companion object {
        const val HOST = "eodhd.com"
        const val FREE_PLAN = "free"
        const val MAX_QUERY = 64
        const val MAX_SYMBOL = 100
        const val MAX_RESULTS = 50
        const val MAX_BYTES = 1024 * 1024
        // Thirty years of daily rows is about 3 MB.
        const val MAX_SERIES_BYTES = 16 * 1024 * 1024
    }
}
