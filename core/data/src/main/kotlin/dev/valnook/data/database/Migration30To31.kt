package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Bill pictures: which OneDrive picture folder a picture's cloud copy is in. Every copy recorded so far is in the plain
 * folder, which null stands for.
 */
val MIGRATION_30_31 = object : Migration(30, 31) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `bill_image_files` ADD COLUMN `cloud_pool` TEXT")
    }
}
