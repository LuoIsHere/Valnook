package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Adds the ledger time zone column to app_settings, starting empty so session binding fills it from the device zone.
 *
 * Written against SQLiteConnection only: Room runs it through the same call with or without a driver.
 */
val MIGRATION_36_37 = object : Migration(36, 37) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `app_settings` ADD COLUMN `ledger_time_zone` TEXT NOT NULL DEFAULT ''")
    }
}
