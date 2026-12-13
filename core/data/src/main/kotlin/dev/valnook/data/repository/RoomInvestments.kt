package dev.valnook.data.repository

import dev.valnook.domain.quote.PriceSource
import dev.valnook.data.database.*
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.calculation.PriceTrend
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import java.time.ZoneId
import kotlinx.coroutines.flow.map

class RoomInvestments(private val db: ValnookDatabase) : InvestmentRepository {
    override suspend fun tradeMonthPage(positionId: Long, month: LedgerMonth, cursor: TradeCursor?, size: Int) =
        db.trades().monthPage(positionId, month.startMs, month.endMs, cursor?.occurred_at_ms, cursor?.id, size.coerceIn(1,100)).map { it.toModel() }

    override suspend fun instrumentTradeMonthPage(instrumentId: Long, month: LedgerMonth, cursor: TradeCursor?, size: Int) =
        db.trades().instrumentMonthPage(instrumentId, month.startMs, month.endMs, cursor?.occurred_at_ms, cursor?.id,
            size.coerceIn(1, 100)).map { it.toModel() }

    override fun observe_trade(account_id: Long, id: Long) =
        db.trades().observe_trade(account_id, id).map { it?.toModel() }

    override suspend fun get_trade(id: Long): Trade? = db.trades().trade(id)?.takeUnless { it.is_deleted }?.toModel()
    override fun observe_investment(id: Long) = db.positions().investment_detail(id).map { it?.toModel() }
    override fun observe_investments(account_id: Long, limit: Int, section: InvestmentSection) =
        db.positions().accountPositions(account_id, section.name, limit.coerceIn(1, 10000))
            .map { rows -> rows.map { it.toModel() } }
    override fun observe_profit(id: Long) = observe_investment(id).map { it?.let(InvestmentProfitCalculator::fromReadModel) }
    override fun observe_types() = db.instruments().types().map { rows -> rows.map { AssetType(it.id, it.name, it.normalized_name == dev.valnook.domain.model.AssetTypeRules.DEFAULT_KEY) } }
    override fun observe_trade_revision(investment_id: Long) = db.positions().trade_revision(investment_id)
    override fun observeInstrumentTradeRevision(instrumentId: Long) = db.positions().instrumentTradeRevision(instrumentId)
    override fun observeInstrumentDividends(instrumentId: Long) = db.positions().instrumentDividends(instrumentId)
    override suspend fun instrumentTradePage(instrumentId: Long, cursor: TradeCursor?, limit: Int): List<Trade> {
        val size = limit.coerceIn(1, 100)
        val rows = if (cursor == null) db.trades().firstInstrumentTrades(instrumentId, size) else
            db.trades().nextInstrumentTrades(instrumentId, cursor.occurred_at_ms, cursor.id, size)
        return rows.map { it.toModel() }
    }
    override suspend fun trade_page(investment_id: Long, cursor: TradeCursor?, limit: Int): List<Trade> {
        val size = limit.coerceIn(1, 100)
        val rows = if (cursor == null) db.trades().first_trades(investment_id, size) else
            db.trades().next_trades(investment_id, cursor.occurred_at_ms, cursor.id, size)
        return rows.map { it.toModel() }
    }
}

/** [zone] decides which day a price belongs to; read on every change, so it follows the device like the trend's dates. */
class RoomInstruments(private val db: ValnookDatabase, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) : InstrumentRepository {
    override fun observeInstruments() = db.instruments().instruments().map { rows -> rows.map { it.toModel() } }
    override fun observeInstrument(id: Long) = db.instruments().observeInstrument(id).map { it?.toModel() }
    override fun observePriceHistory(instrumentId: Long, limit: Int) = db.statistics().pricesNewestFirst(instrumentId)
        .map { rows -> PriceTrend.lastOfEachDay(rows.map { InstrumentPricePoint(it.effective_at_ms, it.price_e5, priceSource(it.source)) },
            zone(), limit) }
}

/** A stored source name; one this version does not know (from a newer backup) reads as typed by hand. */
internal fun priceSource(name: String): PriceSource = PriceSource.entries.firstOrNull { it.name == name } ?: PriceSource.MANUAL
