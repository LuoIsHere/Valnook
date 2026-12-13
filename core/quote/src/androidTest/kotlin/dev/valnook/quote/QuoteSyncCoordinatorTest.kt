package dev.valnook.quote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.MemoryQuoteKeyStore
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.Currency
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.repository.InstrumentPriceChange
import dev.valnook.domain.repository.SaveAssetType
import dev.valnook.domain.repository.SaveFinancialSettings
import dev.valnook.domain.repository.SaveInstrument
import dev.valnook.domain.repository.SetInstrumentQuoteLink
import dev.valnook.domain.repository.UpdateInstrumentPrices
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The daily Finnhub update and the EODHD actions against fake services and a real database. Synthetic data only. */
@RunWith(AndroidJUnit4::class)
class QuoteSyncCoordinatorTest {
    private class MutableClock(var now: Instant, private val zoneId: ZoneId) : Clock() {
        override fun getZone(): ZoneId = zoneId
        override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)
        override fun instant(): Instant = now
    }

    /** Finnhub's answer per code: a price and its time, or a status. */
    private val finnhubQuotes = mutableMapOf<String, Pair<String, Long>>()
    private var finnhubStatus = 200
    private val finnhubAsked = mutableListOf<String>()
    /** EODHD's closes per code, by ISO date. */
    private val eodhdCloses = mutableMapOf<String, Map<String, String>>()
    private var eodhdStatus = 200
    private val eodhdAsked = mutableListOf<String>()
    /** The start each EODHD request asked for; null when it asked for none. */
    private val eodhdFrom = mutableListOf<String?>()

    private val zone = ZoneId.of("Asia/Shanghai")
    // Instruments are made a week before the tests' days, so their first typed price is older than any close.
    private val clock = MutableClock(Instant.parse("2026-12-01T00:00:00Z"), zone)
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val keys = MemoryQuoteKeyStore(mapOf(QuoteProviderId.FINNHUB to "synthetic-finnhub",
        QuoteProviderId.EODHD to "synthetic-eodhd"))
    private lateinit var coordinator: QuoteSyncCoordinator
    private lateinit var actions: QuoteSync

    @Before
    fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = ValnookDatabase.inMemory(context)
        commands = RoomFinancialCommands(db, clock)
        val engine = MockEngine { request ->
            val url = request.url
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            if (url.host == "finnhub.io") {
                val symbol = url.parameters["symbol"].orEmpty()
                finnhubAsked += symbol
                if (finnhubStatus != 200) return@MockEngine respond("{}", HttpStatusCode.fromValue(finnhubStatus), json)
                val (price, time) = finnhubQuotes[symbol] ?: ("0" to 0L)
                respond("""{"c":$price,"pc":1,"t":$time}""", HttpStatusCode.OK, json)
            } else {
                val symbol = url.encodedPath.substringAfterLast('/')
                eodhdAsked += symbol
                eodhdFrom += url.parameters["from"]
                if (eodhdStatus != 200) return@MockEngine respond("{}", HttpStatusCode.fromValue(eodhdStatus), json)
                val from = url.parameters["from"] ?: "0000-01-01"
                val to = url.parameters["to"] ?: "9999-12-31"
                val rows = eodhdCloses[symbol].orEmpty().filterKeys { it in from..to }.toSortedMap()
                    .map { (date, close) -> """{"date":"$date","close":$close,"adjusted_close":1}""" }
                respond(rows.joinToString(",", "[", "]"), HttpStatusCode.OK, json)
            }
        }
        val http = QuoteHttp(engine)
        coordinator = QuoteSyncCoordinator(db, keys, FinnhubClient(http, { clock.millis() }, {}), EodhdClient(http), clock)
        actions = coordinator.actions { it() }
        runBlocking { RoomSettings(db, clock).applyChange(SaveFinancialSettings(0, Currency.of("USD"), emptyList())) }
    }

    @After
    fun close() = db.close()

    private fun day(month: Int, dayOfMonth: Int) = LocalDate.of(2026, month, dayOfMonth).toEpochDay()
    private fun iso(epochDay: Long) = LocalDate.ofEpochDay(epochDay).toString()
    /** Finnhub's time for a day's close: 21:00 UTC, as in winter. */
    private fun closeTime(epochDay: Long) = LocalDate.ofEpochDay(epochDay).atTime(21, 0).toEpochSecond(ZoneOffset.UTC)
    private fun at(text: String) { clock.now = Instant.parse(text) }

    private var typeId: Long? = null

    private suspend fun instrument(symbol: String, link: InstrumentQuoteLink?): Long {
        val type = typeId ?: commands.execute(SaveAssetType(op(), null, "合成基金")).id.also { typeId = it }
        val id = commands.execute(SaveInstrument(op(), null, null, "合成 $symbol", symbol, type, "USD", 10_000_000)).id
        if (link != null) {
            val revision = db.instruments().instrument(id)!!.revision
            commands.execute(SetInstrumentQuoteLink(op(), id, revision, link))
        }
        return id
    }

    private fun op() = UUID.randomUUID().toString()

    /** Stored prices as (ISO day, price E5, source), oldest first. */
    private fun prices(instrumentId: Long): List<Triple<String, Long, String>> {
        val rows = mutableListOf<Triple<String, Long, String>>()
        db.openHelper.readableDatabase.query("""SELECT effective_at_ms,price_e5,source FROM instrument_price_history
            WHERE instrument_id=$instrumentId AND is_deleted=0 ORDER BY effective_at_ms,id""").use { cursor ->
            while (cursor.moveToNext()) {
                val day = Instant.ofEpochMilli(cursor.getLong(0)).atZone(zone).toLocalDate().toString()
                rows += Triple(day, cursor.getLong(1), cursor.getString(2))
            }
        }
        return rows
    }

    private suspend fun enable() = db.quotes().saveLocalState(
        (db.quotes().localState() ?: dev.valnook.data.database.QuoteLocalStateEntity()).copy(auto_enabled = true))

    private suspend fun failure(block: suspend () -> Unit): QuoteSyncError {
        try {
            block()
        } catch (error: QuoteSyncException) {
            return error.error
        }
        fail("expected a QuoteSyncException")
        error("unreachable")
    }

    @Test
    fun after_22_utc_each_daily_instrument_is_asked_once_and_its_close_stored_on_the_trading_day() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        val voo = instrument("VOO", InstrumentQuoteLink(null, "VOO", autoUpdate = true))
        val manual = instrument("AAPL", InstrumentQuoteLink(null, "AAPL", autoUpdate = false))
        finnhubQuotes["SPY"] = "705.29" to closeTime(day(12, 8))
        finnhubQuotes["VOO"] = "648.4300048828125" to closeTime(day(12, 8))
        enable()
        at("2026-12-08T22:30:00Z")

        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(listOf("SPY", "VOO"), finnhubAsked)
        assertEquals(Triple("2026-12-08", 70_529_000L, "FINNHUB"), prices(spy).last())
        assertEquals(Triple("2026-12-08", 64_843_000L, "FINNHUB"), prices(voo).last())
        assertEquals(64_843_000L, db.instruments().instrument(voo)!!.current_price_e5)
        assertTrue(prices(manual).none { it.third == "FINNHUB" })
        val status = actions.observeStatus().first()
        assertEquals(day(12, 8), status.lastCheckedDay)
        assertNull(status.lastError)
        assertTrue(QuoteProviderId.FINNHUB in status.verifiedKeys)
        assertEquals(day(12, 8), status.instruments.getValue(spy).lastCloseDay)

        // The same trading day is not asked again, later that night or the next morning before 22:00 UTC.
        at("2026-12-09T03:00:00Z")
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        at("2026-12-09T21:59:00Z")
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(2, finnhubAsked.size)

        // A manual update asks again but stores nothing new for a day already there.
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.MANUAL))
        assertEquals(4, finnhubAsked.size)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
    }

    @Test
    fun a_price_from_a_session_still_running_is_not_stored_and_a_weekend_stores_nothing_twice() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        enable()
        // Friday 23:00 UTC: Friday's close is final.
        at("2026-12-11T23:00:00Z")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 11))
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(listOf(Triple("2026-12-11", 70_000_000L, "FINNHUB")), prices(spy).filter { it.third == "FINNHUB" })

        // Saturday: the eligible day is still Friday, already checked.
        at("2026-12-12T23:00:00Z")
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        // Asked anyway, Friday's time comes back and is not stored twice.
        coordinator.sync(QuoteSyncTrigger.ENABLED)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })

        // Monday 15:00 UTC with a time from Monday's session in progress: not final, not stored.
        at("2026-12-14T15:00:00Z")
        finnhubQuotes["SPY"] = "701" to Instant.parse("2026-12-14T14:59:00Z").epochSecond
        coordinator.sync(QuoteSyncTrigger.MANUAL)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
        assertNull(db.quotes().instrumentState(spy)!!.last_error)
    }

    @Test
    fun missed_weekdays_become_a_gap_that_eodhd_fills_and_holidays_count_as_filled() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        at("2026-12-07T22:30:00Z")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 7))
        coordinator.sync(QuoteSyncTrigger.START)
        // Not opened on Tuesday and Wednesday; Thursday night's update finds them missing.
        at("2026-12-10T22:30:00Z")
        finnhubQuotes["SPY"] = "703" to closeTime(day(12, 10))
        coordinator.sync(QuoteSyncTrigger.START)
        val gaps = actions.observeGaps().first()
        assertEquals(1, gaps.size)
        assertEquals(listOf(day(12, 8), day(12, 9)), gaps.single().days)
        assertEquals("SPY.US", gaps.single().eodhdSymbol)
        assertEquals("合成 SPY", gaps.single().instrumentName)

        // EODHD has Tuesday only: Wednesday was (say) a holiday.
        eodhdCloses["SPY.US"] = mapOf("2026-12-08" to "701.5")
        val result = actions.fillGaps(gaps.single().ids)
        assertEquals(1, result.stored)
        assertEquals(listOf("SPY.US"), eodhdAsked)
        assertEquals(listOf("2026-12-07", "2026-12-08", "2026-12-10"),
            prices(spy).filter { it.third != "MANUAL" }.map { it.first })
        assertEquals(Triple("2026-12-08", 70_150_000L, "EODHD"), prices(spy).first { it.first == "2026-12-08" })
        assertTrue(actions.observeGaps().first().isEmpty())
        // Filling never moves the current price back to an older day.
        assertEquals(70_300_000L, db.instruments().instrument(spy)!!.current_price_e5)
    }

    @Test
    fun ignored_gaps_are_not_shown_again() = runBlocking {
        instrument("VOO", InstrumentQuoteLink(null, "VOO", autoUpdate = true))
        enable()
        at("2026-12-07T22:30:00Z")
        finnhubQuotes["VOO"] = "600" to closeTime(day(12, 7))
        coordinator.sync(QuoteSyncTrigger.START)
        at("2026-12-09T22:30:00Z")
        finnhubQuotes["VOO"] = "602" to closeTime(day(12, 9))
        coordinator.sync(QuoteSyncTrigger.START)
        val gap = actions.observeGaps().first().single()
        assertNull(gap.eodhdSymbol)
        actions.ignoreGaps(gap.ids)
        assertTrue(actions.observeGaps().first().isEmpty())
        // Filling ignored gaps does nothing and spends no call.
        assertEquals(0, actions.fillGaps(gap.ids).stored)
        assertTrue(eodhdAsked.isEmpty())
    }

    @Test
    fun a_refused_finnhub_key_stops_the_update_while_unknown_or_uncovered_codes_only_mark_their_instrument() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        val fund = instrument("VFIAX", InstrumentQuoteLink(null, "VFIAX", autoUpdate = true))
        val nope = instrument("NOPE", InstrumentQuoteLink(null, "NOPE", autoUpdate = true))
        enable()
        at("2026-12-08T22:30:00Z")
        // SPY is answered, VFIAX refused with 403 and NOPE answered with zeros.
        val perCode = MockEngine { request ->
            val symbol = request.url.parameters["symbol"].orEmpty()
            finnhubAsked += symbol
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when (symbol) {
                "VFIAX" -> respond("{}", HttpStatusCode.Forbidden, json)
                "SPY" -> respond("""{"c":705,"t":${closeTime(day(12, 8))}}""", HttpStatusCode.OK, json)
                else -> respond("""{"c":0,"t":0}""", HttpStatusCode.OK, json)
            }
        }
        val http = QuoteHttp(perCode)
        val local = QuoteSyncCoordinator(db, keys, FinnhubClient(http, { clock.millis() }, {}), EodhdClient(http), clock)
        assertEquals(QuoteSyncOutcome.SUCCEEDED, local.sync(QuoteSyncTrigger.START))
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
        assertEquals(QuoteSyncError.NOT_COVERED, local.observeStatus().first().instruments.getValue(fund).lastError)
        assertEquals(QuoteSyncError.NOT_FOUND, local.observeStatus().first().instruments.getValue(nope).lastError)
        val notice = local.observeNotice().first()!!
        assertEquals(mapOf("合成 VFIAX" to QuoteSyncError.NOT_COVERED, "合成 NOPE" to QuoteSyncError.NOT_FOUND),
            notice.instruments)

        // 401 stops at the first instrument, marks the key unchecked and is reported once for the trading day.
        at("2026-12-09T22:30:00Z")
        finnhubStatus = 401
        finnhubAsked.clear()
        assertEquals(QuoteSyncOutcome.FAILED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(1, finnhubAsked.size)
        val status = coordinator.observeStatus().first()
        assertEquals(QuoteSyncError.KEY_INVALID, status.lastError)
        assertTrue(QuoteProviderId.FINNHUB !in status.verifiedKeys)
        assertEquals(QuoteSyncError.KEY_INVALID, coordinator.observeNotice().first()!!.error)
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(1, finnhubAsked.size)
        // A new key lets the next start-up try again.
        finnhubStatus = 200
        actions.saveKey(QuoteProviderId.FINNHUB, " another-synthetic-key ")
        assertEquals("another-synthetic-key", keys.read(QuoteProviderId.FINNHUB))
        assertNull(coordinator.observeStatus().first().lastError)
    }

    @Test
    fun without_a_finnhub_key_or_with_the_switch_off_nothing_is_asked() = runBlocking {
        instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        enable()
        keys.clear(QuoteProviderId.FINNHUB)
        assertEquals(QuoteSyncOutcome.FAILED, coordinator.sync(QuoteSyncTrigger.START))
        assertTrue(finnhubAsked.isEmpty())
        assertEquals(QuoteSyncError.NO_KEY, coordinator.observeNotice().first()!!.error)
        assertEquals(QuoteSyncError.NO_KEY, failure { actions.finnhubQuote("SPY") })
    }

    @Test
    fun history_replaces_typed_prices_from_its_first_day_and_eodhd_402_stops_with_the_reason() = runBlocking {
        val id = instrument("600519", InstrumentQuoteLink("600519.SHG", null, autoUpdate = false))
        at("2026-12-09T09:00:00Z")
        // A typed price inside the range EODHD will cover, and the one from creating the instrument before it.
        val revision = db.instruments().instrument(id)!!.revision
        commands.execute(UpdateInstrumentPrices(op(), listOf(InstrumentPriceChange(id, revision, 150_000_000))))
        eodhdCloses["600519.SHG"] = mapOf("2026-12-07" to "1532.88", "2026-12-08" to "1502", "2026-12-09" to "1523")
        val result = actions.fetchHistory(id)
        // Asked from long before any account's limit, so a free account's answer says where it stopped.
        assertEquals(listOf("1900-01-01"), eodhdFrom)
        assertEquals(3, result.stored)
        assertEquals(day(12, 7), result.firstDay)
        val typed = prices(id).filter { it.third == "MANUAL" }
        assertTrue(typed.all { it.first < "2026-12-07" })
        assertEquals(listOf(153_288_000L, 150_200_000L, 152_300_000L), prices(id).filter { it.third == "EODHD" }.map { it.second })
        assertEquals(152_300_000L, db.instruments().instrument(id)!!.current_price_e5)

        // The next update asks only for the days after the latest one stored.
        at("2026-12-10T09:00:00Z")
        eodhdCloses["600519.SHG"] = eodhdCloses.getValue("600519.SHG") + ("2026-12-10" to "1525.52")
        assertEquals(1, actions.updateFromEodhd(id).stored)
        // Nothing can be newer than today: no call is spent.
        assertEquals(0, actions.updateFromEodhd(id).stored)
        assertEquals(2, eodhdAsked.size)
        at("2026-12-11T09:00:00Z")
        eodhdStatus = 402
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.updateFromEodhd(id) })
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.account() })
        eodhdStatus = 401
        assertEquals(QuoteSyncError.KEY_INVALID, failure { actions.searchEodhd("moutai") })
        assertTrue(QuoteProviderId.EODHD !in coordinator.observeStatus().first().verifiedKeys)
    }

    @Test
    fun an_answer_is_dropped_when_the_codes_changed_while_it_was_out() = runBlocking {
        val id = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = false))
        eodhdCloses["SPY.US"] = mapOf("2026-12-07" to "700")
        val http = QuoteHttp(MockEngine { _ ->
            // The user changes the code while the request is out.
            val revision = db.instruments().instrument(id)!!.revision
            commands.execute(SetInstrumentQuoteLink(op(), id, revision, InstrumentQuoteLink("VOO.US", null, false)))
            respond("""[{"date":"2026-12-07","close":700}]""", HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val local = QuoteSyncCoordinator(db, keys, FinnhubClient(http), EodhdClient(http), clock).actions { it() }
        assertEquals(QuoteSyncError.CHANGED, failure { local.fetchHistory(id) })
        assertTrue(prices(id).none { it.third == "EODHD" })
        assertNotNull(db.quotes().link(id))
    }
}
