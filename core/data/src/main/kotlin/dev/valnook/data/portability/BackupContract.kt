package dev.valnook.data.portability

import dev.valnook.data.database.STATISTICS_RULE_VERSION
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.model.Currency

data class AppBuildInfo(
    val applicationFamily: String,
    val appVersion: String,
    val appVersionCode: Long,
    val internalBuildRevision: String,
    val internalBuildLabel: String,
    val databaseSchemaVersion: Int
)

data class BackupReadLimits(
    val maxArchiveBytes: Long = 256L * 1024L * 1024L,
    val maxExpandedBytes: Long = 1024L * 1024L * 1024L,
    val maxPayloadBytes: Long = 512L * 1024L * 1024L,
    val maxManifestBytes: Long = 1024L * 1024L,
    val maxJsonLineBytes: Int = 1024 * 1024,
    val maxRecords: Long = 2_000_000L,
    val maxJsonDepth: Int = 32,
    val maxEntries: Int = 64
)

enum class PortableKind { LONG, TEXT, BOOLEAN, LOCAL_DATE, BLOB }

data class PortableColumn(
    val name: String,
    val kind: PortableKind,
    val nullable: Boolean = false,
    val databaseName: String = name
)

data class PortableTable(
    val path: String,
    val table: String,
    val columns: List<PortableColumn>,
    val orderBy: String
) {
    val selectList: String = columns.joinToString(",") { column ->
        if (column.name == column.databaseName) column.databaseName
        else "${column.databaseName} AS ${column.name}"
    }
    val databaseColumns: List<String> = columns.map { it.databaseName }
}

internal object BackupContract {
    const val FORMAT = "valnook-backup"
    const val FORMAT_VERSION = 1
    /** Cloud metadata only: the archive is encrypted. The ZIP inside still has [FORMAT_VERSION]. */
    const val ENCRYPTED_FORMAT_VERSION = 2
    const val DATA_SCHEMA_VERSION = dev.valnook.domain.portability.BACKUP_DATA_SCHEMA_VERSION
    const val LEDGER_TIME_ZONE_SINCE = 23
    const val RECURRING_BILLS_SINCE = 24
    const val CALENDAR_AND_TEMP_LIMIT_SINCE = 25
    const val WALLET_PARENT_ACCOUNT_SINCE = 26
    // 3: rate rows carry their source (automatic or manual) and data date.
    // 4: a sheet of bills.
    // 5: the bills sheet ends with each bill's tags.
    // 6: time columns split into adjacent ledger time zone (Excel numeric) and UTC (ISO text) columns.
    // 7: a sheet of recurring bills, and two recurring source columns at the end of the bills sheet.
    const val REPORT_FORMAT_VERSION = 7
    const val POSITION_COST_RULE = InvestmentProfitCalculator.ALGORITHM_VERSION
    /** Rule 4 booked purchases at the rounded cash amount; restore re-derives such positions under the current rule. */
    val RESTORABLE_POSITION_COST_RULES = 4..POSITION_COST_RULE
    const val DEPOSIT_INTEREST_RULE = 1
    const val HISTORICAL_VALUATION_RULE = STATISTICS_RULE_VERSION
    /** Older rules only differ in derived statistics, which restore always rebuilds. */
    val RESTORABLE_HISTORICAL_VALUATION_RULES = dev.valnook.data.database.MIN_RESTORABLE_STATISTICS_RULE_VERSION..STATISTICS_RULE_VERSION

    val requiredFeatures = listOf("audit-v1", "overwrite-restore-v1", "portable-model-v1", "credit-accounts-v1",
        "account-order-v1", "account-icons-v1", "account-presentation-v1", "wallet-cards-v1", "wallet-face-style-v1",
        "account-groups-v1", "wallet-face-library-v1", "fx-rate-history-v1", "bills-v1", "bill-images-v1",
        "ai-settings-v1", "price-sources-v1", "bill-tags-v1", "recurring-bills-v1")

    private fun long(name: String, nullable: Boolean = false) = PortableColumn(name, PortableKind.LONG, nullable)
    private fun text(name: String, nullable: Boolean = false) = PortableColumn(name, PortableKind.TEXT, nullable)
    private fun bool(name: String) = PortableColumn(name, PortableKind.BOOLEAN)
    private fun localDate(name: String, databaseName: String) =
        PortableColumn(name, PortableKind.LOCAL_DATE, databaseName = databaseName)

    // SECURITY: Explicit public-data allowlist only, never an enumeration of all tables. Never add
    // local_wallet_identity, encrypted vault files, card numbers, expiry, CVV1/2, back/edge colors or private warning
    // preferences to any table, payload or export contract. Card backs leave the device only as passphrase copies in
    // an encrypted archive (see encryptedOnlyPaths); a plain archive, the workbook and the web admin never hold them.
    val tables = listOf(
        PortableTable("data/wallet_card_images.jsonl", "wallet_card_images", listOf(text("id"), PortableColumn("data", PortableKind.BLOB), long("width"), long("height"), long("tint"), text("label"), long("added_at_ms")), "id"),
        PortableTable(
            "data/wallet_cards.jsonl",
            "wallet_cards",
            listOf(
                long("id"), text("name"), text("image_key", true), long("bound_cash_account_id", true),
                long("display_order"), long("created_at_ms"), long("updated_at_ms"), long("revision"),
                bool("binding_lost"), text("face_style", true), long("bound_account_id", true),
            ),
            "display_order,id",
        ),
        PortableTable("data/account_icon_images.jsonl", "account_icon_images", listOf(
            text("id"), PortableColumn("data", PortableKind.BLOB)), "id"),
        PortableTable("data/account_groups.jsonl", "account_groups", listOf(
            long("id"), text("name"), long("display_order"), bool("collapsed"), long("created_at_ms"), long("updated_at_ms")
        ), "display_order,id"),
        PortableTable("data/accounts.jsonl", "savings_accounts", listOf(
            long("id"), text("name"), text("note"), long("created_at_ms"), long("updated_at_ms"), long("revision"), long("display_order"), text("icon_type"), text("icon_value"), bool("show_deposit_summary"), bool("show_investment_summary"), long("group_id")
        ), "id"),
        PortableTable("data/cash_accounts.jsonl", "cash_accounts", listOf(
            long("savings_account_id"), text("currency_code"), long("balance_minor"), long("revision"),
            long("updated_at_ms"), long("id"), text("name"), text("note"), bool("currency_locked"), long("created_at_ms"), long("display_order"), bool("include_in_available_cash"), bool("show_on_accounts_page"),
            bool("is_favorite"), long("favorite_order")
        ), "savings_account_id,id"),
        PortableTable("data/credit_account_profiles.jsonl", "credit_account_profiles", listOf(
            long("account_id"), long("credit_limit_minor", true), long("statement_day"),
            text("due_rule_type"), long("due_rule_value"), long("limit_source_account_id", true),
            bool("statement_day_included"), long("limit_ratio_e8", true),
            long("temp_limit_delta_minor", true), long("temp_limit_end_epoch_day", true)
        ), "account_id"),
        PortableTable("data/operation_receipts.jsonl", "operations", listOf(
            text("operation_id"), text("kind"), text("request_fingerprint"), text("result_kind", true),
            long("result_id", true), long("created_at_ms")
        ), "created_at_ms,operation_id"),
        PortableTable("data/cash_entries.jsonl", "cash_entries", listOf(
            long("id"), text("original_operation_id"), long("savings_account_id"), text("currency_code"),
            long("cash_account_id"), text("source_kind"), long("source_id", true), long("delta_minor"),
            long("occurred_at_ms"), text("note"), long("revision"), bool("is_deleted"),
            long("created_at_ms"), long("updated_at_ms")
        ), "occurred_at_ms,id"),
        PortableTable("data/cash_movements.jsonl", "cash_movements", listOf(
            long("id"), text("operation_id"), long("savings_account_id"), text("currency_code"),
            long("cash_account_id"), text("reason"), long("delta_minor"), long("balance_before_minor"),
            long("balance_after_minor"), long("created_at_ms")
        ), "created_at_ms,id"),
        // Parents before their subcategories, so each row's parent is already there when it is read back.
        PortableTable("data/bill_categories.jsonl", "bill_categories", listOf(
            long("id"), text("kind"), long("parent_id", true), text("builtin_key", true), text("custom_name", true),
            text("icon_key"), text("color_key"), long("sort_order"), bool("hidden"), long("last_cash_account_id", true),
            long("revision"), long("created_at_ms"), long("updated_at_ms")
        ), "parent_id IS NOT NULL,id"),
        PortableTable("data/bill_tags.jsonl", "bill_tags", listOf(
            long("id"), text("name"), text("normalized_name"), text("color_key"), long("sort_order"), bool("hidden"),
            long("revision"), long("created_at_ms"), long("updated_at_ms")
        ), "id"),
        PortableTable("data/recurring_bills.jsonl", "recurring_bills", listOf(
            long("id"), text("uid"), text("name"), text("type"), long("amount_minor"), text("currency_code"),
            long("cash_account_id", true), long("to_cash_account_id", true), text("transfer_kind", true),
            text("counterparty"), long("category_id", true), long("sub_category_id", true), text("note"),
            bool("count_in_stats"), bool("reimbursable"), text("repeat_unit"), long("repeat_every"),
            localDate("anchor_date", "anchor_epoch_day"), bool("month_end"), long("time_minutes"),
            PortableColumn("end_date", PortableKind.LOCAL_DATE, nullable = true, databaseName = "end_epoch_day"),
            long("end_count", true), long("next_index"),
            PortableColumn("next_due_date", PortableKind.LOCAL_DATE, nullable = true, databaseName = "next_due_epoch_day"),
            text("state"), text("pause_reason", true), text("last_error", true),
            long("revision"), long("created_at_ms"), long("updated_at_ms")
        ), "id"),
        PortableTable("data/recurring_bill_tags.jsonl", "recurring_bill_tags", listOf(
            long("recurring_id"), long("tag_id")
        ), "recurring_id,tag_id"),
        // A refund or reimbursement always comes after the bill it belongs to.
        PortableTable("data/bill_entries.jsonl", "bill_entries", listOf(
            long("id"), text("operation_id"), text("type"), long("occurred_at_ms"), long("amount_minor"),
            text("currency_code"), long("discount_minor"), long("cash_account_id", true), text("account_currency_code"),
            long("account_amount_minor"), text("rate"), text("rate_source"), text("transfer_kind", true),
            long("to_cash_account_id", true), text("to_currency_code", true), long("to_amount_minor", true),
            long("fee_minor"), text("counterparty"), long("category_id", true), long("sub_category_id", true),
            bool("count_in_stats"), bool("reimbursable"), text("reimburse_state"), long("parent_id", true),
            text("batch_id", true), text("note"), long("revision"), bool("is_deleted"), long("created_at_ms"),
            long("updated_at_ms"), bool("account_deleted"), long("recurring_id", true), long("recurring_index", true)
        ), "id"),
        // Which bill holds which picture; the picture files themselves are never in an archive.
        PortableTable("data/bill_attachments.jsonl", "bill_attachments", listOf(
            long("id"), long("bill_id"), text("image_key"), long("byte_size"), long("width"), long("height"),
            long("sort_order"), long("created_at_ms")
        ), "bill_id,sort_order"),
        // Which bill has which tag; refunds and reimbursements have none of their own.
        PortableTable("data/bill_tag_links.jsonl", "bill_tag_links", listOf(
            long("bill_id"), long("tag_id")
        ), "bill_id,tag_id"),
        // The AI settings; the key, check results and conversations stay on the device and are never here.
        PortableTable("data/ai_settings.jsonl", "ai_settings", listOf(
            long("id"), text("preset_id", true), text("base_url"), text("model"), text("extra_params"),
            text("thinking_off_params"), text("thinking_on_params"), bool("enabled"), bool("bill_chat"), bool("share_text"),
            bool("share_image"), bool("query_enabled"), bool("thinking"), bool("chat"), bool("send_habits"),
            long("default_time_minutes"), long("default_cash_account_id", true), long("default_expense_category_id", true),
            long("default_income_category_id", true), text("my_rules"), text("user_nickname"), text("ai_nickname"),
            long("revision"), long("updated_at_ms"), bool("default_keep_images"), bool("default_time_now"), bool("auto_tag")
        ), "id"),
        PortableTable("data/term_deposits.jsonl", "term_deposits", listOf(
            long("id"), long("savings_account_id"), text("currency_code"), long("principal_minor"),
            long("annual_rate_percent_e8"), localDate("start_date", "start_epoch_day"),
            localDate("end_date", "end_epoch_day"), text("interest_rule"),
            long("calculation_version"), text("rounding_mode"), long("expected_interest_minor"), text("status"),
            bool("open_cash_linked"), PortableColumn("close_cash_linked", PortableKind.BOOLEAN, true),
            long("open_cash_account_id", true), long("close_cash_account_id", true), text("open_operation_id"),
            text("close_operation_id", true), long("closed_at_ms", true), long("created_at_ms"),
            long("updated_at_ms"), long("revision")
        ), "start_epoch_day,id"),
        PortableTable("data/asset_classes.jsonl", "asset_types", listOf(
            long("id"), text("name"), text("normalized_name"), long("created_at_ms"), long("updated_at_ms")
        ), "id"),
        PortableTable("data/instruments.jsonl", "instruments", listOf(
            long("id"), long("asset_type_id"), text("name"), text("symbol"), text("currency_code"),
            long("current_price_e5"), bool("currency_locked"), long("revision"), bool("symbol_locked"),
            long("price_updated_at_ms"), long("created_at_ms"), long("updated_at_ms")
        ), "id"),
        // Format v1 keeps the historical filename, but each row is the complete account-position container.
        PortableTable("data/opening_positions.jsonl", "investments", listOf(
            long("id"), long("savings_account_id"), long("instrument_id"), long("opening_quantity_e8"),
            long("holding_quantity_e8"), long("revision"), long("created_at_ms"), long("updated_at_ms"),
            long("opening_cost_price_e8", true), long("opening_at_ms"), text("remaining_cost", true),
            text("realized_profit", true), bool("chronology_valid"), long("algorithm_version"),
            text("position_state"), long("last_activity_at_ms")
        ), "savings_account_id,instrument_id,id"),
        PortableTable("data/investment_trades.jsonl", "investment_trades", listOf(
            long("id"), long("investment_id"), text("operation_id"), text("direction"), long("quantity_e8"),
            long("execution_price_e8"), long("amount_minor"), text("currency_code"), bool("cash_linked"),
            long("cash_account_id", true), long("occurred_at_ms"), long("created_at_ms"), long("revision"),
            bool("is_deleted"), long("updated_at_ms"), long("fee_minor")
        ), "investment_id,occurred_at_ms,id"),
        PortableTable("data/price_history.jsonl", "instrument_price_history", listOf(
            long("id"), long("instrument_id"), long("price_e5"), text("currency_code"), long("effective_at_ms"),
            long("created_at_ms"), long("updated_at_ms"), long("revision"), bool("is_deleted"),
            // Named apart from audit_events.source: columnSince goes by name, and that one is older.
            PortableColumn("price_source", PortableKind.TEXT, databaseName = "source"),
            PortableColumn("close_date", PortableKind.LOCAL_DATE, nullable = true, databaseName = "close_day")
        ), "instrument_id,effective_at_ms,id"),
        // Which codes an instrument has at the price services. The keys and this device's fetch record stay out.
        PortableTable("data/instrument_quote_links.jsonl", "instrument_quote_links", listOf(
            long("instrument_id"), text("eodhd_symbol", true), text("finnhub_symbol", true), bool("auto_update"),
            long("revision"), long("updated_at_ms"), text("eodhd_currency", true)
        ), "instrument_id"),
        // Rates as the source answered for each local day; the device-local switch and sync record stay out.
        PortableTable("data/fx_rate_history.jsonl", "fx_rate_history", listOf(
            text("base_currency"), text("quote_currency"), localDate("local_date", "local_day"),
            localDate("source_date", "source_date"), text("rate"), long("fetched_at_ms")
        ), "base_currency,quote_currency,local_day"),
        PortableTable("data/audit_events.jsonl", "audit_events", listOf(
            text("event_id"), long("event_schema_version"), text("correlation_id"),
            text("operation_id", true), text("action"), text("entity_kind"),
            text("entity_id", true), long("business_at_ms", true), text("business_local_date", true),
            long("recorded_at_ms"),
            text("before_json", true), text("after_json", true), text("changed_fields_json"),
            text("cash_effects_json"), text("source")
        ), "recorded_at_ms,event_id"),
        PortableTable("data/audit_event_accounts.jsonl", "audit_event_accounts", listOf(
            text("event_id"), long("account_id")
        ), "event_id,account_id")
    )

    val specialPaths = setOf(
        "data/currencies.json",
        "data/valuation_baselines.jsonl",
        "data/audit_metadata.json",
        "preferences/financial.json",
        "preferences/appearance.json",
        "verification/snapshot_totals.json"
    )

    /** Data schema version that introduced each table; tables not listed exist since version 1. */
    private val tableSince = mapOf(
        "credit_account_profiles" to 2,
        "account_icon_images" to 4,
        "wallet_cards" to 6, "wallet_card_images" to 6,
        "account_groups" to 8,
        "fx_rate_history" to 10,
        "bill_categories" to 11, "bill_entries" to 11,
        "bill_attachments" to 13,
        "ai_settings" to 14,
        "instrument_quote_links" to 19,
        "bill_tags" to 22, "bill_tag_links" to 22,
        "recurring_bills" to 24, "recurring_bill_tags" to 24
    )

    /** Data schema version that introduced each column name; columns not listed exist since version 1. */
    private val columnSince = mapOf(
        "display_order" to 3,
        "icon_type" to 4, "icon_value" to 4,
        "show_deposit_summary" to 5, "show_investment_summary" to 5,
        "include_in_available_cash" to 5, "show_on_accounts_page" to 5,
        "face_style" to 7,
        "group_id" to 8,
        "label" to 9, "added_at_ms" to 9,
        "is_favorite" to 11, "favorite_order" to 11,
        "account_deleted" to 12,
        "default_keep_images" to 15,
        "statement_day_included" to 16,
        // Older archives restore with the columns' defaults: the fixed default time, and no limit ratio.
        "default_time_now" to 17, "limit_ratio_e8" to 17,
        // Older archives restore every price as typed by hand, the column's default.
        "price_source" to 19,
        // Older archives restore closes with the day worked out from their time, and codes without a currency.
        "close_date" to 20, "eodhd_currency" to 20,
        // Older archives restore with the AI tagging bills switched off, the column's default.
        "auto_tag" to 22,
        "recurring_id" to 24, "recurring_index" to 24,
        "temp_limit_delta_minor" to 25, "temp_limit_end_epoch_day" to 25,
        "bound_account_id" to WALLET_PARENT_ACCOUNT_SINCE
    )

    /**
     * Data schema version that introduced each currency; currencies not listed exist since version 1. An archive lists
     * exactly the currencies of its version, so one older than a currency restores without it and gains it then.
     */
    private val currencySince = mapOf(
        "CNH" to 18
    )

    /** The tables and columns an archive of [dataSchemaVersion] contains; empty for unknown versions. */
    fun tablesFor(dataSchemaVersion: Int): List<PortableTable> {
        if (dataSchemaVersion !in 1..DATA_SCHEMA_VERSION) return emptyList()
        return tables.filter { (tableSince[it.table] ?: 1) <= dataSchemaVersion }
            .map { table -> table.copy(columns = table.columns.filter { (columnSince[it.name] ?: 1) <= dataSchemaVersion }) }
    }

    /** The currency codes an archive of [dataSchemaVersion] lists; empty for unknown versions. */
    fun currenciesFor(dataSchemaVersion: Int): Set<String> {
        if (dataSchemaVersion !in 1..DATA_SCHEMA_VERSION) return emptySet()
        return Currency.supported.filter { (currencySince[it.code] ?: 1) <= dataSchemaVersion }
            .mapTo(linkedSetOf()) { it.code }
    }

    fun payloadPathsFor(dataSchemaVersion: Int): Set<String> =
        tablesFor(dataSchemaVersion).mapTo(linkedSetOf()) { it.path } + specialPaths

    val payloadPaths: Set<String> = payloadPathsFor(DATA_SCHEMA_VERSION)
    val zipPaths: Set<String> = payloadPaths + "manifest.json"

    /** The passphrase copies of card backs, as [dev.valnook.crypto.WalletCopy.encodeList] writes them. */
    const val WALLET_COPIES_PATH = "secure/wallet-copies.bin"

    /** The AI service key, as [dev.valnook.crypto.AiKeyBlock] seals it. */
    const val AI_KEY_PATH = "secure/ai-key.bin"

    /** The price data services' keys, as [dev.valnook.crypto.QuoteKeysBlock] seals them. */
    const val QUOTE_KEYS_PATH = "secure/quote-keys.bin"

    /**
     * The key file the copies are sealed to, as [dev.valnook.crypto.KeyFile.encode] writes it: its wallet key pair,
     * locked by the passphrase and the recovery key, is what opens them on a device that never had that key file.
     */
    const val WALLET_KEY_FILE_PATH = "secure/wallet-key-file.json"

    /**
     * Entries only an encrypted archive may hold, each written only when there is something to carry (see
     * [SecureEntries]). They are not payload: the manifest does not list them and the data version does not change
     * with them, because the archive's encryption already covers their integrity, and each secret in them is
     * encrypted on its own as well. A reader refuses them in a plain archive, like any entry not in [zipPaths].
     */
    val encryptedOnlyPaths: Set<String> = setOf(WALLET_COPIES_PATH, AI_KEY_PATH, WALLET_KEY_FILE_PATH, QUOTE_KEYS_PATH)

    val importOrder = listOf(
        "account_icon_images", "account_groups", "savings_accounts", "operations", "asset_types", "instruments", "instrument_quote_links", "cash_accounts", "credit_account_profiles", "wallet_card_images", "wallet_cards", "investments",
        "term_deposits", "investment_trades", "cash_entries", "cash_movements", "bill_categories", "bill_tags", "recurring_bills", "bill_entries", "bill_attachments", "bill_tag_links", "recurring_bill_tags", "instrument_price_history",
        "statistics_state", "statistics_baseline_items", "app_settings", "ai_settings", "fx_rates", "fx_rate_history", "audit_metadata",
        "audit_events", "audit_event_accounts"
    )
}
