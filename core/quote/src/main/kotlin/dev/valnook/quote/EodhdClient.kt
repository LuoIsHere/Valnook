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
import kotlinx.serialization.json.JsonObject

/**
 * EODHD's end-of-day API. Every call but [user] costs one of the account's daily calls, so the app makes them only
 * when the user asks and has confirmed. The key goes in the `api_token` query parameter, the only way EODHD takes it;
 * that is why no request, address or response of this class is ever logged or put into an exception.
 *
 * [nowMs] is the clock for answers that name no time of their own, replaced in tests.
 */
class EodhdClient(private val http: QuoteHttp, private val nowMs: () -> Long = System::currentTimeMillis) {
    /**
     * The account and today's use. Free: EODHD does not count this call. The count EODHD sends is of the day it names,
     * which stays the last day with a call until the next one is made, so an earlier day's count means none today.
     * An empty [key] is sent as none, which EODHD answers with [QuoteError.KEY_INVALID].
     */
    suspend fun user(key: String): QuoteAccount {
        val answer = fetch(key, listOf("api", "user"))
        val row = QuoteJson.obj(QuoteJson.parse(answer.body))
        val plan = QuoteJson.text(row, "subscriptionType") ?: QuoteJson.fail()
        val countedDay = QuoteJson.text(row, "apiRequestsDate")?.let(QuoteRules::parseIsoDate)
        val today = countedDay == null || countedDay >= QuoteRules.utcDay(answer.servedAtMs ?: nowMs())
        return QuoteAccount(
            paid = !plan.equals(FREE_PLAN, ignoreCase = true),
            usedToday = if (today) QuoteJson.int(row, "apiRequests") ?: 0 else 0,
            dailyLimit = QuoteJson.int(row, "dailyRateLimit") ?: QuoteJson.fail(),
            extraLeft = QuoteJson.int(row, "extraLimit") ?: 0,
        )
    }

    /**
     * Listings matching [query] in every market EODHD covers. One call; none for a query of dots only, which names
     * nothing and, as a part of the address, would ask for another page.
     */
    suspend fun search(key: String, query: String): List<QuoteSearchResult> {
        val text = query.trim()
        require(text.isNotEmpty() && text.length <= MAX_QUERY)
        if (text.all { it == '.' }) return emptyList()
        val rows = QuoteJson.parse(fetch(key, listOf("api", "search", text)).body) as? JsonArray ?: QuoteJson.fail()
        return rows.take(MAX_RESULTS).mapNotNull { element ->
            val row = QuoteJson.obj(element)
            val code = QuoteJson.text(row, "Code")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val exchange = QuoteJson.text(row, "Exchange")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val symbol = "$code.$exchange".takeIf(QuoteRules::isSymbol) ?: return@mapNotNull null
            // Shown beside the match only, so one that cannot be read leaves the match without it.
            val close = readable { QuoteJson.number(row, "previousClose")?.let(::priceE5) }?.takeIf { it > 0 }
            val closeDay = QuoteJson.text(row, "previousCloseDate")?.let(QuoteRules::parseIsoDate)
            QuoteSearchResult(
                provider = QuoteProviderId.EODHD,
                symbol = symbol,
                code = code,
                name = QuoteJson.text(row, "Name").orEmpty(),
                type = QuoteJson.text(row, "Type").orEmpty(),
                exchange = exchange,
                currency = QuoteJson.text(row, "Currency")?.trim()?.uppercase()?.takeIf(QuoteRules::isCurrency),
                previousClose = if (close != null && closeDay != null) QuotedClose(closeDay, close) else null,
            )
        }
    }

    /**
     * The daily closes of [symbol] ("SPY.US") from [fromDay] to [toDay], both optional, in day order. One call.
     * Only `close` is read, never the adjusted close: the app records what the market printed that day. Days with no
     * close are left out, and so is a row that cannot be read, as the call has been spent on the rest; an answer with
     * no readable row at all is [QuoteError.PARSE]. A free account gets one year; EODHD then says so in a `warning`,
     * either as a row of its own or on the last row, and the series is marked truncated.
     */
    suspend fun eod(key: String, symbol: String, fromDay: Long? = null, toDay: Long? = null): QuotedSeries {
        require(QuoteRules.isSymbol(symbol))
        require(fromDay == null || toDay == null || fromDay <= toDay)
        val extra = buildList {
            add("period" to "d")
            add("order" to "a")
            fromDay?.let { add("from" to QuoteRules.isoDate(it)) }
            toDay?.let { add("to" to QuoteRules.isoDate(it)) }
        }
        val answer = fetch(key, listOf("api", "eod", symbol), extra, MAX_SERIES_BYTES)
        val closes = mutableMapOf<Long, Long>()
        var truncated = false
        var unreadable = false
        for (element in QuoteJson.elements(answer.body)) {
            val row = element as? JsonObject
            if (row == null) {
                unreadable = true
                continue
            }
            if (row.containsKey("warning")) truncated = true
            if (row["date"] == null && row["close"] == null) continue
            val day = readable { QuoteJson.text(row, "date")?.let(QuoteRules::parseIsoDate) }
            val price = readable { QuoteJson.number(row, "close")?.let(::priceE5) ?: 0 }
            if (day == null || price == null) unreadable = true else if (price > 0) closes[day] = price
        }
        if (closes.isEmpty() && unreadable) QuoteJson.fail()
        return QuotedSeries(closes.entries.sortedBy { it.key }.map { QuotedClose(it.key, it.value) }, truncated,
            answer.servedAtMs)
    }

    /** What [block] reads, or null where the answer has something else in its place. */
    private inline fun <T> readable(block: () -> T): T? = try {
        block()
    } catch (_: QuoteException) {
        null
    }

    private suspend fun fetch(key: String, path: List<String>, extra: List<Pair<String, String>> = emptyList(),
        maxBytes: Int = MAX_BYTES): QuoteResponse {
        val response = http.get(maxBytes) {
            url {
                protocol = URLProtocol.HTTPS
                host = HOST
                // Each part is one segment: a "/" typed into a search is encoded, not a new path level.
                appendPathSegments(path, encodeSlash = true)
                if (key.isNotBlank()) parameters.append("api_token", key.trim())
                parameters.append("fmt", "json")
                extra.forEach { (name, value) -> parameters.append(name, value) }
            }
        }
        return when (val status = response.status) {
            in 200..299 -> response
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
        const val MAX_RESULTS = 50
        const val MAX_BYTES = 1024 * 1024
        // About 130 bytes a row: the longest histories, from 1962 on, come to some 2 MB.
        const val MAX_SERIES_BYTES = 8 * 1024 * 1024
    }
}
