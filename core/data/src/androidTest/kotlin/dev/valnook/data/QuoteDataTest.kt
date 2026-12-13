package dev.valnook.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.InstrumentQuoteLinkEntity
import dev.valnook.data.database.InstrumentQuoteStateEntity
import dev.valnook.data.database.QuoteGapEntity
import dev.valnook.data.database.QuoteGapStatus
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomDataMaintenance
import dev.valnook.data.repository.RoomInstruments
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.Direction
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.quote.PriceSource
import dev.valnook.domain.repository.RecordInvestmentTrade
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Where recorded prices come from, and this device's price-service tables through clearing the data. */
@RunWith(AndroidJUnit4::class)
class QuoteDataTest {
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val clock = Clock.fixed(Instant.parse("2026-12-11T04:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private fun e(text: String) = DecimalRules.parse_e8(text)

    @Before fun prepare() {
        db = ValnookDatabase.inMemory(ApplicationProvider.getApplicationContext())
        commands = RoomFinancialCommands(db, clock)
    }
    @After fun close() { db.close() }

    @Test fun a_trade_set_as_the_current_price_is_recorded_as_a_trade_price() = runBlocking {
        val account = commands.testAccount("合成账户")
        val type = commands.testType("合成类型")
        val position = commands.testInvestment(account, "合成美股基金", "VOO", type, "USD", 0, e("600"), null)
        val hourLater = Clock.offset(clock, Duration.ofHours(1))
        RoomFinancialCommands(db, hourLater).execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY,
            e("2"), e("648.43"), hourLater.millis(), false, setAsCurrentPrice = true))
        val instrument = db.ledger().investment(position)!!.instrument_id
        val sources = db.openHelper.writableDatabase.query(
            "SELECT source FROM instrument_price_history WHERE instrument_id=? ORDER BY effective_at_ms", arrayOf(instrument)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        // The price typed when the instrument was made, then the trade's.
        assertEquals(listOf(PriceSource.MANUAL.name, PriceSource.TRADE.name), sources)
        // Read back as the day's last price, with where it came from.
        val history = RoomInstruments(db) { clock.zone }.observePriceHistory(instrument, 10).first()
        assertEquals(listOf(PriceSource.TRADE), history.map { it.source })
        assertEquals(64_843_000L, history.single().priceE5)
    }

    @Test fun clearing_data_empties_every_price_service_table() = runBlocking {
        val account = commands.testAccount("合成账户")
        val type = commands.testType("合成类型")
        val instrument = db.positions().investment(
            commands.testInvestment(account, "合成美股基金", "SPY", type, "USD", 0, e("1"), null))!!.instrument_id
        db.quotes().saveLink(InstrumentQuoteLinkEntity(instrument, "SPY.US", "SPY", true, updated_at_ms = 1))
        db.quotes().saveLocalState(QuoteLocalStateEntity(auto_enabled = true, notice_dismissed = true,
            eodhd_key_verified = true, finnhub_key_verified = true, last_checked_day = 20_433))
        db.quotes().saveInstrumentState(InstrumentQuoteStateEntity(instrument, last_close_day = 20_433))
        db.quotes().insertGaps(listOf(QuoteGapEntity(instrument_id = instrument, from_day = 20_430, to_day = 20_431,
            status = QuoteGapStatus.PENDING, created_at_ms = 1)))
        RoomDataMaintenance(db, clock).clearBusinessData()
        assertTrue(db.quotes().links().isEmpty())
        // Back to a first launch: no row, read as the defaults (switch off, notice not dismissed).
        assertNull(db.quotes().localState())
        assertNull(db.quotes().instrumentState(instrument))
        assertTrue(db.quotes().pendingGaps().isEmpty())
    }

    @Test fun a_gap_changes_status_only_while_pending() = runBlocking {
        db.quotes().insertGaps(listOf(
            QuoteGapEntity(instrument_id = 1, from_day = 20_430, to_day = 20_431, status = QuoteGapStatus.PENDING, created_at_ms = 1),
            QuoteGapEntity(instrument_id = 2, from_day = 20_430, to_day = 20_430, status = QuoteGapStatus.PENDING, created_at_ms = 1)))
        val (first, second) = db.quotes().pendingGaps()
        assertEquals(1, db.quotes().setGapStatus(listOf(first.id), QuoteGapStatus.FILLED))
        // Already filled: dismissing both changes only the one still pending.
        assertEquals(1, db.quotes().setGapStatus(listOf(first.id, second.id), QuoteGapStatus.IGNORED))
        assertTrue(db.quotes().pendingGaps().isEmpty())
    }
}
