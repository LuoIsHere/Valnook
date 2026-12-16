package dev.valnook.quote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.MemoryQuoteKeyStore
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.repository.RoomDataMaintenance
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    /** Finnhub's answer per code: a price and its time, the close before it where it gives one, or a status. */
    private val finnhubQuotes = mutableMapOf<String, Pair<String, Long>>()
    private val finnhubPrevious = mutableMapOf<String, String>()
    private var finnhubStatus = 200
    private val finnhubStatuses = mutableMapOf<String, Int>()
    /** Runs as each Finnhub request arrives, before it is answered. */
    private var onFinnhub: suspend (String) -> Unit = {}
    private val finnhubAsked = mutableListOf<String>()
    /** EODHD's closes per code, by ISO date. */
    private val eodhdCloses = mutableMapOf<String, Map<String, String>>()
    private var eodhdStatus = 200
    private val eodhdStatuses = mutableMapOf<String, Int>()
    /** The first day EODHD gives an account; asked for an earlier one, it says the answer stops there. */
    private var eodhdLimit: String? = null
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
                onFinnhub(symbol)
                val status = finnhubStatuses[symbol] ?: finnhubStatus
                if (status != 200) return@MockEngine respond("{}", HttpStatusCode.fromValue(status), json)
                val (price, time) = finnhubQuotes[symbol] ?: ("0" to 0L)
                respond("""{"c":$price,"pc":${finnhubPrevious[symbol] ?: 0},"t":$time}""", HttpStatusCode.OK, json)
            } else {
                val symbol = url.encodedPath.substringAfterLast('/')
                eodhdAsked += symbol
                eodhdFrom += url.parameters["from"]
                val status = eodhdStatuses[symbol] ?: eodhdStatus
                if (status != 200) return@MockEngine respond("{}", HttpStatusCode.fromValue(status), json)
                if (symbol == "user") return@MockEngine respond("""{"subscriptionType":"free","apiRequests":3,
                    "dailyRateLimit":20,"extraLimit":0}""", HttpStatusCode.OK, json)
                val asked = url.parameters["from"] ?: "0000-01-01"
                val from = maxOf(asked, eodhdLimit ?: asked)
                val to = url.parameters["to"] ?: "9999-12-31"
                val rows = eodhdCloses[symbol].orEmpty().filterKeys { it in from..to }.toSortedMap()
                    .map { (date, close) -> """{"date":"$date","close":$close,"adjusted_close":1}""" } +
                    if (asked < from) listOf("""{"warning":"limited"}""") else emptyList()
                respond(rows.joinToString(",", "[", "]"), HttpStatusCode.OK, json)
            }
        }
        val http = QuoteHttp(engine)
        coordinator = QuoteSyncCoordinator(db, keys, FinnhubClient(http, { clock.millis() }, sleep = {}), EodhdClient(http), clock)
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

    private suspend fun relink(id: Long, link: InstrumentQuoteLink?) {
        commands.execute(SetInstrumentQuoteLink(op(), id, db.instruments().instrument(id)!!.revision, link))
    }

    private suspend fun instrument(symbol: String, link: InstrumentQuoteLink?): Long {
        val type = typeId ?: commands.execute(SaveAssetType(op(), null, "合成基金")).id.also { typeId = it }
        val id = commands.execute(SaveInstrument(op(), null, null, "合成 $symbol", symbol, type, "USD", 10_000_000)).id
        if (link != null) relink(id, link)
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

        // Monday 15:00 UTC with a time from Monday's session in progress: not final, not stored, and the close before
        // it is Friday's, which is here already.
        at("2026-12-14T15:00:00Z")
        finnhubQuotes["SPY"] = "701" to Instant.parse("2026-12-14T14:59:00Z").epochSecond
        finnhubPrevious["SPY"] = "700"
        coordinator.sync(QuoteSyncTrigger.MANUAL)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
        assertNull(db.quotes().instrumentState(spy)!!.last_error)
    }

    @Test
    fun opened_only_during_sessions_every_close_still_arrives_from_the_next_days_quote() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        // Monday's session is running: what Finnhub calls the previous close is Friday's.
        at("2026-12-14T14:40:00Z")
        finnhubQuotes["SPY"] = "702" to Instant.parse("2026-12-14T14:39:00Z").epochSecond
        finnhubPrevious["SPY"] = "705.29"
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(Triple("2026-12-11", 70_529_000L, "FINNHUB"), prices(spy).last())
        assertEquals(day(12, 11), coordinator.observeStatus().first().lastCheckedDay)
        // Tuesday's session: Monday's close, and no day is missing in between.
        at("2026-12-15T15:00:00Z")
        finnhubQuotes["SPY"] = "698" to Instant.parse("2026-12-15T14:59:00Z").epochSecond
        finnhubPrevious["SPY"] = "697.43"
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(listOf("2026-12-11", "2026-12-14"), prices(spy).filter { it.third == "FINNHUB" }.map { it.first })
        assertTrue(actions.observeGaps().first().isEmpty())
        // Over Christmas the previous close is the last trading day's, not the holiday's.
        at("2026-12-28T15:00:00Z")
        finnhubQuotes["SPY"] = "710" to Instant.parse("2026-12-28T14:59:00Z").epochSecond
        finnhubPrevious["SPY"] = "709"
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(Triple("2026-12-24", 70_900_000L, "FINNHUB"), prices(spy).last())
        assertEquals((15..18).map { day(12, it) } + (21..23).map { day(12, it) }, actions.observeGaps().first().single().days)
    }

    @Test
    fun a_close_not_out_yet_leaves_the_day_open_and_only_that_instrument_is_asked_again() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        val late = instrument("LATE", InstrumentQuoteLink(null, "LATE", autoUpdate = true))
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 8))
        // Finnhub still shows Monday for this one.
        finnhubQuotes["LATE"] = "10" to closeTime(day(12, 7))
        enable()
        at("2026-12-08T22:05:00Z")
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        assertNull(coordinator.observeStatus().first().lastCheckedDay)
        assertEquals(Triple("2026-12-07", 1_000_000L, "FINNHUB"), prices(late).last())
        // Not again within half an hour; then only the one still waiting.
        at("2026-12-08T22:20:00Z")
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        at("2026-12-08T22:40:00Z")
        finnhubQuotes["LATE"] = "11" to closeTime(day(12, 8))
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(listOf("SPY", "LATE", "LATE"), finnhubAsked)
        assertEquals(day(12, 8), coordinator.observeStatus().first().lastCheckedDay)
        assertEquals(Triple("2026-12-08", 1_100_000L, "FINNHUB"), prices(late).last())
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
    }

    @Test
    fun the_price_typed_for_a_new_instrument_gives_way_to_its_first_close() = runBlocking {
        enable()
        // Tuesday 10:00 in Shanghai: the latest close is Monday's, which took effect before the typed price.
        at("2026-12-08T02:00:00Z")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 7))
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        assertNull(actions.startDaily(spy))
        assertEquals(listOf(Triple("2026-12-07", 70_000_000L, "FINNHUB")), prices(spy))
        assertEquals(70_000_000L, db.instruments().instrument(spy)!!.current_price_e5)
        // Turned off, typed and turned on again: the close is here already, but the price follows it again at once.
        relink(spy, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = false))
        commands.execute(UpdateInstrumentPrices(op(), listOf(InstrumentPriceChange(spy,
            db.instruments().instrument(spy)!!.revision, 12_300_000))))
        relink(spy, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        assertNull(actions.startDaily(spy))
        assertEquals(listOf(Triple("2026-12-07", 70_000_000L, "FINNHUB")), prices(spy))
        assertEquals(70_000_000L, db.instruments().instrument(spy)!!.current_price_e5)
    }

    @Test
    fun the_switch_for_all_unlocks_prices_and_takes_them_over_again() = runBlocking {
        enable()
        at("2026-12-08T02:00:00Z")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 7))
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        assertNull(actions.startDaily(spy))
        actions.setAutoEnabled(false)
        val asked = finnhubAsked.size
        commands.execute(UpdateInstrumentPrices(op(), listOf(InstrumentPriceChange(spy,
            db.instruments().instrument(spy)!!.revision, 12_300_000))))
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.MANUAL))
        assertEquals(asked, finnhubAsked.size)
        // The instrument is still set to update daily, so turning the switch on is all it takes.
        assertEquals(setOf(spy), coordinator.observeStatus().first().daily)
        enable()
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.ENABLED))
        assertEquals(listOf(Triple("2026-12-07", 70_000_000L, "FINNHUB")), prices(spy))
        assertEquals(70_000_000L, db.instruments().instrument(spy)!!.current_price_e5)
    }

    @Test
    fun missing_days_are_not_shown_while_the_switch_is_off() = runBlocking {
        missTuesdayAndWednesday("SPY")
        assertEquals(1, actions.observeGaps().first().size)
        actions.setAutoEnabled(false)
        assertTrue(actions.observeGaps().first().isEmpty())
        enable()
        assertEquals(1, actions.observeGaps().first().size)
    }

    @Test
    fun another_code_starts_over_from_its_own_closes() = runBlocking {
        val id = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        at("2026-12-07T22:30:00Z")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 7))
        coordinator.sync(QuoteSyncTrigger.START)
        at("2026-12-09T22:30:00Z")
        finnhubQuotes["SPY"] = "702" to closeTime(day(12, 9))
        finnhubQuotes["VOO"] = "640" to closeTime(day(12, 9))
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(1, actions.observeGaps().first().size)
        // The other code's close for the same day is stored, not taken for one already here, and the days missing for
        // the old code go with it.
        relink(id, InstrumentQuoteLink("VOO.US", "VOO", autoUpdate = true))
        assertNull(db.quotes().instrumentState(id)!!.last_close_day)
        assertTrue(actions.observeGaps().first().isEmpty())
        assertNull(actions.startDaily(id))
        assertEquals(listOf(Triple("2026-12-09", 64_000_000L, "FINNHUB")), prices(id).filter { it.third == "FINNHUB" })
        assertTrue(actions.observeGaps().first().isEmpty())
    }

    @Test
    fun missed_days_become_a_gap_that_eodhd_fills_and_days_it_has_no_close_for_are_settled() = runBlocking {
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

        // EODHD has Tuesday only: it had no close for Wednesday.
        eodhdCloses["SPY.US"] = mapOf("2026-12-08" to "701.5")
        val fill = actions.fillGaps(gaps.single().ids)
        assertEquals(1, fill.filled)
        assertEquals(1, fill.result.stored)
        assertNull(fill.error)
        assertEquals(listOf("SPY.US"), eodhdAsked)
        assertEquals(listOf("2026-12-07", "2026-12-08", "2026-12-10"),
            prices(spy).filter { it.third != "MANUAL" }.map { it.first })
        assertEquals(Triple("2026-12-08", 70_150_000L, "EODHD"), prices(spy).first { it.first == "2026-12-08" })
        assertTrue(actions.observeGaps().first().isEmpty())
        // Filling never moves the current price back to an older day.
        assertEquals(70_300_000L, db.instruments().instrument(spy)!!.current_price_e5)
    }

    @Test
    fun filling_two_gaps_leaves_the_close_between_them_as_it_was() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        // Opened on Monday, Wednesday and Friday: Tuesday and Thursday are missing.
        for ((date, close) in listOf(7 to "700", 9 to "702", 11 to "704")) {
            at("2026-12-${date.toString().padStart(2, '0')}T22:30:00Z")
            finnhubQuotes["SPY"] = close to closeTime(day(12, date))
            coordinator.sync(QuoteSyncTrigger.START)
        }
        val gap = actions.observeGaps().first().single()
        assertEquals(listOf(day(12, 8), day(12, 10)), gap.days)
        eodhdCloses["SPY.US"] = mapOf("2026-12-08" to "701", "2026-12-09" to "999", "2026-12-10" to "703")
        assertEquals(2, actions.fillGaps(gap.ids).result.stored)
        val closes = prices(spy).filter { it.third != "MANUAL" }
        assertEquals(listOf("FINNHUB", "EODHD", "FINNHUB", "EODHD", "FINNHUB"), closes.map { it.third })
        assertEquals(listOf(70_000_000L, 70_100_000L, 70_200_000L, 70_300_000L, 70_400_000L), closes.map { it.second })
        assertTrue(actions.observeGaps().first().isEmpty())
    }

    /** Monday's and Thursday's closes for [symbols], which leaves Tuesday and Wednesday missing. */
    private suspend fun missTuesdayAndWednesday(vararg symbols: String) {
        symbols.forEach { instrument(it, InstrumentQuoteLink("$it.US", it, autoUpdate = true)) }
        enable()
        for (dayOfMonth in listOf(7, 10)) {
            at("2026-12-${dayOfMonth.toString().padStart(2, '0')}T22:30:00Z")
            symbols.forEach { finnhubQuotes[it] = "700" to closeTime(day(12, dayOfMonth)) }
            coordinator.sync(QuoteSyncTrigger.START)
        }
    }

    @Test
    fun days_before_the_history_an_account_gets_stay_missing() = runBlocking {
        missTuesdayAndWednesday("SPY")
        eodhdCloses["SPY.US"] = mapOf("2026-12-08" to "701", "2026-12-09" to "702", "2026-12-10" to "703")
        // The account's history starts after both days: nothing came back, and nothing is settled.
        eodhdLimit = "2026-12-10"
        val none = actions.fillGaps(actions.observeGaps().first().single().ids)
        assertEquals(0, none.result.stored)
        assertTrue(none.result.truncated)
        assertEquals(listOf(day(12, 8), day(12, 9)), actions.observeGaps().first().single().days)
        // It starts on Wednesday: Wednesday is filled, and only Tuesday is still shown as missing.
        eodhdLimit = "2026-12-09"
        actions.fillGaps(actions.observeGaps().first().single().ids)
        assertEquals(listOf(day(12, 8)), actions.observeGaps().first().single().days)
    }

    @Test
    fun filling_goes_on_past_one_unknown_code_and_says_what_is_left() = runBlocking {
        missTuesdayAndWednesday("SPY", "VOO")
        val ids = actions.observeGaps().first().flatMap { it.ids }
        eodhdCloses["VOO.US"] = mapOf("2026-12-08" to "600", "2026-12-09" to "601")
        eodhdStatuses["SPY.US"] = 404
        val fill = actions.fillGaps(ids)
        assertEquals(1, fill.filled)
        assertEquals(1, fill.left)
        assertEquals(QuoteSyncError.NOT_FOUND, fill.error)
        assertEquals(2, fill.result.stored)
        assertEquals("合成 SPY", actions.observeGaps().first().single().instrumentName)
        // With today's calls used up nothing is left to ask, and nothing filled is a plain failure.
        eodhdStatuses.clear()
        eodhdStatus = 402
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.fillGaps(ids) })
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
        assertEquals(0, actions.fillGaps(gap.ids).result.stored)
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
        val local = QuoteSyncCoordinator(db, keys, FinnhubClient(http, { clock.millis() }, sleep = {}), EodhdClient(http), clock)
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
        assertNull(actions.saveKey(QuoteProviderId.FINNHUB, " another-synthetic-key ").unchecked)
        assertEquals("another-synthetic-key", keys.read(QuoteProviderId.FINNHUB))
        assertTrue(QuoteProviderId.FINNHUB in coordinator.observeStatus().first().verifiedKeys)
    }

    @Test
    fun one_instruments_unreadable_answer_does_not_stop_the_others_but_a_failing_service_does() = runBlocking {
        val odd = instrument("ODD", InstrumentQuoteLink(null, "ODD", autoUpdate = true))
        val bad = instrument("BAD", InstrumentQuoteLink(null, "BAD", autoUpdate = true))
        val spy = instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        finnhubQuotes["ODD"] = "\"n/a\"" to closeTime(day(12, 8))
        finnhubStatuses["BAD"] = 422
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 8))
        enable()
        at("2026-12-08T22:30:00Z")
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        val status = coordinator.observeStatus().first()
        assertEquals(QuoteSyncError.PARSE, status.instruments.getValue(odd).lastError)
        assertEquals(QuoteSyncError.SERVICE, status.instruments.getValue(bad).lastError)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
        assertEquals(day(12, 8), status.lastCheckedDay)
        // A 500 is about the service: the rest is not asked, and the day is tried again half an hour later.
        finnhubAsked.clear()
        finnhubStatus = 500
        finnhubStatuses.clear()
        at("2026-12-09T22:30:00Z")
        assertEquals(QuoteSyncOutcome.FAILED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(1, finnhubAsked.size)
        assertEquals(day(12, 8), coordinator.observeStatus().first().lastCheckedDay)
        assertEquals(QuoteSyncOutcome.SKIPPED, coordinator.sync(QuoteSyncTrigger.START))
        at("2026-12-09T23:01:00Z")
        assertEquals(QuoteSyncOutcome.FAILED, coordinator.sync(QuoteSyncTrigger.START))
    }

    @Test
    fun a_close_that_could_not_be_stored_is_fetched_again_the_same_day() = runBlocking {
        val spy = instrument("SPY", InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 8))
        enable()
        var refuse = true
        coordinator.attach { block ->
            if (refuse) {
                refuse = false
                throw DomainException(ErrorCode.STALE_RECORD)
            }
            block()
        }
        at("2026-12-08T22:30:00Z")
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        val status = coordinator.observeStatus().first()
        assertEquals(QuoteSyncError.CHANGED, status.instruments.getValue(spy).lastError)
        assertNull(status.lastCheckedDay)
        at("2026-12-08T23:01:00Z")
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(1, prices(spy).count { it.third == "FINNHUB" })
        assertEquals(day(12, 8), coordinator.observeStatus().first().lastCheckedDay)
    }

    @Test
    fun an_update_turned_off_or_cleared_midway_asks_no_more_and_records_nothing() = runBlocking {
        listOf("AAA", "BBB", "CCC").forEach { symbol ->
            instrument(symbol, InstrumentQuoteLink(null, symbol, autoUpdate = true))
            finnhubQuotes[symbol] = "10" to closeTime(day(12, 8))
        }
        enable()
        at("2026-12-08T22:30:00Z")
        onFinnhub = { actions.setAutoEnabled(false) }
        assertEquals(QuoteSyncOutcome.DISCARDED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(1, finnhubAsked.size)
        assertNull(coordinator.observeStatus().first().lastRunAtMs)
        // All data cleared while a request is out: the record stays as a first launch leaves it.
        finnhubAsked.clear()
        enable()
        onFinnhub = { RoomDataMaintenance(db, clock).clearBusinessData() }
        assertEquals(QuoteSyncOutcome.DISCARDED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(1, finnhubAsked.size)
        assertNull(db.quotes().localState())
        assertTrue(db.quotes().instrumentStates().isEmpty())
    }

    @Test
    fun a_key_store_that_fails_is_a_recorded_failure() = runBlocking {
        instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        at("2026-12-08T22:30:00Z")
        val broken = object : QuoteKeyStore by keys {
            override fun read(provider: QuoteProviderId): String? = error("keystore busy")
            override fun write(provider: QuoteProviderId, key: String) = error("keystore busy")
        }
        val http = QuoteHttp(MockEngine { _ -> respond("""{"c":700,"t":${closeTime(day(12, 8))}}""", HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json")) })
        val local = QuoteSyncCoordinator(db, broken, FinnhubClient(http), EodhdClient(http), clock)
        assertEquals(QuoteSyncOutcome.FAILED, local.sync(QuoteSyncTrigger.START))
        assertEquals(QuoteSyncError.STORAGE, local.observeStatus().first().lastError)
        assertEquals(QuoteSyncError.STORAGE, local.observeNotice().first()!!.error)
        assertEquals(QuoteSyncOutcome.SKIPPED, local.sync(QuoteSyncTrigger.START))
        val localActions = local.actions { it() }
        assertEquals(QuoteSyncError.STORAGE, failure { localActions.finnhubQuote("SPY") })
        assertEquals(QuoteSyncError.STORAGE, failure { localActions.saveKey(QuoteProviderId.FINNHUB, "synthetic-new") })
    }

    @Test
    fun a_key_is_saved_only_once_the_service_took_it() = runBlocking {
        // Refused, or not a key at all: the one saved stays, and works on.
        eodhdStatus = 401
        assertEquals(QuoteSyncError.KEY_INVALID, failure { actions.saveKey(QuoteProviderId.EODHD, "pasted-by-mistake") })
        assertEquals(QuoteSyncError.KEY_INVALID, failure { actions.saveKey(QuoteProviderId.EODHD, "two words") })
        assertEquals(1, eodhdAsked.size)
        assertEquals("synthetic-eodhd", keys.read(QuoteProviderId.EODHD))
        // The service cannot be asked: a key that may be wrong does not replace the one here, but a first one is kept.
        eodhdStatus = 503
        assertEquals(QuoteSyncError.SERVICE, failure { actions.saveKey(QuoteProviderId.EODHD, "new-synthetic") })
        assertEquals("synthetic-eodhd", keys.read(QuoteProviderId.EODHD))
        actions.clearKey(QuoteProviderId.EODHD)
        assertEquals(QuoteSyncError.SERVICE, actions.saveKey(QuoteProviderId.EODHD, "new-synthetic").unchecked)
        assertEquals("new-synthetic", keys.read(QuoteProviderId.EODHD))
        assertTrue(QuoteProviderId.EODHD !in coordinator.observeStatus().first().verifiedKeys)
        // Taken: saved as checked, with the account it belongs to.
        eodhdStatus = 200
        val saved = actions.saveKey(QuoteProviderId.EODHD, " newer-synthetic ")
        assertNull(saved.unchecked)
        assertEquals(3, saved.account!!.usedToday)
        assertEquals("newer-synthetic", keys.read(QuoteProviderId.EODHD))
        assertTrue(QuoteProviderId.EODHD in coordinator.observeStatus().first().verifiedKeys)
    }

    @Test
    fun a_connection_check_works_without_a_key_and_keeps_why_the_update_stopped() = runBlocking {
        instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        enable()
        at("2026-12-08T22:30:00Z")
        finnhubStatus = 401
        coordinator.sync(QuoteSyncTrigger.START)
        assertEquals(false, actions.checkConnection(QuoteProviderId.FINNHUB).keyAccepted)
        assertEquals(QuoteSyncError.KEY_INVALID, coordinator.observeStatus().first().lastError)
        // Without a key the same answer only says that the service can be reached.
        actions.clearKey(QuoteProviderId.FINNHUB)
        assertNull(actions.checkConnection(QuoteProviderId.FINNHUB).keyAccepted)
        eodhdStatus = 503
        assertEquals(QuoteSyncError.SERVICE, failure { actions.checkConnection(QuoteProviderId.EODHD) })
        eodhdStatus = 200
        val reached = actions.checkConnection(QuoteProviderId.EODHD)
        assertEquals(true, reached.keyAccepted)
        assertEquals(20, reached.account?.dailyLimit)
        assertTrue(QuoteProviderId.EODHD in coordinator.observeStatus().first().verifiedKeys)
        assertEquals(1, coordinator.observeStatus().first().daily.size)
    }

    @Test
    fun removing_finnhubs_key_turns_daily_updates_off() = runBlocking {
        enable()
        actions.clearKey(QuoteProviderId.EODHD)
        assertTrue(coordinator.observeStatus().first().autoEnabled)
        actions.clearKey(QuoteProviderId.FINNHUB)
        val status = coordinator.observeStatus().first()
        assertTrue(!status.autoEnabled)
        assertTrue(status.savedKeys.isEmpty())
    }

    @Test
    fun a_fetch_already_paid_for_is_stored_though_its_screen_is_gone() = runBlocking {
        val id = instrument("SPY", InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        at("2026-12-09T09:00:00Z")
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val http = QuoteHttp(MockEngine { _ ->
            asked.complete(Unit)
            answer.await()
            respond("""[{"date":"2026-12-07","close":700}]""", HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val local = QuoteSyncCoordinator(db, keys, FinnhubClient(http), EodhdClient(http), clock).actions { it() }
        val screen = launch { local.fetchHistory(id) }
        asked.await()
        screen.cancelAndJoin()
        answer.complete(Unit)
        withTimeout(10_000) { db.quotes().observeInstrumentStates().first { rows -> rows.any { it.last_close_day == day(12, 7) } } }
        assertEquals(1, prices(id).count { it.third == "EODHD" })
        // A failure is kept with the instrument, for when its page is opened again.
        eodhdStatus = 402
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.fetchHistory(id) })
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, coordinator.observeStatus().first().instruments.getValue(id).lastError)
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

        at("2026-12-11T09:00:00Z")
        eodhdStatus = 402
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.fetchHistory(id) })
        assertTrue(coordinator.observeStatus().first().fetching.isEmpty())
        assertEquals(QuoteSyncError.QUOTA_EXCEEDED, failure { actions.account() })
        eodhdStatus = 401
        assertEquals(QuoteSyncError.KEY_INVALID, failure { actions.searchEodhd("moutai") })
        assertTrue(QuoteProviderId.EODHD !in coordinator.observeStatus().first().verifiedKeys)
    }

    @Test
    fun a_code_in_another_currency_stores_nothing_and_says_so() = runBlocking {
        val id = instrument("SPY", InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        // As a database from before currencies were checked could hold.
        db.openHelper.writableDatabase.execSQL("UPDATE instruments SET currency_code='HKD' WHERE id=$id")
        db.quotes().saveLink(db.quotes().link(id)!!.copy(eodhd_currency = "USD"))
        eodhdCloses["SPY.US"] = mapOf("2026-12-07" to "700")
        finnhubQuotes["SPY"] = "700" to closeTime(day(12, 8))
        at("2026-12-08T22:30:00Z")
        enable()
        assertEquals(QuoteSyncOutcome.SUCCEEDED, coordinator.sync(QuoteSyncTrigger.START))
        assertEquals(listOf(QuoteSyncError.CURRENCY), coordinator.observeNotice().first()!!.instruments.values.toList())
        assertEquals(QuoteSyncError.CURRENCY.name, db.quotes().instrumentState(id)!!.last_error)
        // Asking again would end the same: the day counts as checked.
        assertEquals(day(12, 8), coordinator.observeStatus().first().lastCheckedDay)
        assertEquals(QuoteSyncError.CURRENCY, failure { actions.fetchHistory(id) })
        assertTrue(prices(id).all { it.third == "MANUAL" })
    }

    @Test
    fun a_day_that_has_not_begun_where_the_device_is_waits() = runBlocking {
        val id = instrument("600519", InstrumentQuoteLink("600519.SHG", null, autoUpdate = false))
        eodhdCloses["600519.SHG"] = mapOf("2026-12-08" to "1502", "2026-12-09" to "1523")
        // Shanghai closed on the 9th; in Los Angeles it still is the evening of the 8th.
        at("2026-12-09T07:30:00Z")
        val http = QuoteHttp(MockEngine { _ -> respond("""[{"date":"2026-12-08","close":1502},{"date":"2026-12-09","close":1523}]""",
            HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) })
        val west = QuoteSyncCoordinator(db, keys, FinnhubClient(http), EodhdClient(http),
            clock.withZone(ZoneId.of("America/Los_Angeles"))).actions { it() }
        assertEquals(1, west.fetchHistory(id).stored)
        assertEquals(day(12, 8), db.quotes().latestCloseDay(id))
        assertEquals(150_200_000L, db.instruments().instrument(id)!!.current_price_e5)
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
