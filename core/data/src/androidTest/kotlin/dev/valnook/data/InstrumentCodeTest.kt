package dev.valnook.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.InstrumentEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** When an instrument's code must be given and when it can still change. Synthetic instruments only. */
@RunWith(AndroidJUnit4::class)
class InstrumentCodeTest {
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val clock = Clock.fixed(Instant.parse("2026-12-12T04:00:00Z"), ZoneOffset.UTC)
    private fun e(text: String) = DecimalRules.parse_e8(text)

    @Before fun prepare() {
        db = ValnookDatabase.inMemory(ApplicationProvider.getApplicationContext())
        commands = RoomFinancialCommands(db, clock)
        runBlocking { RoomSettings(db, clock).applyChange(SaveFinancialSettings(0, Currency.of("CNY"), emptyList())) }
    }
    @After fun close() { db.close() }

    private suspend fun stored(id: Long) = db.instruments().instrument(id)!!
    private fun expect(code: ErrorCode, block: suspend () -> Unit) = runBlocking {
        try { block(); fail("expected $code") } catch (error: DomainException) { assertEquals(code, error.code) }
    }

    /** One saved before codes were required, as an older version or its backup left it. */
    private suspend fun withoutCode(): Long {
        val type = commands.testType("合成类别")
        return db.instruments().insertInstrument(InstrumentEntity(asset_type_id = type, name = "合成基金", symbol = "",
            currency_code = "CNY", current_price_e5 = 100_000, currency_locked = false, revision = 1,
            price_updated_at_ms = 1, created_at_ms = 1, updated_at_ms = 1))
    }

    /** Saves the instrument as the editor does, with only its code and price given. */
    private suspend fun save(id: Long, symbol: String, priceE5: Long? = null) {
        val old = stored(id)
        commands.execute(SaveInstrument(testOperationId(), id, old.revision, old.name, symbol, old.asset_type_id,
            old.currency_code, priceE5 ?: old.current_price_e5))
    }

    private suspend fun trade(id: Long) {
        val position = commands.execute(CreateInvestmentPosition(testOperationId(), commands.testAccount("合成账户"), id)).id
        commands.execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY, e("1"), e("1"), clock.millis(), false))
    }

    @Test fun a_new_instrument_needs_a_code() = runBlocking {
        val type = commands.testType("合成类别")
        expect(ErrorCode.SYMBOL_REQUIRED) { commands.testInstrument("合成基金", " ", type, "CNY", e("1")) }
        val id = commands.testInstrument("合成基金", " SYN ", type, "CNY", e("1"))
        assertEquals("SYN", stored(id).symbol)
        // Once given it can change until the first trade, but not be taken away.
        expect(ErrorCode.SYMBOL_REQUIRED) { save(id, "") }
        save(id, "SYN2")
        trade(id)
        expect(ErrorCode.SYMBOL_LOCKED) { save(id, "SYN3") }
        expect(ErrorCode.SYMBOL_REQUIRED) { save(id, "") }
        assertEquals("SYN2", stored(id).symbol)
    }

    @Test fun a_code_missing_since_before_the_first_trade_can_be_given_once() = runBlocking {
        val id = withoutCode()
        trade(id)
        assertTrue(stored(id).symbol_locked)
        save(id, "SYN")
        assertEquals("SYN", stored(id).symbol)
        expect(ErrorCode.SYMBOL_LOCKED) { save(id, "SYN2") }
    }

    @Test fun without_a_code_trades_and_prices_still_go_in() = runBlocking {
        val id = withoutCode()
        trade(id)
        commands.execute(UpdateInstrumentPrices(testOperationId(),
            listOf(InstrumentPriceChange(id, stored(id).revision, 120_000))))
        assertEquals(120_000L, stored(id).current_price_e5)
        assertEquals("", stored(id).symbol)
    }

    @Test fun codes_may_repeat() = runBlocking {
        // One code can name different things on different markets, so the pages only ask about it.
        val type = commands.testType("合成类别")
        val first = commands.testInstrument("合成股票", "SYN", type, "CNY", e("1"))
        val second = commands.testInstrument("合成基金", "SYN", type, "CNY", e("1"))
        assertNotEquals(first, second)
    }
}
