package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Adds nullable temporary credit limit columns (temp_limit_delta_minor, temp_limit_end_epoch_day) on
 * credit_account_profiles. Uses SQLiteConnection only.
 */
val MIGRATION_38_39 = object : Migration(38, 39) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `credit_account_profiles` ADD COLUMN `temp_limit_delta_minor` INTEGER")
        connection.execSQL("ALTER TABLE `credit_account_profiles` ADD COLUMN `temp_limit_end_epoch_day` INTEGER")
    }
}
