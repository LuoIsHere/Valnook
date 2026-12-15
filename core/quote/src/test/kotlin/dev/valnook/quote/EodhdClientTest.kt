package dev.valnook.quote

import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import dev.valnook.domain.quote.QuoteRules
import dev.valnook.domain.quote.QuotedClose
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EodhdClientTest {
    private val requests = mutableListOf<HttpRequestData>()
    /** 2026-12-15 11:55 UTC. */
    private val now = QuoteRules.parseIsoDate("2026-12-15")!! * QuoteRules.DAY_MS + 42_900_000

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        EodhdClient(QuoteHttp(MockEngine { request -> requests += request; handler(request) })) { now }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK, date: String? = null) =
        respond(body, status, headersOf(*listOfNotNull(HttpHeaders.ContentType to listOf("application/json"),
            date?.let { HttpHeaders.Date to listOf(it) }).toTypedArray()))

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
    fun the_account_is_read_from_the_user_endpoint_with_the_key_as_the_official_parameter() = runTest {
        val client = client {
            json("""{"name":"x","subscriptionType":"free","apiRequests":7,"dailyRateLimit":20,"extraLimit":480}""")
        }
        assertEquals(QuoteAccount(paid = false, usedToday = 7, dailyLimit = 20, extraLeft = 480), client.user(KEY))
        // Bonus calls are not today's: they do not come back at the reset.
        assertEquals(13, QuoteAccount(paid = false, usedToday = 7, dailyLimit = 20, extraLeft = 480).leftToday)
        assertEquals(0, QuoteAccount(paid = false, usedToday = 25, dailyLimit = 20, extraLeft = 475).leftToday)
        val url = requests.single().url
        assertEquals("https", url.protocol.name)
        assertEquals("eodhd.com", url.host)
        assertEquals("/api/user", url.encodedPath)
        assertEquals(KEY, url.parameters["api_token"])
        assertEquals("json", url.parameters["fmt"])
        val paid = client { json("""{"subscriptionType":"monthly","apiRequests":0,"dailyRateLimit":100000}""") }
        assertTrue(paid.user(KEY).paid)
    }

    @Test
    fun calls_counted_on_an_earlier_day_are_not_todays() = runTest {
        suspend fun used(date: String) = client {
            json("""{"subscriptionType":"free","apiRequests":4,"apiRequestsDate":$date,"dailyRateLimit":20,"extraLimit":494}""")
        }.user(KEY).usedToday
        assertEquals(4, used("\"2026-12-15\""))
        assertEquals(0, used("\"2026-12-14\""))
        // A device whose clock is behind, or a date that cannot be read, keeps the count.
        assertEquals(4, used("\"2026-12-16\""))
        assertEquals(4, used("null"))
        assertEquals(4, used("\"yesterday\""))
        // What day it is comes from the answer when it says so: here the device is a day behind.
        val ahead = client {
            json("""{"subscriptionType":"free","apiRequests":4,"apiRequestsDate":"2026-12-15","dailyRateLimit":20,"extraLimit":494}""",
                date = "Wed, 16 Dec 2026 01:00:00 GMT")
        }
        assertEquals(0, ahead.user(KEY).usedToday)
    }

    @Test
    fun a_search_reads_currency_and_last_close_and_encodes_the_query_as_one_segment() = runTest {
        val client = client {
            json("""[{"Code":"SPY","Exchange":"US","Name":"SPDR S&P 500","Type":"ETF","Country":"USA","Currency":"USD",
                "previousClose":648.43,"previousCloseDate":"2026-12-11"},
                {"Code":"600519","Exchange":"SHG","Name":"Moutai","Type":"Common Stock","Currency":"CNY"},
                {"Exchange":"US","Name":"no code"},
                {"Code":"ODD","Exchange":"US","Name":"Odd close","Currency":"USD","previousClose":"n/a",
                "previousCloseDate":"2026-12-11"}]""")
        }
        val results = client.search(KEY, " a/b ")
        // A close that cannot be read leaves its match without one, and the others as they are.
        assertEquals(listOf("SPY.US", "600519.SHG", "ODD.US"), results.map { it.symbol })
        assertNull(results[2].previousClose)
        assertEquals("USD", results[0].currency)
        assertEquals(QuotedClose(QuoteRules.parseIsoDate("2026-12-11")!!, 64_843_000), results[0].previousClose)
        assertNull(results[1].previousClose)
        assertEquals("/api/search/a%2Fb", requests.single().url.encodedPath)
        // Dots alone would climb to another page, so nothing is asked.
        assertTrue(client.search(KEY, " .. ").isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun matches_that_could_not_be_linked_are_left_out_and_an_odd_currency_is_unknown() = runTest {
        val results = client {
            json("""[{"Code":"A/B","Exchange":"US","Name":"slash","Currency":"USD"},
                {"Code":"VOD","Exchange":"LSE","Name":"pence","Currency":"GBX"},
                {"Code":"ODD","Exchange":"US","Name":"odd","Currency":"Unknown"}]""")
        }.search(KEY, "x")
        assertEquals(listOf("VOD.LSE" to "GBX", "ODD.US" to null), results.map { it.symbol to it.currency })
    }

    @Test
    fun closes_come_from_close_only_in_day_order_with_dates_written_out() = runTest {
        val client = client {
            json("""[{"date":"2026-12-10","open":1,"high":2,"low":0.5,"close":647.1,"adjusted_close":600.0,"volume":1},
                {"date":"2026-12-11","close":648.4321,"adjusted_close":601.0}]""")
        }
        val from = QuoteRules.parseIsoDate("2026-12-01")!!
        val to = QuoteRules.parseIsoDate("2026-12-12")!!
        val series = client.eod(KEY, "SPY.US", from, to)
        assertEquals(listOf(QuotedClose(from + 9, 64_710_000), QuotedClose(from + 10, 64_843_210)), series.closes)
        assertFalse(series.truncated)
        val url = requests.single().url
        assertEquals("/api/eod/SPY.US", url.encodedPath)
        assertEquals("2026-12-01", url.parameters["from"])
        assertEquals("2026-12-12", url.parameters["to"])
        assertEquals("a", url.parameters["order"])
    }

    @Test
    fun a_history_is_read_row_by_row_to_its_very_end() = runTest {
        suspend fun read(body: String) = client { json(body, date = "Tue, 15 Dec 2026 11:55:00 GMT") }.eod(KEY, "SPY.US")
        // Brackets, commas and quotes inside texts do not end a row, nor do other characters take it apart.
        val odd = read(""" [ {"note":"a ] , } \" \\","more":[1,[2]],"date":"2026-12-10","close":10} ,
            {"date":"2026-12-11","name":"\u4e0a\u6d77 \uff0c\u3011","close":11}
            ] """)
        assertEquals(listOf(1_000_000L, 1_100_000L), odd.closes.map { it.priceE5 })
        assertEquals(now, odd.servedAtMs)
        assertTrue(read("[]").closes.isEmpty())
        assertTrue(read("[ ]").closes.isEmpty())
        for (cut in listOf("", "[", """[{"date":"2026-12-10","close":10}""", """[{"date":"2026-12-10","close":10},""",
            """[{"date":"2026-12-10","close":10},]""", """[{"date":"2026-12-10","close":10}] x""",
            """[{"date":"2026-12-10","close":10},{"date":"2026-12-1""")) {
            assertEquals(cut, QuoteError.PARSE, failure { read(cut) }.error)
        }
    }

    @Test
    fun a_warning_row_is_skipped_and_a_warning_on_a_row_keeps_its_price_both_marking_the_series_truncated() = runTest {
        val alone = client {
            json("""[{"date":"2026-12-10","close":10},{"warning":"Data is limited by one year"}]""")
        }.eod(KEY, "SPY.US")
        assertEquals(1, alone.closes.size)
        assertTrue(alone.truncated)
        val attached = client {
            json("""[{"date":"2026-12-10","close":10},{"date":"2026-12-11","close":11,"warning":"limited"}]""")
        }.eod(KEY, "SPY.US")
        assertEquals(listOf(1_000_000L, 1_100_000L), attached.closes.map { it.priceE5 })
        assertTrue(attached.truncated)
    }

    @Test
    fun prices_are_rounded_to_five_places_and_those_too_small_to_keep_are_left_out() = runTest {
        val series = client {
            json("""[{"date":"2026-12-07","close":1.123456},{"date":"2026-12-08","close":1.234e-2},
                {"date":"2026-12-09","close":0.00001234},{"date":"2026-12-10","close":1e-9},
                {"date":"2026-12-11","close":1.5E3}]""")
        }.eod(KEY, "COIN.CC")
        val monday = QuoteRules.parseIsoDate("2026-12-07")!!
        assertEquals(listOf(QuotedClose(monday, 112_346), QuotedClose(monday + 1, 1_234), QuotedClose(monday + 2, 1),
            QuotedClose(monday + 4, 150_000_000)), series.closes)
    }

    @Test
    fun a_row_that_cannot_be_read_is_left_out_and_an_answer_of_nothing_else_is_a_parse_error() = runTest {
        val series = client {
            json("""[{"date":"2026-12-11","close":12},{"date":"2026-13-10","close":1},{"date":"2026-12-09","close":"1"},
                {"date":"2026-12-08","close":-1},{"close":4},7,{"date":"2026-12-10","close":11}]""")
        }.eod(KEY, "SPY.US")
        // In day order whatever order they came in.
        assertEquals(listOf(1_100_000L, 1_200_000L), series.closes.map { it.priceE5 })
        for (body in listOf(
            """[{"date":"2026-13-10","close":1}]""",
            """[{"date":"2026-12-10","close":"1"}]""",
            """[{"date":"2026-12-10","close":12345678901234567890}]""",
            """{"date":"2026-12-10"}""",
            "not json",
        )) {
            assertEquals(body, QuoteError.PARSE, failure { client { json(body) }.eod(KEY, "SPY.US") }.error)
        }
        // A day with no close is left out rather than failing the series.
        val gaps = client { json("""[{"date":"2026-12-10","close":0},{"date":"2026-12-11","close":null}]""") }
        assertTrue(gaps.eod(KEY, "SPY.US").closes.isEmpty())
    }

    @Test
    fun statuses_map_to_errors_and_no_error_text_names_the_address_or_the_key() = runTest {
        val expected = mapOf(
            401 to QuoteError.KEY_INVALID, 402 to QuoteError.QUOTA_EXCEEDED, 403 to QuoteError.NOT_COVERED,
            404 to QuoteError.NOT_FOUND, 429 to QuoteError.RATE_LIMITED, 400 to QuoteError.CLIENT,
            500 to QuoteError.SERVER, 503 to QuoteError.SERVER, 302 to QuoteError.SERVER,
        )
        for ((status, error) in expected) {
            val client = client { json("""{"error":"$KEY"}""", HttpStatusCode.fromValue(status)) }
            val thrown = failure { client.eod(KEY, "SPY.US") }
            assertEquals("$status", error, thrown.error)
            assertEquals(status, thrown.status)
            assertClean(thrown)
        }
        assertClean(failure { client { throw IOException("https://eodhd.com/api/eod/SPY.US?api_token=$KEY") }.user(KEY) })
        // Whatever else goes wrong, such as a certificate that does not check out, is a failed connection.
        val refused = failure { client { throw IllegalStateException("bad certificate for eodhd.com?api_token=$KEY") }.user(KEY) }
        assertEquals(QuoteError.NETWORK, refused.error)
        assertClean(refused)
        assertFalse(client { json("[]") }.toString().contains("eodhd"))
    }

    @Test
    fun a_body_over_the_limit_is_refused_while_reading() = runTest {
        val huge = "[" + List(70_000) { """{"date":"2026-12-10","close":1}""" }.joinToString(",") + "]"
        assertEquals(QuoteError.PARSE, failure { client { json(huge) }.search(KEY, "SPY") }.error)
    }

    @Test
    fun connection_failures_are_told_apart() = runTest {
        assertEquals(QuoteError.DNS, failure { client { throw java.net.UnknownHostException("eodhd.com") }.user(KEY) }.error)
        assertEquals(QuoteError.NETWORK, failure { client { throw IOException("reset") }.user(KEY) }.error)
        assertEquals(QuoteError.TIMEOUT, failure {
            client { throw io.ktor.client.network.sockets.SocketTimeoutException("slow", null) }.user(KEY)
        }.error)
    }

    private fun assertClean(error: QuoteException) {
        for (text in listOf(error.message.orEmpty(), error.toString(), error.stackTraceToString())) {
            assertFalse(text, text.contains(KEY))
            assertFalse(text, text.contains("eodhd.com"))
            assertFalse(text, text.contains("api_token"))
        }
        assertNull(error.cause)
    }

    private companion object {
        // Made up; shaped like a key so a leak would show.
        const val KEY = "synthetic0key0for0tests.abc123"
    }
}
