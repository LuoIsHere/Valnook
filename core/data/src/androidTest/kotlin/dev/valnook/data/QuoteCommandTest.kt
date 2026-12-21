package dev.valnook.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.InstrumentPriceEntity
import dev.valnook.data.database.InstrumentQuoteStateEntity
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.CloseDates
import dev.valnook.data.repository.RoomInstruments
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.repository.RoomStatistics
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.quote.QuoteProviderId.EODHD
import dev.valnook.domain.quote.QuoteProviderId.FINNHUB
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Price-service codes and the closes they bring, as commands write them. Synthetic instruments and prices only. */
@RunWith(AndroidJUnit4::class)
class QuoteCommandTest {
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = Clock.fixed(Instant.parse("2026-12-12T04:00:00Z"), zone)
    private fun e(text: String) = DecimalRules.parse_e8(text)
    private fun day(month: Int, dayOfMonth: Int) = LocalDate.of(2026, month, dayOfMonth).toEpochDay()
    private fun at(epochDay: Long, time: String = "00:00") =
        LocalDate.ofEpochDay(epochDay).atTime(LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()
    private val sql get() = db.openHelper.writableDatabase

    @Before fun prepare() {
        db = ValnookDatabase.inMemory(ApplicationProvider.getApplicationContext())
        commands = RoomFinancialCommands(db, clock)
        runBlocking { RoomSettings(db, clock).applyChange(SaveFinancialSettings(0, Currency.of("USD"), emptyList())) }
    }
    @After fun close() { db.close() }

    private suspend fun instrument(symbol: String = "SPY", currency: String = "USD"): Pair<Long, Long> {
        val account = commands.testAccount("合成账户")
        val type = commands.testType("合成基金")
        val position = commands.testInvestment(account, "合成美股基金 $symbol", symbol, type, currency, 0, e("100"), null)
        return db.ledger().investment(position)!!.instrument_id to position
    }
    private suspend fun revision(id: Long) = db.instruments().instrument(id)!!.revision
    private suspend fun link(id: Long, value: InstrumentQuoteLink?, source: CommandSource = CommandSource.MOBILE) =
        commands.execute(SetInstrumentQuoteLink(testOperationId(), id, revision(id), value), source)
    private suspend fun closes(id: Long, provider: dev.valnook.domain.quote.QuoteProviderId, vararg closes: Pair<Long, Long>,
        replaceFrom: Long? = null) = commands.execute(ApplyQuotedCloses(testOperationId(), id, revision(id), provider,
            closes.map { QuotedClose(it.first, it.second) }, replaceFrom), CommandSource.SYSTEM)
    private fun rows(id: Long): List<Triple<Long, Long, String>> = sql.query(
        "SELECT effective_at_ms,price_e5,source FROM instrument_price_history WHERE instrument_id=? ORDER BY effective_at_ms,id",
        arrayOf(id)).use { cursor ->
        buildList { while (cursor.moveToNext()) add(Triple(cursor.getLong(0), cursor.getLong(1), cursor.getString(2))) }
    }
    /** This device's switch for every instrument's daily update. */
    private suspend fun dailySwitch(on: Boolean) = db.quotes().saveLocalState(
        (db.quotes().localState() ?: QuoteLocalStateEntity()).copy(auto_enabled = on))
    private fun expect(code: ErrorCode, block: suspend () -> Unit) = runBlocking {
        try { block(); fail("expected $code") } catch (error: DomainException) { assertEquals(code, error.code) }
    }

    @Test fun a_daily_updated_price_cannot_be_set_by_hand_on_the_phone() = runBlocking {
        val (id, position) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        dailySwitch(true)
        val instrument = db.instruments().instrument(id)!!
        // Editing the instrument's price, the detail page's price (even the same one, which would date it now), and a
        // trade's price set as the current one.
        expect(ErrorCode.PRICE_SYNCED) { commands.execute(SaveInstrument(testOperationId(), id, instrument.revision,
            instrument.name, instrument.symbol, instrument.asset_type_id, "USD", 10_100_000)) }
        expect(ErrorCode.PRICE_SYNCED) { commands.execute(UpdateInstrumentPrices(testOperationId(),
            listOf(InstrumentPriceChange(id, instrument.revision, 10_100_000)))) }
        expect(ErrorCode.PRICE_SYNCED) { commands.execute(UpdateInstrumentPrices(testOperationId(),
            listOf(InstrumentPriceChange(id, instrument.revision, instrument.current_price_e5)), recordUnchanged = true)) }
        expect(ErrorCode.PRICE_SYNCED) { commands.execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY,
            e("1"), e("101"), clock.millis(), false, setAsCurrentPrice = true)) }
        // The same trade without the price goes in; so does renaming at the same price.
        commands.execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY, e("1"), e("101"),
            clock.millis(), false))
        commands.execute(SaveInstrument(testOperationId(), id, revision(id), "合成美股基金改名", instrument.symbol,
            instrument.asset_type_id, "USD", instrument.current_price_e5))
        assertEquals(listOf(10_000_000L), rows(id).map { it.second })
        assertTrue(RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!.priceSynced)
    }

    @Test fun a_price_is_locked_only_while_its_own_and_the_devices_switch_are_both_on() = runBlocking {
        val (id, position) = instrument()
        suspend fun refused(block: suspend () -> Unit) = try { block(); false } catch (error: DomainException) {
            assertEquals(ErrorCode.PRICE_SYNCED, error.code)
            true
        }
        for (device in listOf(true, false)) for (own in listOf(true, false)) {
            dailySwitch(device)
            link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = own))
            val locked = device && own
            val case = "device $device, own $own"
            assertEquals(case, locked, RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!.priceSynced)
            assertEquals(case, locked, RoomOverview(db).snapshot().instruments.single().priceSynced)
            fun old() = runBlocking { db.instruments().instrument(id)!! }
            assertEquals(case, locked, refused { commands.execute(UpdateInstrumentPrices(testOperationId(),
                listOf(InstrumentPriceChange(id, old().revision, old().current_price_e5 + 100_000)))) })
            assertEquals(case, locked, refused { commands.execute(SaveInstrument(testOperationId(), id, old().revision,
                old().name, old().symbol, old().asset_type_id, "USD", old().current_price_e5 + 100_000)) })
            assertEquals(case, locked, refused { commands.execute(RecordInvestmentTrade(testOperationId(), position,
                Direction.BUY, e("1"), e("101"), clock.millis(), false, setAsCurrentPrice = true)) })
            // Whatever the device's switch says, the instrument keeps its own setting.
            assertEquals(case, own, db.quotes().link(id)!!.auto_update)
        }
    }

    @Test fun a_price_linked_to_eodhd_alone_is_still_typed_by_hand() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        commands.execute(UpdateInstrumentPrices(testOperationId(), listOf(InstrumentPriceChange(id, revision(id), 10_500_000)),
            recordUnchanged = true))
        assertEquals(10_500_000L, db.instruments().instrument(id)!!.current_price_e5)
        val model = RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!
        assertEquals(InstrumentQuoteLink("SPY.US", null, false), model.quoteLink)
        assertFalse(model.priceSynced)
        assertEquals(PriceSource.MANUAL, model.priceSource)
    }

    @Test fun a_linked_instrument_keeps_its_currency_until_unlinked() = runBlocking {
        // Not held anywhere yet, so only the link locks its currency.
        val id = commands.testInstrument("合成美股基金", "SPY", commands.testType("合成基金"), "USD", e("100"))
        link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        fun save(currency: String) = runBlocking {
            val old = db.instruments().instrument(id)!!
            commands.execute(SaveInstrument(testOperationId(), id, old.revision, old.name, old.symbol, old.asset_type_id,
                currency, old.current_price_e5, currencyPriceConfirmed = true))
        }
        expect(ErrorCode.CURRENCY_LOCKED) { save("HKD") }
        link(id, null)
        save("HKD")
        assertEquals("HKD", db.instruments().instrument(id)!!.currency_code)
        // Once held it stays locked, linked or not.
        commands.execute(CreateInvestmentPosition(testOperationId(), commands.testAccount("合成账户"), id))
        expect(ErrorCode.CURRENCY_LOCKED) { save("USD") }
    }

    @Test fun closes_take_one_row_per_day_and_replace_typed_prices_from_the_day_asked() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        // Typed earlier: one before the span and one inside it.
        db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = id, price_e5 = 9_000_000, currency_code = "USD",
            effective_at_ms = at(day(12, 1), "10:00"), created_at_ms = 1))
        db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = id, price_e5 = 30_000_000, currency_code = "USD",
            effective_at_ms = at(day(12, 3), "09:00"), created_at_ms = 1, source = "TRADE"))
        val generation = db.audit().generation()
        closes(id, EODHD, day(12, 2) to 11_000_000, day(12, 3) to 12_000_000, day(12, 4) to 13_000_000,
            replaceFrom = day(12, 2))
        // The day's earlier close, from either service, gives way.
        closes(id, FINNHUB, day(12, 4) to 13_100_000)
        closes(id, FINNHUB, day(12, 4) to 13_200_000)
        assertEquals(listOf(
            Triple(at(day(12, 1), "10:00"), 9_000_000L, "MANUAL"),
            Triple(at(day(12, 2)), 11_000_000L, "EODHD"),
            Triple(at(day(12, 3)), 12_000_000L, "EODHD"),
            Triple(at(day(12, 4)), 13_200_000L, "FINNHUB")), rows(id))
        // The price typed when the instrument was made, today, was in the span too; the newest close is current now.
        val now = db.instruments().instrument(id)!!
        assertEquals(13_200_000L, now.current_price_e5)
        assertEquals(at(day(12, 4)), now.price_updated_at_ms)
        assertEquals(PriceSource.FINNHUB, RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!.priceSource)
        // Each write moves the data on. The one that replaced typed prices is an event by the app itself; a daily close
        // that only adds or updates its own row leaves neither an event nor a receipt.
        assertEquals(generation + 3, db.audit().generation())
        val events = sql.query("SELECT source,entity_kind FROM audit_events WHERE action='UPDATE' ORDER BY recorded_at_ms")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) } }
        assertEquals(listOf("SYSTEM" to "INSTRUMENT"), events.filter { it.first == "SYSTEM" })
        fun receipts() = sql.query("SELECT COUNT(*) FROM operations WHERE kind LIKE '%CLOSES%'")
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, receipts())
        // Finnhub's first close after a price typed again replaces it, which is kept in the history like any change.
        db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = id, price_e5 = 14_000_000, currency_code = "USD",
            effective_at_ms = at(day(12, 11), "10:00"), created_at_ms = 1))
        closes(id, FINNHUB, day(12, 11) to 13_300_000, replaceFrom = day(12, 11))
        assertEquals(2, receipts())
        assertEquals(13_300_000L, rows(id).last().second)
    }

    @Test fun closes_stay_on_their_trading_day_when_the_time_zone_changes() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        closes(id, EODHD, day(7, 1) to 10_000_000, day(12, 2) to 11_000_000, day(12, 3) to 12_000_000,
            replaceFrom = day(7, 1))
        CloseDates.align(db, zone, clock.millis())
        assertEquals(zone.id, db.quotes().localState()!!.closes_zone)
        assertEquals(listOf(at(day(7, 1)), at(day(12, 2)), at(day(12, 3))), rows(id).map { it.first })

        // In New York each starts there on its own date, in summer and winter time alike, and moves nothing on.
        val generation = db.audit().generation()
        val newYork = ZoneId.of("America/New_York")
        CloseDates.align(db, newYork, clock.millis())
        fun there(epochDay: Long) = CloseDates.startOf(epochDay, newYork)
        assertEquals(listOf(there(day(7, 1)), there(day(12, 2)), there(day(12, 3))), rows(id).map { it.first })
        assertEquals(there(day(12, 3)), db.instruments().instrument(id)!!.price_updated_at_ms)
        assertEquals(generation, db.audit().generation())
        assertEquals(day(12, 3), db.quotes().latestCloseDay(id))

        // A day fetched again there is still the one row, not a second one beside it.
        val away = RoomFinancialCommands(db, Clock.fixed(clock.instant(), newYork))
        away.execute(ApplyQuotedCloses(testOperationId(), id, revision(id), FINNHUB,
            listOf(QuotedClose(day(12, 3), 12_500_000))), CommandSource.SYSTEM)
        assertEquals(listOf(10_000_000L, 11_000_000L, 12_500_000L), rows(id).map { it.second })
        // Stored from a zone the others do not follow yet: all are dated again at the next chance.
        closes(id, FINNHUB, day(12, 4) to 13_000_000)
        assertNull(db.quotes().localState()!!.closes_zone)
        CloseDates.align(db, zone, clock.millis())
        assertEquals(listOf(day(7, 1), day(12, 2), day(12, 3), day(12, 4)).map { at(it) }, rows(id).map { it.first })
    }

    @Test fun a_code_priced_in_another_currency_is_refused() = runBlocking {
        val (id, _) = instrument("0700", "HKD")
        // Finnhub's free quotes are US listings, in dollars.
        expect(ErrorCode.QUOTE_CURRENCY) { link(id, InstrumentQuoteLink(null, "SPY", autoUpdate = false)) }
        expect(ErrorCode.QUOTE_CURRENCY) { link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false, "USD")) }
        assertNull(db.quotes().link(id))
        link(id, InstrumentQuoteLink("0700.HK", null, autoUpdate = false, "HKD"))
        assertEquals(InstrumentQuoteLink("0700.HK", null, false, "HKD"),
            RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!.quoteLink)
        closes(id, EODHD, day(12, 2) to 40_000_000, replaceFrom = day(12, 2))
        // A mismatch that is there all the same, as from an earlier version: its closes are refused, unlinking is not.
        db.quotes().saveLink(db.quotes().link(id)!!.copy(finnhub_symbol = "SPY", eodhd_currency = "CNY"))
        expect(ErrorCode.QUOTE_CURRENCY) { closes(id, EODHD, day(12, 3) to 1) }
        expect(ErrorCode.QUOTE_CURRENCY) { closes(id, FINNHUB, day(12, 3) to 1) }
        assertEquals(listOf(40_000_000L), rows(id).map { it.second })
        link(id, InstrumentQuoteLink("0700.HK", "SPY", autoUpdate = false, "CNY"))
        link(id, null)
        assertNull(db.quotes().link(id))
    }

    @Test fun closes_are_refused_out_of_order_or_for_a_code_no_longer_set() = runBlocking {
        val (id, _) = instrument()
        expect(ErrorCode.STALE_RECORD) { closes(id, EODHD, day(12, 2) to 1) }
        link(id, InstrumentQuoteLink(null, "SPY", autoUpdate = true))
        expect(ErrorCode.STALE_RECORD) { closes(id, EODHD, day(12, 2) to 1) }
        expect(ErrorCode.FORMAT) { closes(id, FINNHUB, day(12, 3) to 1, day(12, 2) to 1) }
        expect(ErrorCode.FORMAT) { closes(id, FINNHUB, day(12, 2) to 0) }
        expect(ErrorCode.FORMAT) { closes(id, FINNHUB, day(12, 2) to 1, replaceFrom = day(12, 3)) }
        expect(ErrorCode.STALE_RECORD) { commands.execute(ApplyQuotedCloses(testOperationId(), id, revision(id) - 1,
            FINNHUB, listOf(QuotedClose(day(12, 2), 1)))) }
        assertEquals(1, rows(id).size)
    }

    @Test fun a_replaced_code_takes_its_prices_and_unlinking_keeps_them() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        closes(id, EODHD, day(12, 2) to 11_000_000, replaceFrom = day(12, 2))
        closes(id, FINNHUB, day(12, 3) to 12_000_000)
        assertEquals(listOf("EODHD", "FINNHUB"), rows(id).map { it.third })
        assertEquals(12_000_000L, db.instruments().instrument(id)!!.current_price_e5)
        // Another Finnhub code: its closes were another instrument's. EODHD's stay, and the newest of them is current.
        link(id, InstrumentQuoteLink("SPY.US", "VOO", autoUpdate = true))
        assertEquals(listOf("EODHD"), rows(id).map { it.third })
        assertEquals(11_000_000L to at(day(12, 2)), db.instruments().instrument(id)!!.let {
            it.current_price_e5 to it.price_updated_at_ms })
        // A code dropped, not replaced, and then no link at all: every price stays.
        link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        link(id, null)
        assertEquals(listOf("EODHD"), rows(id).map { it.third })
        assertNull(db.quotes().link(id))
        assertNull(RoomInstruments(db) { clock.zone }.observeInstrument(id).first()!!.quoteLink)
    }

    @Test fun another_code_linked_after_unlinking_drops_the_old_codes_closes() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        closes(id, EODHD, day(12, 2) to 11_000_000, day(12, 3) to 12_000_000, replaceFrom = day(12, 2))
        // Unlinked and linked to the same code again: its history is still its own.
        link(id, null)
        link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        assertEquals(listOf(11_000_000L, 12_000_000L), rows(id).map { it.second })
        link(id, null)
        // To another code, the two would be mixed: the old one's closes go. The record of fetching starts over with
        // what is left, here nothing.
        link(id, InstrumentQuoteLink("VOO.US", "VOO", autoUpdate = true))
        assertTrue(rows(id).isEmpty())
        assertNull(db.quotes().instrumentState(id)!!.last_close_day)
    }

    @Test fun a_replaced_code_moves_the_last_close_back_to_what_is_left() = runBlocking {
        val (id, _) = instrument()
        link(id, InstrumentQuoteLink("SPY.US", "SPY", autoUpdate = true))
        closes(id, EODHD, day(12, 2) to 11_000_000, replaceFrom = day(12, 2))
        closes(id, FINNHUB, day(12, 4) to 12_000_000)
        db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(id, last_close_day = day(12, 4), last_error = "NOT_FOUND"))
        db.quotes().insertGaps(listOf(QuoteGapEntity(instrument_id = id, from_day = day(12, 3), to_day = day(12, 3),
            status = QuoteGapStatus.PENDING, created_at_ms = 1)))
        link(id, InstrumentQuoteLink("SPY.US", "VOO", autoUpdate = true))
        val state = db.quotes().instrumentState(id)!!
        assertEquals(day(12, 2), state.last_close_day)
        assertNull(state.last_error)
        assertTrue(db.quotes().pendingGaps().isEmpty())
    }

    @Test fun statistics_follow_the_closes_that_replaced_a_typed_price() = runBlocking {
        val (id, position) = instrument()
        sql.execSQL("UPDATE statistics_state SET baseline_at_ms=?,earliest_invalidated_epoch_day=? WHERE id=1",
            arrayOf(at(day(11, 30)), day(11, 30)))
        commands.execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY, e("2"), e("100"),
            at(day(12, 1), "10:00"), false))
        db.statistics().insertPrice(InstrumentPriceEntity(instrument_id = id, price_e5 = 30_000_000, currency_code = "USD",
            effective_at_ms = at(day(12, 3), "09:00"), created_at_ms = 1))
        val statistics = RoomStatistics(db, clock)
        val request = StatisticsRequest(StatisticsMetric.INVESTMENT_VALUE, StatisticsPeriod(StatisticsGranularity.DAILY, 2026, 12))
        fun value(series: StatisticsSeries, epochDay: Long) = requireNotNull(series.points[(epochDay - day(12, 1)).toInt()].value)
        assertEquals(0, BigDecimal("600").compareTo(value(statistics.loadSeries(request), day(12, 3))))

        link(id, InstrumentQuoteLink("SPY.US", null, autoUpdate = false))
        closes(id, EODHD, day(12, 2) to 11_000_000, day(12, 3) to 12_000_000, day(12, 4) to 13_000_000,
            replaceFrom = day(12, 2))
        val series = statistics.loadSeries(request)
        listOf(day(12, 1) to "200", day(12, 2) to "220", day(12, 3) to "240", day(12, 4) to "260", day(12, 5) to "260")
            .forEach { (epochDay, expected) -> assertEquals("$epochDay", 0, BigDecimal(expected).compareTo(value(series, epochDay))) }
    }
}
