package dev.valnook.quote

import dev.valnook.domain.quote.QuoteRules
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Checks against the real services, skipped unless a key is in the environment: VALNOOK_EODHD_KEY,
 * VALNOOK_FINNHUB_KEY, and VALNOOK_QUOTE_PROXY ("http://host:port") where the services need a proxy. The EODHD check
 * spends three of the account's daily calls; the user call is free. Nothing here prints a key.
 */
private fun liveHttp(): QuoteHttp {
    val proxy = System.getenv("VALNOOK_QUOTE_PROXY")?.takeIf { it.isNotBlank() }
    return QuoteHttp(CIO.create { if (proxy != null) this.proxy = ProxyBuilder.http(Url(proxy)) })
}

private fun lastWeek(): Pair<Long, Long> {
    val today = QuoteRules.utcDay(System.currentTimeMillis())
    return today - 8 to today
}

class EodhdLiveCheck {
    @Test
    fun account_us_and_shanghai_closes_and_a_share_class_code() = runBlocking {
        val key = System.getenv("VALNOOK_EODHD_KEY")
        assumeTrue(!key.isNullOrBlank())
        liveHttp().use { http ->
            val client = EodhdClient(http)
            val account = client.user(key!!)
            println("EODHD account: paid=${account.paid}, used today=${account.usedToday}, left=${account.leftToday}, bonus=${account.extraLeft}")
            val (from, to) = lastWeek()
            for (symbol in listOf("SPY.US", "600519.SHG", QuoteRules.eodhdSymbolFor("BRK.B"))) {
                val series = client.eod(key, symbol, from, to)
                println("$symbol: " + series.closes.joinToString { "${QuoteRules.isoDate(it.epochDay)}=${it.priceE5}" })
                assertTrue(symbol, series.closes.isNotEmpty())
                assertTrue(symbol, series.closes.all { it.epochDay in from..to && it.priceE5 > 0 })
            }
            val after = client.user(key)
            println("EODHD calls used by this check: ${after.usedToday - account.usedToday}")
        }
    }
}

class FinnhubLiveCheck {
    @Test
    fun us_quotes_a_share_class_and_a_search() = runBlocking {
        val key = System.getenv("VALNOOK_FINNHUB_KEY")
        assumeTrue(!key.isNullOrBlank())
        liveHttp().use { http ->
            val client = FinnhubClient(http)
            for (symbol in listOf("SPY", "VOO", "BRK.B")) {
                val quote = client.quote(key!!, symbol)
                println("$symbol: ${quote.priceE5} at ${QuoteRules.isoDate(QuoteRules.closeDay(quote.tSeconds))}")
                assertTrue(symbol, quote.priceE5 > 0)
            }
            val results = client.search(key!!, "VOO")
            println("search VOO: " + results.take(5).joinToString { "${it.symbol} (${it.type})" })
            assertEquals("VOO", results.first { it.symbol == "VOO" }.code)
        }
    }
}
