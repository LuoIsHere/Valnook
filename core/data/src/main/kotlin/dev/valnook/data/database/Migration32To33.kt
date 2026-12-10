package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Offshore renminbi (CNH) becomes a currency of its own, beside onshore CNY. Nothing stored changes: every balance and
 * bill recorded in CNY stays CNY. The row is written out here rather than read from the supported list, so this step
 * stays the same whatever later versions add to that list.
 */
val MIGRATION_32_33 = object : Migration(32, 33) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("INSERT OR IGNORE INTO currencies(code,fraction_digits) VALUES ('CNH',2)")
    }
}
