package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Adds nullable bound_account_id on wallet_cards referencing savings_accounts(id) ON DELETE SET NULL,
 * mutually exclusive with bound_cash_account_id. Uses SQLiteConnection only.
 */
val MIGRATION_39_40 = object : Migration(39, 40) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "ALTER TABLE `wallet_cards` ADD COLUMN `bound_account_id` INTEGER DEFAULT NULL " +
                "REFERENCES `savings_accounts`(`id`) ON DELETE SET NULL",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_wallet_cards_bound_account_id` ON `wallet_cards` (`bound_account_id`)",
        )
    }
}
