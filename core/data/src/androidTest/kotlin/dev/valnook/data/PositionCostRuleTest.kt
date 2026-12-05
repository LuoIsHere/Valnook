package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.*
import dev.valnook.data.portability.*
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.model.Direction
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.repository.RecordInvestmentTrade
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Cost rule 5 books purchases at the unrounded quantity x price; a restore re-derives costs of rule 4 backups. */
@RunWith(AndroidJUnit4::class)
class PositionCostRuleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-10-13T12:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private lateinit var db: ValnookDatabase

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()
    }
    @After fun close() { db.close() }

    private fun e8(value: String) = DecimalRules.parse_e8(value)

    @Test fun recorded_purchase_keeps_execution_price_as_average_cost() = runBlocking {
        val commands = RoomFinancialCommands(db, clock)
        val position = commands.testInvestment(commands.testAccount("Cost"), "基金", "FUND", commands.testType(),
            "CNY", e8("2.309"), e8("69.294"), e8("69.294"))
        val row = requireNotNull(db.positions().investment(position))
        assertEquals("159.999846", row.remaining_cost)
        assertEquals(InvestmentProfitCalculator.ALGORITHM_VERSION, row.algorithm_version)
        val profit = InvestmentProfitCalculator.fromReadModel(RoomOverview(db).snapshot().positions.single { it.id == position })
        assertEquals(0, BigDecimal("69.294").compareTo(profit.average_cost))
        assertEquals(0, BigDecimal.ZERO.compareTo(profit.unrealized))
    }

    @Test fun rule_four_backup_restores_with_rederived_costs_and_rejects_wrong_declarations() = runBlocking {
        val commands = RoomFinancialCommands(db, clock)
        val account = commands.testAccount("Restore"); val type = commands.testType()
        val holding = commands.testInvestment(account, "持仓", "HOLD", type, "CNY", e8("2.309"), e8("69.294"), e8("69.294"))
        val closed = commands.testInvestment(account, "已清仓", "DONE", type, "CNY", e8("1"), e8("0.333"), e8("0.333"))
        commands.execute(RecordInvestmentTrade(testOperationId(), closed, Direction.SELL, e8("1"), e8("0.333"),
            clock.millis(), false))
        val engine = RoomPortabilityEngine(context, db, clock,
            AppBuildInfo("valnook", "0.0.17", 17, "20261013.1", "test", DATABASE_SCHEMA_VERSION))
        val output = ByteArrayOutputStream(); engine.createBackup(UUID.randomUUID().toString(), output) {}
        val ruleFour = mapOf(holding to ("160" to "0"), closed to ("0" to "0"))
        commands.execute(RecordInvestmentTrade(testOperationId(), holding, Direction.SELL, e8("1"), e8("70"),
            clock.millis(), false))

        restore(engine, rewrite(output.toByteArray(), 4, ruleFour))
        val restoredHolding = requireNotNull(db.positions().investment(holding))
        assertEquals("159.999846", restoredHolding.remaining_cost); assertEquals("0", restoredHolding.realized_profit)
        assertEquals(e8("2.309"), restoredHolding.holding_quantity_e8)
        assertEquals(InvestmentProfitCalculator.ALGORITHM_VERSION, restoredHolding.algorithm_version)
        val restoredClosed = requireNotNull(db.positions().investment(closed))
        assertEquals("0", restoredClosed.remaining_cost); assertEquals("-0.003", restoredClosed.realized_profit)

        val before = db.positions().investment(holding)
        // Rule 4 declarations must still match rule 4, and unknown rules stay incompatible.
        expectPortabilityError(PortabilityErrorCode.SUMMARY_MISMATCH){ restore(engine, rewrite(output.toByteArray(), 4, emptyMap())) }
        expectPortabilityError(PortabilityErrorCode.INCOMPATIBLE_VERSION){ restore(engine, rewrite(output.toByteArray(), 3, ruleFour)) }
        assertEquals(before, db.positions().investment(holding))
    }

    private suspend fun restore(engine: RoomPortabilityEngine, bytes: ByteArray) {
        val staged = engine.prepareRestore(ByteArrayInputStream(bytes), "test.val_backup") {}
        try { engine.commitRestore(staged) {} } finally { engine.close(staged) }
    }

    /** Re-labels the archive with [rule] and replaces declared costs, keeping hashes consistent. */
    private fun rewrite(bytes: ByteArray, rule: Int, costs: Map<Long, Pair<String, String>>): ByteArray =
        rewriteArchive(bytes) { files, manifest ->
            files.rewriteJsonl("data/opening_positions.jsonl") { row ->
                row.put("algorithm_version", rule.toString())
                costs[row.getString("id").toLong()]?.let { (remaining, realized) ->
                    row.put("remaining_cost", remaining); row.put("realized_profit", realized)
                }
            }
            manifest.getJSONObject("rules").put("positionCost", rule)
        }
}
