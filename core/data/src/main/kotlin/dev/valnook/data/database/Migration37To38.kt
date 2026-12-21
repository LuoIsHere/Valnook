package dev.valnook.data.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Adds recurring_bills, recurring_bill_tags, and nullable source columns (recurring_id, recurring_index) on
 * bill_entries with a unique index. Uses SQLiteConnection only.
 */
val MIGRATION_37_38 = object : Migration(37, 38) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            """CREATE TABLE IF NOT EXISTS `recurring_bills` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `uid` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `type` TEXT NOT NULL,
                `amount_minor` INTEGER NOT NULL,
                `currency_code` TEXT NOT NULL,
                `cash_account_id` INTEGER,
                `to_cash_account_id` INTEGER,
                `transfer_kind` TEXT,
                `counterparty` TEXT NOT NULL,
                `category_id` INTEGER,
                `sub_category_id` INTEGER,
                `note` TEXT NOT NULL,
                `count_in_stats` INTEGER NOT NULL,
                `reimbursable` INTEGER NOT NULL,
                `repeat_unit` TEXT NOT NULL,
                `repeat_every` INTEGER NOT NULL,
                `anchor_epoch_day` INTEGER NOT NULL,
                `month_end` INTEGER NOT NULL,
                `time_minutes` INTEGER NOT NULL,
                `end_epoch_day` INTEGER,
                `end_count` INTEGER,
                `next_index` INTEGER NOT NULL,
                `next_due_epoch_day` INTEGER,
                `state` TEXT NOT NULL,
                `pause_reason` TEXT,
                `last_error` TEXT,
                `revision` INTEGER NOT NULL,
                `created_at_ms` INTEGER NOT NULL,
                `updated_at_ms` INTEGER NOT NULL,
                FOREIGN KEY(`currency_code`) REFERENCES `currencies`(`code`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
                FOREIGN KEY(`cash_account_id`) REFERENCES `cash_accounts`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
                FOREIGN KEY(`to_cash_account_id`) REFERENCES `cash_accounts`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
                FOREIGN KEY(`category_id`) REFERENCES `bill_categories`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
                FOREIGN KEY(`sub_category_id`) REFERENCES `bill_categories`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )""",
        )
        connection.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_recurring_bills_uid` ON `recurring_bills` (`uid`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bills_currency_code` ON `recurring_bills` (`currency_code`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bills_cash_account_id` ON `recurring_bills` (`cash_account_id`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bills_to_cash_account_id` ON `recurring_bills` (`to_cash_account_id`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bills_category_id` ON `recurring_bills` (`category_id`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bills_sub_category_id` ON `recurring_bills` (`sub_category_id`)",
        )
        connection.execSQL(
            """CREATE INDEX IF NOT EXISTS `index_recurring_bills_state_next_due_epoch_day`
                ON `recurring_bills` (`state`, `next_due_epoch_day`)""",
        )
        connection.execSQL(
            """CREATE TABLE IF NOT EXISTS `recurring_bill_tags` (
                `recurring_id` INTEGER NOT NULL,
                `tag_id` INTEGER NOT NULL,
                PRIMARY KEY(`recurring_id`, `tag_id`),
                FOREIGN KEY(`recurring_id`) REFERENCES `recurring_bills`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT ,
                FOREIGN KEY(`tag_id`) REFERENCES `bill_tags`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )""",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_recurring_bill_tags_tag_id` ON `recurring_bill_tags` (`tag_id`)",
        )
        connection.execSQL(
            """ALTER TABLE `bill_entries` ADD COLUMN `recurring_id` INTEGER
                REFERENCES `recurring_bills`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT""",
        )
        connection.execSQL("ALTER TABLE `bill_entries` ADD COLUMN `recurring_index` INTEGER")
        connection.execSQL(
            """CREATE UNIQUE INDEX IF NOT EXISTS `index_bill_entries_recurring_id_recurring_index`
                ON `bill_entries` (`recurring_id`, `recurring_index`)""",
        )
    }
}
