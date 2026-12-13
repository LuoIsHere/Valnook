package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Prices from the price services. Every recorded price gets a source; those already stored were typed or came from
 * trades before the difference was kept, and all read as MANUAL. Four tables start empty: the backed-up codes of each
 * instrument at the services, and three of this device's own (the switch and daily record, each instrument's last
 * close, and the days possibly missing). The SQL is written out rather than taken from the entities, so this step
 * stays the same whatever later versions change.
 *
 * Written against SQLiteConnection only: Room runs it through the same call with or without a driver.
 */
val MIGRATION_33_34 = object : Migration(33, 34) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE instrument_price_history ADD COLUMN source TEXT NOT NULL DEFAULT 'MANUAL'")
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `instrument_quote_links` (`instrument_id` INTEGER NOT NULL,
            `eodhd_symbol` TEXT, `finnhub_symbol` TEXT, `auto_update` INTEGER NOT NULL, `revision` INTEGER NOT NULL,
            `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`instrument_id`), FOREIGN KEY(`instrument_id`)
            REFERENCES `instruments`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )""")
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `quote_local_state` (`id` INTEGER NOT NULL,
            `auto_enabled` INTEGER NOT NULL DEFAULT 0, `notice_dismissed` INTEGER NOT NULL DEFAULT 0,
            `eodhd_key_verified` INTEGER NOT NULL DEFAULT 0, `finnhub_key_verified` INTEGER NOT NULL DEFAULT 0,
            `last_checked_day` INTEGER, `last_run_at_ms` INTEGER, `last_error` TEXT, PRIMARY KEY(`id`))""")
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `instrument_quote_state` (`instrument_id` INTEGER NOT NULL,
            `last_close_day` INTEGER, `last_checked_at_ms` INTEGER, `last_error` TEXT, PRIMARY KEY(`instrument_id`))""")
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `quote_gaps` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `instrument_id` INTEGER NOT NULL, `from_day` INTEGER NOT NULL, `to_day` INTEGER NOT NULL,
            `status` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL)""")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_quote_gaps_status_instrument_id` ON `quote_gaps` (`status`, `instrument_id`)")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_quote_gaps_instrument_id` ON `quote_gaps` (`instrument_id`)")
    }
}
