package dev.valnook.quote

import dev.valnook.domain.quote.FinnhubQuote
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FinnhubClientTest {
    private val requests = mutableListOf<HttpRequestData>()
    /** The device's clock, and the one that only counts on. */
    private var now = 1_765_500_000_000L
    private var elapsed = 0L
    private val waits = mutableListOf<Long>()

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) = FinnhubClient(
        QuoteHttp(MockEngine { request -> requests += request; handler(request) }),
        nowMs = { now },
        elapsedMs = { elapsed },
        sleep = { waits += it; now += it; elapsed += it },
    )

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK,
        reset: String? = null) = respond(body, status, if (reset == null) {
        headersOf(HttpHeaders.ContentType, "application/json")
    } else {
        headersOf(HttpHeaders.ContentType to listOf("application/json"), QuoteHttp.RATE_RESET to listOf(reset))
    })

    private suspend fun failure(block: suspend () -> Unit): QuoteException {
        try {
            block()
        } catch (error: QuoteException) {
            return error
        }
        fail("expected a QuoteException")
        error("unreachable")
    }

    @Test
    fun a_quote_sends_the_key_in_the_header_and_rounds_float_noise_to_five_places() = runTest {
        val client = client { json("""{"c":648.4300048828125,"d":1,"dp":0.1,"h":650,"l":640,"o":641,"pc":647.1,"t":1765486800}""") }
        assertEquals(FinnhubQuote(64_843_000, 1_765_486_800, 64_710_000), client.quote(KEY, " SPY "))
        val request = requests.single()
        assertEquals(KEY, request.headers["X-Finnhub-Token"])
        assertEquals("https", request.url.protocol.name)
        assertEquals("finnhub.io", request.url.host)
        assertEquals("/api/v1/quote", request.url.encodedPath)
        assertEquals("SPY", request.url.parameters["symbol"])
        assertFalse(request.url.toString().contains(KEY))
        // A new listing has no close before its first day.
        assertEquals(FinnhubQuote(1_000_001, 1), client { json("""{"c":10.000005,"pc":0,"t":1}""") }.quote(KEY, "SPY"))
    }

    @Test
    fun an_unknown_code_answers_zeros_and_is_reported_as_not_found() = runTest {
        for (body in listOf("""{"c":0,"d":null,"dp":null,"h":0,"l":0,"o":0,"pc":0,"t":0}""", """{"c":12.5,"t":0}""")) {
            assertEquals(QuoteError.NOT_FOUND, failure { client { json(body) }.quote(KEY, "NOPE") }.error)
        }
        assertEquals(QuoteError.PARSE, failure { client { json("""{"c":"12.5","t":1}""") }.quote(KEY, "SPY") }.error)
        assertEquals(QuoteError.PARSE, failure { client { json("""{"t":1}""") }.quote(KEY, "SPY") }.error)
    }

    @Test
    fun statuses_map_to_errors_without_naming_the_key() = runTest {
        for ((status, error) in mapOf(401 to QuoteError.KEY_INVALID, 403 to QuoteError.NOT_COVERED,
            400 to QuoteError.CLIENT, 502 to QuoteError.SERVER)) {
            val thrown = failure { client { json("{}", HttpStatusCode.fromValue(status)) }.quote(KEY, "VFIAX") }
            assertEquals("$status", error, thrown.error)
            assertFalse(thrown.toString().contains(KEY))
            assertFalse(thrown.stackTraceToString().contains("finnhub.io"))
        }
    }

    @Test
    fun a_key_that_breaks_the_header_fails_without_being_named() = runTest {
        val broken = "synthetic\u0007key"
        val thrown = failure { client { json("{}") }.quote(broken, "SPY") }
        assertEquals(QuoteError.NETWORK, thrown.error)
        assertFalse(thrown.stackTraceToString().contains("synthetic"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun a_429_waits_until_the_reset_time_and_tries_once_more() = runTest {
        var calls = 0
        val resetAt = (now / 1000 + 7).toString()
        val client = client {
            if (calls++ == 0) json("{}", HttpStatusCode.TooManyRequests, resetAt) else json("""{"c":1,"t":1}""")
        }
        assertEquals(100_000L, client.quote(KEY, "SPY").priceE5)
        assertEquals(2, calls)
        assertEquals(listOf(7_000L), waits)

        waits.clear()
        val far = (now / 1000 + 3600).toString()
        val stuck = client { json("{}", HttpStatusCode.TooManyRequests, far) }
        val thrown = failure { stuck.quote(KEY, "SPY") }
        assertEquals(QuoteError.RATE_LIMITED, thrown.error)
        assertEquals(listOf(FinnhubClient.MAX_WAIT_MS), waits)
    }

    @Test
    fun the_answers_own_time_is_kept_and_counts_for_the_wait() = runTest {
        // The device is an hour ahead of Finnhub.
        val served = 1_765_496_400_000L
        val date = "Thu, 11 Dec 2025 23:40:00 GMT"
        var calls = 0
        val client = client {
            respond("""{"c":1,"t":1}""", if (calls++ == 0) HttpStatusCode.TooManyRequests else HttpStatusCode.OK,
                headersOf(HttpHeaders.Date to listOf(date), QuoteHttp.RATE_RESET to listOf((served / 1000 + 7).toString())))
        }
        assertEquals(served, client.quote(KEY, "SPY").servedAtMs)
        assertEquals(listOf(7_000L), waits)
    }

    @Test
    fun calls_are_held_to_the_per_minute_limit() = runTest {
        val client = client { json("""{"c":1,"t":1}""") }
        val start = now
        repeat(FinnhubClient.PER_MINUTE) { client.quote(KEY, "SPY") }
        assertTrue(waits.isEmpty())
        client.quote(KEY, "VOO")
        assertEquals(listOf(60_000L), waits)
        assertEquals(start + 60_000, now)
        assertEquals(FinnhubClient.PER_MINUTE + 1, requests.size)
    }

    @Test
    fun the_daily_update_leaves_calls_for_what_the_user_does() = runTest {
        val client = client { json("""{"c":1,"t":1,"result":[]}""") }
        repeat(FinnhubClient.BACKGROUND_PER_MINUTE) { client.quote(KEY, "SPY", background = true) }
        assertTrue(waits.isEmpty())
        // A search goes out at once although the update has used up its share.
        client.search(KEY, "spy")
        assertTrue(waits.isEmpty())
        elapsed += 20_000
        client.quote(KEY, "VOO", background = true)
        assertEquals(listOf(40_000L), waits)
    }

    @Test
    fun a_clock_set_back_does_not_hold_calls_up() = runTest {
        val client = client { json("""{"c":1,"t":1}""") }
        repeat(FinnhubClient.PER_MINUTE) { client.quote(KEY, "SPY") }
        now -= 3_600_000
        client.quote(KEY, "VOO")
        assertEquals(listOf(60_000L), waits)
    }

    @Test
    fun a_search_keeps_us_codes_and_share_classes_but_not_other_listings() = runTest {
        val client = client {
            json("""{"count":4,"result":[
                {"description":"SPDR S&P 500 ETF","displaySymbol":"SPY","symbol":"SPY","type":"ETP"},
                {"description":"BERKSHIRE HATHAWAY-CL B","displaySymbol":"BRK.B","symbol":"BRK.B","type":"Common Stock"},
                {"description":"APPLE INC","displaySymbol":"AAPL.MX","symbol":"AAPL.MX","type":"Common Stock"},
                {"description":"lower","displaySymbol":"spy","symbol":"spy","type":"ETP"}]}""")
        }
        val results = client.search(KEY, "spy")
        assertEquals(listOf("SPY", "BRK.B"), results.map { it.symbol })
        assertTrue(results.all { it.currency == "USD" && it.exchange == "US" })
        val url = requests.single().url
        assertEquals("/api/v1/search", url.encodedPath)
        assertEquals("US", url.parameters["exchange"])
        assertEquals("spy", url.parameters["q"])
    }

    private companion object {
        // Made up; shaped like a key so a leak would show.
        const val KEY = "synthetic0finnhub0key0abc"
    }
}
