package dev.valnook.data.quote

import androidx.room.withTransaction
import dev.valnook.data.database.QuoteLocalStateEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.transaction.InstrumentCommandHandler
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Closes belong to a trading day, while everything else about prices goes by time. Each close is therefore dated at the
 * start of its day in the device's time zone, and dated again when that zone is another one: after travelling, or when
 * a backup from another device was restored.
 */
object CloseDates {
    /** When [epochDay] starts in [zone]. */
    fun startOf(epochDay: Long, zone: ZoneId): Long =
        LocalDate.ofEpochDay(epochDay).atStartOfDay(zone).toInstant().toEpochMilli()

    /**
     * Dates every close in [zone], unless that is the zone they were last dated in. Current prices follow, as another
     * price can be the newest now, and the statistics are worked out again. The data's generation stays: nothing that
     * anyone entered or fetched has changed.
     */
    suspend fun align(db: ValnookDatabase, zone: ZoneId, now: Long) = db.withTransaction {
        val state = db.quotes().localState()
        if (state?.closes_zone == zone.id) return@withTransaction
        val days = db.quotes().allCloseDays()
        if (days.isEmpty() && state == null) return@withTransaction
        val moved = spans(days, zone).sumOf { db.quotes().dateCloses(it.from, it.to, it.offsetMs) }
        db.quotes().instrumentsWithCloses().forEach { InstrumentCommandHandler.followNewestPrice(db, it, now) }
        if (moved > 0) db.statistics().state()?.let { statistics ->
            db.statistics().invalidate(Instant.ofEpochMilli(statistics.baseline_at_ms).atZone(zone).toLocalDate().toEpochDay())
        }
        db.quotes().saveLocalState((state ?: QuoteLocalStateEntity()).copy(closes_zone = zone.id))
    }

    private class Span(val from: Long, val to: Long, val offsetMs: Long)

    /** [days], in order, as spans that start at one offset from UTC: one a year or two, so few statements date them. */
    private fun spans(days: List<Long>, zone: ZoneId): List<Span> = buildList {
        for (day in days) {
            val offset = day * DAY_MS - startOf(day, zone)
            val last = lastOrNull()
            if (last?.offsetMs == offset) set(lastIndex, Span(last.from, day, offset)) else add(Span(day, day, offset))
        }
    }

    private const val DAY_MS = 86_400_000L
}
