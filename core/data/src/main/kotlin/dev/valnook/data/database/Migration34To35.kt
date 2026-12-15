package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Closes by trading day, and the currency EODHD prices a code in.
 *
 * A close was dated only by the start of its trading day in the time zone it was fetched in, so another zone moved it
 * to the day before and the same trading day could be stored twice. It gets the day itself, one row per day. The
 * currency of codes linked earlier stays unknown.
 *
 * Written against SQLiteConnection only: Room runs it through the same call with or without a driver.
 */
val MIGRATION_34_35 = object : Migration(34, 35) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE instrument_price_history ADD COLUMN close_day INTEGER")
        connection.execSQL(KEEP_ONE_CLOSE_A_DAY)
        connection.execSQL(FILL_CLOSE_DAYS)
        connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_instrument_price_history_instrument_id_close_day` " +
            "ON `instrument_price_history` (`instrument_id`, `close_day`)")
        connection.execSQL("ALTER TABLE instrument_quote_links ADD COLUMN eodhd_currency TEXT")
        connection.execSQL("ALTER TABLE quote_local_state ADD COLUMN closes_zone TEXT")
    }
}

/**
 * The trading day of a close stored before close_day existed. Each was dated at a local midnight, in a zone nobody
 * recorded. Thirteen hours later it is the same date in UTC for every offset from -10:00 to +13:00, which leaves out
 * only American Samoa, Niue, the Line Islands and, in summer, the Chatham Islands. The remainders make the division
 * round down for days before 1970 too.
 */
private const val DAY_FROM_TIME =
    "((effective_at_ms+46800000-(((effective_at_ms+46800000)%86400000)+86400000)%86400000)/86400000)"
private const val CLOSES = "source IN ('EODHD','FINNHUB')"

/** Of the closes that share a trading day, keeps the latest; first, as the day is unique once [FILL_CLOSE_DAYS] ran. */
internal const val KEEP_ONE_CLOSE_A_DAY = "DELETE FROM instrument_price_history WHERE " + CLOSES + " AND id NOT IN " +
    "(SELECT MAX(id) FROM instrument_price_history WHERE " + CLOSES + " GROUP BY instrument_id," + DAY_FROM_TIME + ")"

/** Gives those closes their trading day. */
internal const val FILL_CLOSE_DAYS = "UPDATE instrument_price_history SET close_day=" + DAY_FROM_TIME + " WHERE " + CLOSES
