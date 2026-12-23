package dev.valnook.data.portability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the tables and columns each archive version contains, so older backups keep restoring. */
class BackupContractTest {
    private fun tables(version: Int) = BackupContract.tablesFor(version).map { it.table }.toSet()
    private fun columns(version: Int, table: String) =
        BackupContract.tablesFor(version).single { it.table == table }.columns.map { it.name }.toSet()

    @Test fun each_version_reads_only_what_it_wrote() {
        // Bill tags and recurring bills came last; versions before 22 have everything else.
        val everyTable = BackupContract.tables.map { it.table }.toSet() - "bill_tags" - "bill_tag_links" -
            "recurring_bills" - "recurring_bill_tags"
        val versionOneExtras = setOf("credit_account_profiles", "account_icon_images", "wallet_cards", "wallet_card_images", "account_groups", "fx_rate_history", "bill_categories", "bill_entries", "bill_attachments", "ai_settings", "instrument_quote_links")
        assertEquals(everyTable - versionOneExtras, tables(1))
        assertTrue("credit_account_profiles" in tables(2) && "account_icon_images" !in tables(3))
        assertTrue("account_icon_images" in tables(4) && "wallet_cards" !in tables(5))
        assertEquals(tables(6), tables(7))
        assertTrue("wallet_cards" in tables(7) && "account_groups" !in tables(7))
        assertEquals(tables(8), tables(9))
        val bills = setOf("bill_categories", "bill_entries", "bill_attachments", "ai_settings", "instrument_quote_links")
        assertEquals(everyTable - "fx_rate_history" - bills, tables(9))
        assertEquals(everyTable - bills, tables(10))
        val links = "instrument_quote_links"
        assertEquals(everyTable - "bill_attachments" - "ai_settings" - links, tables(11))
        assertEquals(tables(11), tables(12))
        assertEquals(everyTable - "ai_settings" - links, tables(13))
        assertEquals(everyTable - links, tables(14))
        assertEquals(everyTable, tables(19))
        assertEquals(everyTable, tables(21))
        assertEquals(everyTable + "bill_tags" + "bill_tag_links", tables(22))
    }

    @Test fun bill_pictures_back_up_as_references_from_version_thirteen() {
        assertTrue("data/bill_attachments.jsonl" !in BackupContract.payloadPathsFor(12))
        assertTrue("data/bill_attachments.jsonl" in BackupContract.payloadPathsFor(13))
        // What this device knows about each file never leaves it.
        assertTrue(BackupContract.tables.none { it.table == "bill_image_files" })
        assertTrue(BackupContract.importOrder.indexOf("bill_attachments") > BackupContract.importOrder.indexOf("bill_entries"))
    }

    @Test fun rate_history_starts_at_version_ten_and_keeps_device_state_out() {
        assertEquals(setOf("base_currency", "quote_currency", "local_date", "source_date", "rate", "fetched_at_ms"),
            columns(10, "fx_rate_history"))
        assertTrue("data/fx_rate_history.jsonl" !in BackupContract.payloadPathsFor(9))
        assertTrue(BackupContract.tables.none { it.table == "fx_local_state" })
        assertTrue(BackupContract.importOrder.indexOf("fx_rate_history") > BackupContract.importOrder.indexOf("fx_rates"))
    }

    @Test fun account_columns_follow_the_version_that_added_them() {
        val base = setOf("id", "name", "note", "created_at_ms", "updated_at_ms", "revision")
        assertEquals(base, columns(2, "savings_accounts"))
        assertEquals(base + "display_order", columns(3, "savings_accounts"))
        assertEquals(base + setOf("display_order", "icon_type", "icon_value"), columns(4, "savings_accounts"))
        val presentation = base + setOf("display_order", "icon_type", "icon_value", "show_deposit_summary", "show_investment_summary")
        assertEquals(presentation, columns(7, "savings_accounts"))
        assertEquals(presentation + "group_id", columns(8, "savings_accounts"))
        assertTrue("face_style" !in columns(6, "wallet_cards") && "face_style" in columns(7, "wallet_cards"))
    }

    @Test fun face_library_columns_start_at_version_nine() {
        val image = setOf("id", "data", "width", "height", "tint")
        assertEquals(image, columns(8, "wallet_card_images"))
        assertEquals(image + setOf("label", "added_at_ms"), columns(9, "wallet_card_images"))
        assertEquals(columns(8, "savings_accounts"), columns(9, "savings_accounts"))
    }

    @Test fun bills_and_favourites_start_at_version_eleven_after_what_they_point_at() {
        assertTrue("is_favorite" !in columns(10, "cash_accounts") && "favorite_order" !in columns(10, "cash_accounts"))
        assertTrue(setOf("is_favorite", "favorite_order").all { it in columns(11, "cash_accounts") })
        val order = BackupContract.importOrder
        listOf("operations", "cash_accounts", "bill_categories").forEach {
            assertTrue(it, order.indexOf(it) in 0 until order.indexOf("bill_entries"))
        }
        assertTrue(order.indexOf("cash_accounts") < order.indexOf("bill_categories"))
        assertTrue("bills-v1" in BackupContract.requiredFeatures)
        assertTrue("account_deleted" !in columns(11, "bill_entries") && "account_deleted" in columns(12, "bill_entries"))
    }

    @Test fun ai_settings_back_up_from_version_fourteen_without_the_key() {
        assertTrue("data/ai_settings.jsonl" !in BackupContract.payloadPathsFor(13))
        assertTrue("data/ai_settings.jsonl" in BackupContract.payloadPathsFor(14))
        assertTrue("ai-settings-v1" in BackupContract.requiredFeatures)
        // The key and check results stay on the device: no column could hold them.
        assertTrue(columns(14, "ai_settings").none { it.contains("key") || it.contains("check") })
        assertTrue(setOf("base_url", "model", "my_rules", "user_nickname", "default_time_minutes").all { it in columns(14, "ai_settings") })
        // The pictures switch came later: an older backup has no such column.
        assertTrue("default_keep_images" !in columns(14, "ai_settings"))
        assertTrue("default_keep_images" in columns(15, "ai_settings"))
    }

    @Test fun the_statement_day_switch_backs_up_from_version_sixteen() {
        assertTrue("statement_day_included" !in columns(15, "credit_account_profiles"))
        assertTrue("statement_day_included" in columns(16, "credit_account_profiles"))
        assertTrue("statement_day" in columns(15, "credit_account_profiles"))
    }

    @Test fun the_default_time_choice_and_the_limit_ratio_back_up_from_version_seventeen() {
        assertTrue("default_time_now" !in columns(16, "ai_settings"))
        assertTrue("default_time_now" in columns(17, "ai_settings"))
        assertTrue("limit_ratio_e8" !in columns(16, "credit_account_profiles"))
        assertTrue("limit_ratio_e8" in columns(17, "credit_account_profiles"))
        assertTrue("statement_day_included" in columns(16, "credit_account_profiles"))
        // A switch and an optional number, as the tables store them.
        val ratio = BackupContract.tablesFor(17).single { it.table == "credit_account_profiles" }.columns.single { it.name == "limit_ratio_e8" }
        assertEquals(PortableKind.LONG, ratio.kind); assertTrue(ratio.nullable)
        val now = BackupContract.tablesFor(17).single { it.table == "ai_settings" }.columns.single { it.name == "default_time_now" }
        assertEquals(PortableKind.BOOLEAN, now.kind); assertFalse(now.nullable)
    }

    @Test fun offshore_yuan_is_listed_from_version_eighteen_with_no_new_tables_or_columns() {
        val all = dev.valnook.domain.model.Currency.supported.map { it.code }.toSet()
        assertEquals(all, BackupContract.currenciesFor(18))
        for (version in 1..17) assertEquals(all - "CNH", BackupContract.currenciesFor(version))
        assertTrue(BackupContract.currenciesFor(0).isEmpty())
        assertTrue(BackupContract.currenciesFor(BackupContract.DATA_SCHEMA_VERSION + 1).isEmpty())
        // Only the currency list changed: the files and columns are those of version 17.
        assertEquals(BackupContract.payloadPathsFor(17), BackupContract.payloadPathsFor(18))
        assertEquals(BackupContract.tablesFor(17), BackupContract.tablesFor(18))
    }

    @Test fun price_sources_and_instrument_codes_back_up_from_version_nineteen() {
        assertTrue("price-sources-v1" in BackupContract.requiredFeatures)
        assertEquals(BackupContract.payloadPathsFor(21), BackupContract.payloadPathsFor(19))
        assertEquals(BackupContract.payloadPathsFor(18) + "data/instrument_quote_links.jsonl",
            BackupContract.payloadPathsFor(19))
        // Older archives have no source column; their prices restore as typed by hand, the column's default.
        assertFalse("price_source" in columns(18, "instrument_price_history"))
        val source = BackupContract.tablesFor(19).single { it.table == "instrument_price_history" }.columns
            .single { it.name == "price_source" }
        assertEquals("source", source.databaseName)
        assertEquals(PortableKind.TEXT, source.kind); assertFalse(source.nullable)
        // The audit trail's own source column is older and stays in every version that has the table.
        for (version in 1..BackupContract.DATA_SCHEMA_VERSION) assertTrue("source" in columns(version, "audit_events"))
        assertEquals(setOf("instrument_id", "eodhd_symbol", "finnhub_symbol", "auto_update", "revision", "updated_at_ms"),
            columns(19, "instrument_quote_links"))
        // Codes restore after the instruments they belong to; this device's fetch record never travels.
        val order = BackupContract.importOrder
        assertTrue(order.indexOf("instruments") < order.indexOf("instrument_quote_links"))
        listOf("quote_local_state", "instrument_quote_state", "quote_gaps").forEach { assertFalse(it in tables(19)) }
    }

    @Test fun the_device_appearance_needs_no_new_file_from_version_twenty_one() {
        assertEquals(BackupContract.payloadPathsFor(20), BackupContract.payloadPathsFor(21))
        assertEquals(BackupContract.tablesFor(20).map { it.path to it.columns }, BackupContract.tablesFor(21).map { it.path to it.columns })
    }

    @Test fun bill_tags_back_up_from_version_twenty_two_around_the_bills() {
        assertEquals(26, BackupContract.DATA_SCHEMA_VERSION)
        assertEquals(23, BackupContract.LEDGER_TIME_ZONE_SINCE)
        assertEquals(24, BackupContract.RECURRING_BILLS_SINCE)
        assertEquals(25, BackupContract.CALENDAR_AND_TEMP_LIMIT_SINCE)
        assertEquals(26, BackupContract.WALLET_PARENT_ACCOUNT_SINCE)
        assertTrue("bill-tags-v1" in BackupContract.requiredFeatures)
        assertTrue("recurring-bills-v1" in BackupContract.requiredFeatures)
        assertEquals(BackupContract.payloadPathsFor(21) + setOf("data/bill_tags.jsonl", "data/bill_tag_links.jsonl"),
            BackupContract.payloadPathsFor(22))
        assertEquals(setOf("id", "name", "normalized_name", "color_key", "sort_order", "hidden", "revision", "created_at_ms",
            "updated_at_ms"), columns(22, "bill_tags"))
        assertEquals(setOf("bill_id", "tag_id"), columns(22, "bill_tag_links"))
        assertEquals(BackupContract.payloadPathsFor(23) + setOf("data/recurring_bills.jsonl", "data/recurring_bill_tags.jsonl"),
            BackupContract.payloadPathsFor(24))
        assertFalse("recurring_id" in columns(23, "bill_entries"))
        assertTrue("recurring_id" in columns(24, "bill_entries"))
        assertTrue("recurring_index" in columns(24, "bill_entries"))
        // Older archives restore with the AI tagging bills switched off; every other AI column stays.
        assertEquals(columns(21, "ai_settings") + "auto_tag", columns(22, "ai_settings"))
        // Tags and recurring bills restore before bills, and links after both.
        val order = BackupContract.importOrder
        assertTrue(order.indexOf("bill_tags") < order.indexOf("recurring_bills"))
        assertTrue(order.indexOf("recurring_bills") < order.indexOf("bill_entries"))
        assertTrue(order.indexOf("bill_entries") < order.indexOf("bill_tag_links"))
        assertTrue(order.indexOf("bill_entries") < order.indexOf("recurring_bill_tags"))
        assertEquals(7, BackupContract.REPORT_FORMAT_VERSION)
        assertFalse("temp_limit_delta_minor" in columns(24, "credit_account_profiles"))
        assertFalse("temp_limit_end_epoch_day" in columns(24, "credit_account_profiles"))
        assertTrue("temp_limit_delta_minor" in columns(25, "credit_account_profiles"))
        assertTrue("temp_limit_end_epoch_day" in columns(25, "credit_account_profiles"))
    }

    @Test fun excel_serial_dates_follow_ledger_zone_across_dst_and_quarter_hour_offsets() {
        val ny = java.time.ZoneId.of("America/New_York")
        // 2026-11-01 05:30Z is 01:30 EDT (UTC-4) before fallback; 06:30Z is 01:30 EST (UTC-5) after fallback.
        val before = java.time.Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val after = java.time.Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
        assertEquals(SpreadsheetWriter.excelDateTimeSerial(before, ny), SpreadsheetWriter.excelDateTimeSerial(after, ny))
        val expectedNy = java.math.BigDecimal.valueOf(
            java.time.LocalDateTime.of(2026, 11, 1, 1, 30).toEpochSecond(java.time.ZoneOffset.UTC))
            .divide(java.math.BigDecimal.valueOf(86_400L), 10, java.math.RoundingMode.HALF_UP)
            .add(java.math.BigDecimal.valueOf(25_569L))
            .stripTrailingZeros().toPlainString()
        assertEquals(expectedNy, SpreadsheetWriter.excelDateTimeSerial(before, ny))

        // Asia/Kathmandu is UTC+05:45: 2026-06-01T00:00:00Z -> 2026-06-01 05:45.
        val ktm = java.time.ZoneId.of("Asia/Kathmandu")
        val utcMidnight = java.time.Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
        val expectedKtm = java.math.BigDecimal.valueOf(
            java.time.LocalDateTime.of(2026, 6, 1, 5, 45).toEpochSecond(java.time.ZoneOffset.UTC))
            .divide(java.math.BigDecimal.valueOf(86_400L), 10, java.math.RoundingMode.HALF_UP)
            .add(java.math.BigDecimal.valueOf(25_569L))
            .stripTrailingZeros().toPlainString()
        assertEquals(expectedKtm, SpreadsheetWriter.excelDateTimeSerial(utcMidnight, ktm))
        assertEquals((java.time.LocalDate.of(2026, 6, 1).toEpochDay() + 25_569L).toString(),
            SpreadsheetWriter.excelDateSerial(java.time.LocalDate.of(2026, 6, 1)))
    }

    @Test fun closes_carry_their_day_and_codes_their_currency_from_version_twenty() {
        // No new files, so archives need no new feature either.
        assertEquals(BackupContract.payloadPathsFor(19), BackupContract.payloadPathsFor(20))
        assertFalse("close_date" in columns(19, "instrument_price_history"))
        val day = BackupContract.tablesFor(20).single { it.table == "instrument_price_history" }.columns
            .single { it.name == "close_date" }
        assertEquals("close_day", day.databaseName)
        assertEquals(PortableKind.LOCAL_DATE, day.kind); assertTrue(day.nullable)
        val currency = BackupContract.tablesFor(20).single { it.table == "instrument_quote_links" }.columns
            .single { it.name == "eodhd_currency" }
        assertEquals(PortableKind.TEXT, currency.kind); assertTrue(currency.nullable)
    }

    @Test fun encrypted_only_entries_are_never_payload_and_leave_the_data_version_alone() {
        assertEquals(setOf("secure/wallet-copies.bin", "secure/ai-key.bin", "secure/wallet-key-file.json",
            "secure/quote-keys.bin"), BackupContract.encryptedOnlyPaths)
        // Outside every version's payload and the plain allowlist, so a plain archive holding one is refused.
        for (version in 1..BackupContract.DATA_SCHEMA_VERSION) {
            assertTrue(BackupContract.payloadPathsFor(version).none { it in BackupContract.encryptedOnlyPaths })
        }
        assertTrue(BackupContract.zipPaths.none { it in BackupContract.encryptedOnlyPaths })
        assertTrue(BackupContract.requiredFeatures.none {
            "secure" in it || "wallet-cop" in it || "ai-key" in it || "quote-key" in it
        })
        // Room for the largest list and block the formats allow, and no more.
        assertEquals(dev.valnook.crypto.WalletCopy.MAX_LIST_BYTES.toLong(),
            SecureEntries.maxBytes(BackupContract.WALLET_COPIES_PATH))
        assertEquals(dev.valnook.crypto.AiKeyBlock.MAX_SIZE.toLong(), SecureEntries.maxBytes(BackupContract.AI_KEY_PATH))
        assertEquals(dev.valnook.crypto.KeyFile.MAX_SIZE.toLong(),
            SecureEntries.maxBytes(BackupContract.WALLET_KEY_FILE_PATH))
        assertEquals(dev.valnook.crypto.QuoteKeysBlock.MAX_SIZE.toLong(),
            SecureEntries.maxBytes(BackupContract.QUOTE_KEYS_PATH))
    }

    @Test fun cloud_connection_tables_stay_out_of_portable_backups() {
        val tables = BackupContract.tables.map { it.table }
        listOf("cloud_backup_state", "cloud_backup_attempts", "cloud_backup_index").forEach {
            org.junit.Assert.assertFalse(it, it in tables)
        }
    }

    @Test fun wallet_cards_carry_bound_account_id_from_version_twenty_six() {
        assertEquals(BackupContract.payloadPathsFor(25), BackupContract.payloadPathsFor(26))
        assertFalse("bound_account_id" in columns(25, "wallet_cards"))
        val col = BackupContract.tablesFor(26).single { it.table == "wallet_cards" }.columns
            .single { it.name == "bound_account_id" }
        assertEquals(PortableKind.LONG, col.kind)
        assertTrue(col.nullable)
    }

    @Test fun unknown_versions_have_no_tables() {
        assertTrue(BackupContract.tablesFor(0).isEmpty())
        assertTrue(BackupContract.tablesFor(BackupContract.DATA_SCHEMA_VERSION + 1).isEmpty())
    }
}
