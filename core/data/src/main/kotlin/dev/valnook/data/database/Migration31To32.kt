package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Two new columns, both empty for what is stored so far. AI settings: whether a bill that names only a day takes the
 * current time instead of the fixed default time; off keeps the fixed time. Credit profiles: for a card sharing the
 * limit of a card in another currency, how many units of the source card's currency one unit of this card's currency
 * uses, times 1e8; null for a card with its own limit or sharing in the same currency, which is every card so far.
 */
val MIGRATION_31_32 = object : Migration(31, 32) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `ai_settings` ADD COLUMN `default_time_now` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `credit_account_profiles` ADD COLUMN `limit_ratio_e8` INTEGER")
    }
}
