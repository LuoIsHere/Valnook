package dev.valnook.data

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.database.FxRateEntity
import dev.valnook.data.database.SettingsEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.RoomInstruments
import dev.valnook.data.repository.RoomStatistics
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.calculation.PriceRange
import dev.valnook.domain.calculation.PriceTrend
import dev.valnook.domain.model.Direction
import dev.valnook.domain.model.StatisticsGranularity
import dev.valnook.domain.model.StatisticsMetric
import dev.valnook.domain.model.StatisticsPeriod
import dev.valnook.domain.model.StatisticsRequest
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuotedClose
import dev.valnook.domain.repository.ApplyQuotedCloses
import dev.valnook.domain.repository.CommandSource
import dev.valnook.domain.repository.CreateInvestmentPosition
import dev.valnook.domain.repository.RecordInvestmentTrade
import dev.valnook.domain.repository.SetInstrumentQuoteLink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigDecimal
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The most a paid price service could hand over: thirty instruments with thirty years of daily closes each, about
 * 235 000 rows, stored through the same command a fetched history goes through. The statistics, an account's trend and
 * an instrument's price trend all read these prices, so each is timed with and without the closes
 * (`-e statisticsTiming true`); a backup and restore of the same book is timed with `-e backupTiming true`.
 * Measurements, not checks: the bounds below only catch a run that has clearly gone wrong.
 */
@OptInTest
@LargeTest
class PriceHistoryPerformanceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = Clock.fixed(Instant.parse("2026-10-03T04:00:00Z"), zone)
    private val today = LocalDate.now(clock)
    private val first = today.minusYears(30)
    private val instrumentCount = 30
    private val buys = 10
    private val usdRate = BigDecimal("7.1")

    /** Every weekday before today: the trading days a service gives closes for, holidays aside. */
    private val tradingDays = generateSequence(first) { it.plusDays(1) }.takeWhile { it < today }
        .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }.map { it.toEpochDay() }.toList()

    private class Book(val db: ValnookDatabase, val account: Long, val instruments: List<Long>, val closes: Map<Long, LongArray>)

    private fun usd(index: Int) = index % 2 == 0

    /**
     * One account holding each instrument: a one-unit buy on the first day and every three years after. Even
     * instruments are in USD and update daily, the others in CNY are only linked. No closes are stored yet.
     */
    private suspend fun book(name: String): Book {
        val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name)
            .addCallback(ValnookDatabase.seed).addCallback(ValnookDatabase.defaults).build()
        val start = first.atStartOfDay(zone).toInstant().toEpochMilli()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE statistics_state SET baseline_at_ms=?,earliest_invalidated_epoch_day=? WHERE id=1",
            arrayOf(start, first.toEpochDay()))
        db.overview().insertSettings(SettingsEntity(base_currency = "CNY", revision = 1))
        db.overview().insertRates(listOf(FxRateEntity("USD", "CNY", usdRate.toPlainString(), 1)))
        val commands = RoomFinancialCommands(db, clock)
        val account = commands.testAccount("Synthetic account")
        val type = commands.testType("Synthetic equity")
        val instruments = (1..instrumentCount).map { index ->
            val currency = if (usd(index)) "USD" else "CNY"
            val instrument = commands.testInstrument("Example $index", "SYN$index", type, currency, 10_000_000_000L)
            val position = commands.execute(CreateInvestmentPosition(testOperationId(), account, instrument)).id
            repeat(buys) { k ->
                val at = first.plusYears(3L * k).atTime(LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
                commands.execute(RecordInvestmentTrade(testOperationId(), position, Direction.BUY, 100_000_000L,
                    10_000_000_000L, at, false))
            }
            val revision = db.instruments().instrument(instrument)!!.revision
            commands.execute(SetInstrumentQuoteLink(testOperationId(), instrument, revision, InstrumentQuoteLink(
                if (usd(index)) "SYN$index.US" else "SYN$index.SHG", if (usd(index)) "SYN$index" else null, usd(index))))
            instrument
        }
        // A random walk from 100.00000 for each instrument, one close a trading day.
        val closes = instruments.withIndex().associate { (index, id) ->
            val random = Random(index.toLong())
            var price = 10_000_000.0
            id to LongArray(tradingDays.size) {
                price = (price * (1 + random.nextGaussian() * 0.01)).coerceAtLeast(1_000.0)
                price.toLong()
            }
        }
        return Book(db, account, instruments, closes)
    }

    /** Stores every instrument's closes as one fetched history each; the time each took, in ms. */
    private suspend fun storeCloses(book: Book): List<Long> {
        val commands = RoomFinancialCommands(book.db, clock)
        return book.instruments.map { id ->
            val closes = tradingDays.mapIndexed { index, day -> QuotedClose(day, book.closes.getValue(id)[index]) }
            val revision = book.db.instruments().instrument(id)!!.revision
            ms { commands.execute(ApplyQuotedCloses(testOperationId(), id, revision, QuoteProviderId.EODHD, closes),
                CommandSource.SYSTEM) }
        }
    }

    private suspend fun ms(block: suspend () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    private fun median(values: List<Long>) = values.sorted()[values.size / 2]

    private fun size(db: ValnookDatabase, name: String): Long {
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        return context.getDatabasePath(name).length()
    }

    private fun forget(db: ValnookDatabase) = runBlocking {
        db.statistics().clearCache()
        db.statistics().invalidate(first.toEpochDay())
    }

    private fun daily(month: YearMonth) = StatisticsRequest(StatisticsMetric.TOTAL_ASSETS,
        StatisticsPeriod(StatisticsGranularity.DAILY, month.year, month.monthValue))

    /** What a visit to the statistics costs once anything changed: this month's days, then this year's months. */
    private suspend fun statisticsTimes(db: ValnookDatabase, account: Long, id: Long): JSONObject {
        val statistics = RoomStatistics(db, clock)
        forget(db)
        val (month, heap) = peak { statistics.loadSeries(daily(YearMonth.from(today))) }
        forget(db)
        val year = ms { statistics.loadSeries(StatisticsRequest(StatisticsMetric.TOTAL_ASSETS,
            StatisticsPeriod(StatisticsGranularity.MONTHLY, today.year))) }
        forget(db)
        val rebuild = ms {
            var at = YearMonth.from(today.minusYears(3))
            while (at <= YearMonth.from(today)) { statistics.loadSeries(daily(at)); at = at.plusMonths(1) }
        }
        statistics.loadAccountTrend(account)
        val trend = (1..5).map { ms { statistics.loadAccountTrend(account) } }
        // The instrument's trend as its page draws it: every day's last price, then the range and the thinning.
        val instruments = RoomInstruments(db) { zone }
        val chart = (1..5).map {
            ms {
                val points = instruments.observePriceHistory(id, Int.MAX_VALUE).first().asReversed()
                PriceTrend.sample(PriceTrend.window(points, PriceRange.ALL, clock.millis()).points)
                PriceTrend.sample(PriceTrend.window(points, PriceRange.THREE_YEARS, clock.millis()).points)
            }
        }
        return JSONObject().put("monthColdMs", month).put("monthPeakHeapBytes", heap).put("yearColdMs", year)
            .put("threeYearRebuildMs", rebuild).put("accountTrendMedianMs", median(trend)).put("accountTrendRunsMs", trend.toString())
            .put("instrumentChartMedianMs", median(chart)).put("instrumentChartRunsMs", chart.toString())
    }

    /** Runs [block] while sampling the Java heap every 10 ms; its time in ms and the highest heap seen. */
    private suspend fun peak(block: suspend () -> Unit): Pair<Long, Long> = coroutineScope {
        val running = AtomicBoolean(true)
        val highest = AtomicLong(0)
        val sampler = async(Dispatchers.Default) {
            while (running.get()) {
                val runtime = Runtime.getRuntime()
                highest.accumulateAndGet(runtime.totalMemory() - runtime.freeMemory(), ::maxOf)
                delay(10)
            }
        }
        val elapsed = try { ms(block) } finally { running.set(false); sampler.await() }
        elapsed to highest.get()
    }

    private fun report(key: String, result: JSONObject) {
        Log.i("PriceHistoryPerformance", result.toString())
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString(key, result.toString()) })
    }

    @Test fun thirty_years_of_closes_for_thirty_instruments() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("statisticsTiming") == "true")
        val name = "price-performance-${UUID.randomUUID()}.db"
        val book = book(name)
        try {
            val db = book.db
            val sample = book.instruments.first()
            val sizeBefore = size(db, name)
            val before = statisticsTimes(db, book.account, sample)
            val stored = storeCloses(book)
            val rows = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM instrument_price_history WHERE source='EODHD'")
                .use { it.moveToFirst(); it.getLong(0) }
            assertEquals(instrumentCount.toLong() * tradingDays.size, rows)
            val after = statisticsTimes(db, book.account, sample)
            val sizeAfter = size(db, name)

            // Spot check: a past trading day values each holding at that day's close.
            val index = tradingDays.indexOfLast { it <= today.minusDays(400).toEpochDay() }
            val day = LocalDate.ofEpochDay(tradingDays[index])
            val point = RoomStatistics(db, clock).loadSeries(daily(YearMonth.from(day))).points.single { it.date == day }
            val expected = book.instruments.withIndex().fold(BigDecimal.ZERO) { total, (position, id) ->
                val held = (0 until buys).count { first.plusYears(3L * it) <= day }
                val value = BigDecimal.valueOf(book.closes.getValue(id)[index], 5).multiply(BigDecimal(held))
                total + if (usd(position + 1)) value.multiply(usdRate) else value
            }
            assertEquals(0, expected.compareTo(point.value))

            val result = JSONObject().put("instruments", instrumentCount).put("tradingDays", tradingDays.size)
                .put("closeRows", rows).put("storeHistoryMedianMs", median(stored)).put("storeHistoryMaxMs", stored.max())
                .put("storeHistoryTotalMs", stored.sum()).put("databaseBytesBefore", sizeBefore).put("databaseBytesAfter", sizeAfter)
                .put("heapLimitBytes", Runtime.getRuntime().maxMemory()).put("withoutCloses", before).put("withCloses", after)
            report("price_history_statistics", result)
            assertTrue(result.toString(), after.getLong("monthColdMs") < 60_000)
        } finally {
            book.db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun a_backup_and_restore_of_thirty_years_of_closes() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("backupTiming") == "true")
        val sourceName = "price-backup-source-${UUID.randomUUID()}.db"
        val targetName = "price-backup-target-${UUID.randomUUID()}.db"
        val output = File(context.cacheDir, "price-backup-${UUID.randomUUID()}.val_backup")
        val book = book(sourceName)
        val target = Room.databaseBuilder(context, ValnookDatabase::class.java, targetName)
            .addCallback(ValnookDatabase.seed).build().also { it.openHelper.writableDatabase }
        try {
            storeCloses(book)
            val engine = RoomPortabilityEngine(context, book.db, clock, testBuild())
            val (backupMs, backupPss) = pss {
                withContext(Dispatchers.IO) {
                    FileOutputStream(output).use { engine.createBackup(UUID.randomUUID().toString(), it) {} }
                }
            }
            val targetEngine = RoomPortabilityEngine(context, target, clock, testBuild())
            val (restoreMs, restorePss) = pss {
                val staged = withContext(Dispatchers.IO) { FileInputStream(output).use { targetEngine.prepareRestore(it, output.name) {} } }
                try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
            }
            val count = "SELECT COUNT(*) FROM instrument_price_history"
            val rows = book.db.openHelper.readableDatabase.query(count).use { it.moveToFirst(); it.getLong(0) }
            assertEquals(rows, target.openHelper.readableDatabase.query(count).use { it.moveToFirst(); it.getLong(0) })
            val result = JSONObject().put("priceRows", rows).put("archiveBytes", output.length())
                .put("backupMs", backupMs).put("restoreMs", restoreMs)
                .put("backupPeakPssKib", backupPss).put("restorePeakPssKib", restorePss)
            report("price_history_backup", result)
        } finally {
            book.db.close()
            target.close()
            context.deleteDatabase(sourceName)
            context.deleteDatabase(targetName)
            output.delete()
            context.cacheDir.resolve("valnook-portability").deleteRecursively()
        }
    }

    /** Runs [block] while sampling the process's total PSS every 50 ms; its time in ms and the highest PSS in KiB. */
    private suspend fun pss(block: suspend () -> Unit): Pair<Long, Long> = coroutineScope {
        val running = AtomicBoolean(true)
        val highest = AtomicLong(0)
        val sampler = async(Dispatchers.Default) {
            val memory = Debug.MemoryInfo()
            while (running.get()) {
                Debug.getMemoryInfo(memory)
                highest.accumulateAndGet(memory.totalPss.toLong(), ::maxOf)
                delay(50)
            }
        }
        val elapsed = try { ms(block) } finally { running.set(false); sampler.await() }
        elapsed to highest.get()
    }
}
