package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Bill tags: the tags themselves and which bill has which, both starting empty, and the AI setting that lets the AI
 * put existing tags on its drafts (off). The SQL is written out rather than taken from the entities, so this step
 * stays the same whatever later versions change.
 *
 * Written against SQLiteConnection only: Room runs it through the same call with or without a driver.
 */
val MIGRATION_35_36 = object : Migration(35, 36) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `bill_tags` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `name` TEXT NOT NULL, `normalized_name` TEXT NOT NULL, `color_key` TEXT NOT NULL, `sort_order` INTEGER NOT NULL,
            `hidden` INTEGER NOT NULL, `revision` INTEGER NOT NULL, `created_at_ms` INTEGER NOT NULL,
            `updated_at_ms` INTEGER NOT NULL)""")
        connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bill_tags_normalized_name` ON `bill_tags` (`normalized_name`)")
        connection.execSQL("""CREATE TABLE IF NOT EXISTS `bill_tag_links` (`bill_id` INTEGER NOT NULL, `tag_id` INTEGER NOT NULL,
            PRIMARY KEY(`bill_id`, `tag_id`),
            FOREIGN KEY(`bill_id`) REFERENCES `bill_entries`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
            FOREIGN KEY(`tag_id`) REFERENCES `bill_tags`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )""")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_bill_tag_links_tag_id` ON `bill_tag_links` (`tag_id`)")
        connection.execSQL("ALTER TABLE `ai_settings` ADD COLUMN `auto_tag` INTEGER NOT NULL DEFAULT 0")
    }
}
