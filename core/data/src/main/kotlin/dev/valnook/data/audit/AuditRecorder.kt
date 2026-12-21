package dev.valnook.data.audit

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.valnook.data.database.AuditEventAccountEntity
import dev.valnook.data.database.AuditEventEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.repository.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Writes one immutable event inside the caller's existing Room transaction. */
class AuditRecorder(private val db: ValnookDatabase, private val clock: Clock) {
    /**
     * What an event keeps from before its command runs: [json], the record the command changes or deletes, and
     * [accounts], main accounts the command changes that can no longer be found once it has run.
     */
    class Before(val json: String?, val accounts: Set<Long>)

    suspend fun captureBefore(command: FinancialCommand): Before = Before(beforeJson(command), limitSharerAccounts(command))

    private suspend fun beforeJson(command: FinancialCommand): String? {
        if (command is DeleteAccount || command is DeleteInstrument) return null
        if (command is UpdateInstrumentPrices) return priceBatchJson(command).toString()
        if (command is SaveAccount) return command.accountId?.let(::accountAggregateJson)?.toString()
        if (command is DeleteBalanceAccount) return balanceAccountJson(command.balanceAccountId)?.toString()
        if (command is AccountGroupCommand) return groupLayoutJson().toString()
        if (command is SetInstrumentQuoteLink) return instrumentLinkJson(command.instrumentId)?.toString()
        val target = targetFor(command) ?: return null
        return rowJson(target.first, target.second)?.toString()
    }

    suspend fun recordCommand(
        command: FinancialCommand,
        result: OperationResult,
        before: Before,
        recordedAtMs: Long,
        source: CommandSource = CommandSource.MOBILE
    ) {
        val beforeJson = before.json
        val after = when (command) {
            is UpdateInstrumentPrices -> priceBatchJson(command)
            is SaveAccount -> accountAggregateJson(result.id)
            is DeleteBalanceAccount, is DeleteAccount, is DeleteAssetType, is DeleteInstrument, is DeleteBillCategory,
            is DeleteTermDeposit, is DeleteBillTag, is MergeBillTag, is DeleteRecurringBill -> null
            is AccountGroupCommand -> groupLayoutJson()
            is SetInstrumentQuoteLink -> instrumentLinkJson(result.id)
            // The closes themselves can be years of days; the event says which span came from where.
            is ApplyQuotedCloses -> rowJson("instruments", result.id)?.put("quoted_closes", JSONObject()
                .put("provider", command.provider.name).put("count", command.closes.size)
                .put("first_day", command.closes.first().epochDay).put("last_day", command.closes.last().epochDay)
                .put("replace_from", command.replaceFrom ?: JSONObject.NULL))
            // Order and favourites touch several rows; the command itself says what changed.
            is ReorderBillCategories, is SaveBillFavorites, is SettleBills, is ReorderBillTags -> null
            else -> rowJson(tableForResult(result.kind), result.id)
        }
        val context = contextSnapshot(result)
        val eventId = UUID.randomUUID().toString()
        val afterJson = enrich(after ?: commandJson(command), context).toString()
        val auditedBeforeJson = beforeJson?.let { enrich(JSONObject(it), context).toString() }
        val accounts = linkedAccounts(command, result, beforeJson) + before.accounts
        val cashEffects = cashEffects(command.operation_id)
        db.audit().insertEvent(AuditEventEntity(
            event_id = eventId,
            event_schema_version = dev.valnook.data.database.AUDIT_PROTOCOL_VERSION,
            correlation_id = command.operation_id,
            operation_id = command.operation_id,
            action = actionFor(command),
            entity_kind = result.kind,
            entity_id = result.id.toString(),
            business_at_ms = businessTime(command),
            business_local_date = businessLocalDate(command),
            recorded_at_ms = recordedAtMs,
            before_json = auditedBeforeJson,
            after_json = afterJson,
            changed_fields_json = changedFields(auditedBeforeJson, afterJson),
            cash_effects_json = cashEffects,
            source = when (source) {
                CommandSource.WEB_ADMIN -> "WEB_ADMIN"
                CommandSource.SYSTEM -> "SYSTEM"
                CommandSource.MOBILE -> "USER"
            }
        ))
        if (accounts.isNotEmpty()) {
            db.audit().insertAccounts(accounts.sorted().map { AuditEventAccountEntity(eventId, it) })
        }
        check(db.audit().advanceGeneration(recordedAtMs) == 1)
    }

    suspend fun recordSetting(
        change: SettingsChange,
        beforeJson: String,
        afterJson: String,
        recordedAtMs: Long
    ) = recordSetting(when (change) {
        is SaveFinancialSettings -> "FINANCIAL_SETTINGS"
        is SaveLanguage -> "LANGUAGE"
        is SaveGainLossColors -> "GAIN_LOSS_COLORS"
        is SaveNavigationConfiguration -> "NAVIGATION"
        is SaveLedgerTimeZone -> "LEDGER_TIME_ZONE"
    }, beforeJson, afterJson, recordedAtMs, "USER")

    /** Rates replaced by automatic exchange rates, not by the user. */
    suspend fun recordSystemRates(beforeJson: String, afterJson: String, recordedAtMs: Long) =
        recordSetting("FINANCIAL_SETTINGS", beforeJson, afterJson, recordedAtMs, "SYSTEM")

    private suspend fun recordSetting(
        entityKind: String,
        beforeJson: String,
        afterJson: String,
        recordedAtMs: Long,
        source: String
    ) {
        val eventId = UUID.randomUUID().toString()
        db.audit().insertEvent(AuditEventEntity(
            event_id = eventId,
            event_schema_version = dev.valnook.data.database.AUDIT_PROTOCOL_VERSION,
            correlation_id = eventId,
            operation_id = null,
            action = "UPDATE",
            entity_kind = entityKind,
            entity_id = "1",
            business_at_ms = recordedAtMs,
            business_local_date = Instant.ofEpochMilli(recordedAtMs).atZone(clock.zone).toLocalDate().toString(),
            recorded_at_ms = recordedAtMs,
            before_json = beforeJson,
            after_json = afterJson,
            changed_fields_json = changedFields(beforeJson, afterJson),
            cash_effects_json = "[]",
            source = source
        ))
        check(db.audit().advanceGeneration(recordedAtMs) == 1)
    }

    fun settingsJson(db: SupportSQLiteDatabase = this.db.openHelper.readableDatabase): String {
        val result = JSONObject()
        result.put("settings", queryObject(db, "SELECT * FROM app_settings WHERE id=1", emptyArray()))
        val rates = JSONArray()
        db.query("SELECT * FROM fx_rates ORDER BY source_currency,target_currency").use { cursor ->
            while (cursor.moveToNext()) rates.put(cursorObject(cursor))
        }
        result.put("rates", rates)
        return result.toString()
    }

    private fun targetFor(command: FinancialCommand): Pair<String, Long>? = when (command) {
        is SaveAssetType -> command.typeId?.let { "asset_types" to it }
        is DeleteAssetType -> "asset_types" to command.typeId
        is SaveAccount -> command.accountId?.let { "savings_accounts" to it }
        is DeleteBalanceAccount -> "cash_accounts" to command.balanceAccountId
        is DeleteAccount, is DeleteInstrument -> null
        is SaveInstrument -> command.instrumentId?.let { "instruments" to it }
        is UpdateInstrumentPrices -> null
        is SetInstrumentQuoteLink, is ApplyQuotedCloses -> "instruments" to command.instrumentIdOf()
        is CreateInvestmentPosition -> null
        is SetCashBalance -> null
        is EditCashEntry -> "cash_entries" to command.entry_id
        is DeleteCashEntry -> "cash_entries" to command.entry_id
        is OpenTermDeposit -> null
        is CloseTermDeposit -> "term_deposits" to command.deposit_id
        is EditTermDeposit -> "term_deposits" to command.deposit_id
        is DeleteTermDeposit -> "term_deposits" to command.deposit_id
        is RecordInvestmentTrade, is RecordDividend -> null
        is EditInvestmentTrade -> "investment_trades" to command.trade_id
        is EditDividend -> "investment_trades" to command.trade_id
        is DeleteInvestmentTrade -> "investment_trades" to command.trade_id
        is AccountGroupCommand -> null
        is SaveBill -> command.billId?.let { "bill_entries" to it }
        is DeleteBill -> "bill_entries" to command.billId
        is SaveBillCategory -> command.categoryId?.let { "bill_categories" to it }
        is SetBillCategoryHidden -> "bill_categories" to command.categoryId
        is DeleteBillCategory -> "bill_categories" to command.categoryId
        is ReorderBillCategories, is SaveBillFavorites, is SettleBill, is SettleBills -> null
        is WaiveReimbursement -> "bill_entries" to command.billId
        is SaveBillTag -> command.tagId?.let { "bill_tags" to it }
        is SetBillTagHidden -> "bill_tags" to command.tagId
        is DeleteBillTag -> "bill_tags" to command.tagId
        is MergeBillTag -> "bill_tags" to command.tagId
        is ReorderBillTags -> null
        is SaveRecurringBill -> command.recurringId?.let { "recurring_bills" to it }
        is SetRecurringBillState -> "recurring_bills" to command.recurringId
        is DeleteRecurringBill -> "recurring_bills" to command.recurringId
        is RunRecurringBill -> "recurring_bills" to command.recurringId
    }

    private fun tableForResult(kind: String): String = when (kind) {
        "ASSET_TYPE" -> "asset_types"
        "ACCOUNT" -> "savings_accounts"
        "BALANCE_ACCOUNT" -> "cash_accounts"
        "INSTRUMENT" -> "instruments"
        "INSTRUMENT_PRICE" -> "instrument_price_history"
        "INVESTMENT" -> "investments"
        "CASH_ENTRY" -> "cash_entries"
        "TERM_DEPOSIT" -> "term_deposits"
        "INVESTMENT_TRADE" -> "investment_trades"
        "BILL" -> "bill_entries"
        "BILL_CATEGORY" -> "bill_categories"
        "BILL_TAG" -> "bill_tags"
        "RECURRING_BILL" -> "recurring_bills"
        else -> throw IllegalStateException("Unknown audited result kind: $kind")
    }

    private fun actionFor(command: FinancialCommand): String = when (command) {
        is SaveAssetType -> if (command.typeId == null) "CREATE" else "UPDATE"
        is SaveAccountGroup -> if (command.groupId == null) "CREATE" else "UPDATE"
        is SaveAccount -> if (command.accountId == null) "CREATE" else "UPDATE"
        is DeleteBalanceAccount, is DeleteAccount, is DeleteAccountGroup, is DeleteAssetType, is DeleteInstrument -> "DELETE"
        is SaveInstrument -> if (command.instrumentId == null) "CREATE" else "UPDATE"
        is CreateInvestmentPosition, is SetCashBalance, is OpenTermDeposit, is RecordInvestmentTrade, is RecordDividend -> "CREATE"
        is DeleteInvestmentTrade, is DeleteBill, is DeleteBillCategory, is DeleteCashEntry, is DeleteTermDeposit,
        is DeleteBillTag, is DeleteRecurringBill -> "DELETE"
        is SaveBill -> if (command.billId == null) "CREATE" else "UPDATE"
        is SettleBill, is SettleBills -> "CREATE"
        is SaveBillCategory -> if (command.categoryId == null) "CREATE" else "UPDATE"
        is SaveBillTag -> if (command.tagId == null) "CREATE" else "UPDATE"
        is SaveRecurringBill -> if (command.recurringId == null) "CREATE" else "UPDATE"
        else -> "UPDATE"
    }

    private fun businessTime(command: FinancialCommand): Long? = when (command) {
        is RecordInvestmentTrade -> command.occurred_at_ms
        is EditInvestmentTrade -> command.occurred_at_ms
        is RecordDividend -> command.occurred_at_ms
        is EditDividend -> command.occurred_at_ms
        is EditCashEntry -> command.occurred_at_ms
        is SaveBill -> command.draft.occurredAtMs
        is SettleBill -> command.draft.occurredAtMs
        is SettleBills -> command.occurredAtMs
        is RunRecurringBill -> command.billDraft.occurredAtMs
        else -> null
    }

    private fun businessLocalDate(command: FinancialCommand): String? = when (command) {
        is OpenTermDeposit -> LocalDate.ofEpochDay(command.start_epoch_day).toString()
        is EditTermDeposit -> LocalDate.ofEpochDay(command.start_epoch_day).toString()
        else -> businessTime(command)?.let {
            Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDate().toString()
        }
    }

    /** [beforeJson] names the account of a record this command deleted, which can no longer be looked up. */
    private suspend fun linkedAccounts(command: FinancialCommand, result: OperationResult, beforeJson: String?): Set<Long> {
        val accounts = linkedSetOf<Long>()
        when (command) {
            is SaveAccount -> command.accountId?.let(accounts::add)
            is DeleteBalanceAccount -> accounts.add(command.accountId)
            is DeleteAccount, is DeleteInstrument -> Unit
            is SetCashBalance -> accounts.add(command.account_id)
            is OpenTermDeposit -> accounts.add(command.account_id)
            is SaveInstrument -> accountsForInstrument(result.id).forEach(accounts::add)
            is UpdateInstrumentPrices -> command.changes.forEach {
                accountsForInstrument(it.instrumentId).forEach(accounts::add)
            }
            is SetInstrumentQuoteLink -> accountsForInstrument(command.instrumentId).forEach(accounts::add)
            is ApplyQuotedCloses -> accountsForInstrument(command.instrumentId).forEach(accounts::add)
            is SaveAssetType -> accountsForType(result.id).forEach(accounts::add)
            is DeleteAssetType -> Unit
            is CreateInvestmentPosition -> accounts.add(command.accountId)
            is RecordInvestmentTrade, is RecordDividend -> accountForTrade(result.id)?.let(accounts::add)
            is EditInvestmentTrade -> accountForTrade(command.trade_id)?.let(accounts::add)
            is EditDividend -> accountForTrade(command.trade_id)?.let(accounts::add)
            is DeleteInvestmentTrade -> accountForTrade(command.trade_id)?.let(accounts::add)
            is EditCashEntry -> accountForCashEntry(command.entry_id)?.let(accounts::add)
            is DeleteCashEntry -> accountForCashEntry(command.entry_id)?.let(accounts::add)
            is CloseTermDeposit -> accountForDeposit(command.deposit_id)?.let(accounts::add)
            is EditTermDeposit -> accountForDeposit(command.deposit_id)?.let(accounts::add)
            is DeleteTermDeposit -> beforeJson?.let { JSONObject(it).optString("savings_account_id").toLongOrNull() }
                ?.let(accounts::add)
            is MoveAccountsToGroup -> accounts.addAll(command.accountIds)
            is ReorderGroupAccounts -> accounts.addAll(command.orderedIds)
            is SaveAccountGroup, is DeleteAccountGroup, is ReorderAccountGroups -> Unit
            // A bill's accounts come from the cash it moved, below.
            is BillCommand -> Unit
            is RecurringBillCommand -> Unit
        }
        db.openHelper.readableDatabase.query(
            "SELECT DISTINCT savings_account_id FROM cash_movements WHERE operation_id=?",
            arrayOf(command.operation_id)
        ).use { cursor -> while (cursor.moveToNext()) accounts.add(cursor.getLong(0)) }
        if (accounts.isEmpty() && command !is DeleteAccount) accountForResult(result)?.let(accounts::add)
        return accounts
    }

    private fun accountForPosition(id: Long): Long? = scalarLong(
        "SELECT savings_account_id FROM investments WHERE id=?", id)

    private fun accountForTrade(id: Long): Long? = scalarLong(
        "SELECT p.savings_account_id FROM investment_trades t JOIN investments p ON p.id=t.investment_id WHERE t.id=?", id)

    private fun accountForCashEntry(id: Long): Long? = scalarLong(
        "SELECT savings_account_id FROM cash_entries WHERE id=?", id)

    private fun accountForDeposit(id: Long): Long? = scalarLong(
        "SELECT savings_account_id FROM term_deposits WHERE id=?", id)

    private fun accountsForInstrument(id: Long): Set<Long> = scalarLongSet(
        "SELECT DISTINCT savings_account_id FROM investments WHERE instrument_id=?", id)

    private fun accountsForType(id: Long): Set<Long> = scalarLongSet(
        """SELECT DISTINCT p.savings_account_id FROM investments p
            JOIN instruments i ON i.id=p.instrument_id WHERE i.asset_type_id=?""", id)

    /**
     * Main accounts, other than the deleted card's own, of the cards that share the limit of a card [command] deletes.
     * The deletion gives those cards their own limit, after which nothing ties them to the deleted card.
     */
    private fun limitSharerAccounts(command: FinancialCommand): Set<Long> {
        val (scope, id) = when (command) {
            is DeleteBalanceAccount -> "s.id=?" to command.balanceAccountId
            is DeleteAccount -> "s.savings_account_id=?" to command.accountId
            else -> return emptySet()
        }
        return scalarLongSet("""SELECT DISTINCT c.savings_account_id FROM credit_account_profiles p
            JOIN cash_accounts s ON s.id=p.limit_source_account_id JOIN cash_accounts c ON c.id=p.account_id
            WHERE $scope AND c.savings_account_id!=s.savings_account_id""", id)
    }

    private fun accountForResult(result: OperationResult): Long? = when (result.kind) {
        "ACCOUNT" -> result.id
        "BALANCE_ACCOUNT" -> null
        "INVESTMENT" -> accountForPosition(result.id)
        "INVESTMENT_TRADE" -> accountForTrade(result.id)
        "CASH_ENTRY" -> accountForCashEntry(result.id)
        "TERM_DEPOSIT" -> accountForDeposit(result.id)
        else -> null
    }

    private fun scalarLong(sql: String, id: Long): Long? =
        db.openHelper.readableDatabase.query(sql, arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }

    private fun scalarLongSet(sql: String, id: Long): Set<Long> = linkedSetOf<Long>().also { result ->
        db.openHelper.readableDatabase.query(sql, arrayOf(id.toString())).use { cursor ->
            while (cursor.moveToNext()) result += cursor.getLong(0)
        }
    }

    private fun contextSnapshot(result: OperationResult): JSONObject? {
        val query = when (result.kind) {
            "INVESTMENT" -> """SELECT i.name instrument_name,i.symbol instrument_symbol,
                i.currency_code instrument_currency,p.savings_account_id account_id
                FROM investments p JOIN instruments i ON i.id=p.instrument_id WHERE p.id=?"""
            "INVESTMENT_TRADE" -> """SELECT i.name instrument_name,i.symbol instrument_symbol,
                i.currency_code instrument_currency,p.savings_account_id account_id
                FROM investment_trades t JOIN investments p ON p.id=t.investment_id
                JOIN instruments i ON i.id=p.instrument_id WHERE t.id=?"""
            "INSTRUMENT_PRICE" -> """SELECT i.name instrument_name,i.symbol instrument_symbol,
                i.currency_code instrument_currency FROM instrument_price_history h
                JOIN instruments i ON i.id=h.instrument_id WHERE h.id=?"""
            "CASH_ENTRY" -> """SELECT c.name cash_account_name,c.currency_code cash_currency,
                c.savings_account_id account_id FROM cash_entries e
                JOIN cash_accounts c ON c.id=e.cash_account_id WHERE e.id=?"""
            "TERM_DEPOSIT" -> """SELECT currency_code deposit_currency,
                savings_account_id account_id FROM term_deposits WHERE id=?"""
            else -> return null
        }
        return queryObject(db.openHelper.readableDatabase, query, arrayOf(result.id.toString()))
    }

    private fun enrich(value: JSONObject, context: JSONObject?): JSONObject = value.apply {
        context?.keys()?.forEachRemaining { key -> put("audit_$key", context.opt(key)) }
    }

    private fun cashEffects(operationId: String): String {
        val array = JSONArray()
        db.openHelper.readableDatabase.query(
            """SELECT id,cash_account_id,savings_account_id,currency_code,reason,delta_minor,
                balance_before_minor,balance_after_minor,created_at_ms FROM cash_movements
                WHERE operation_id=? ORDER BY id""", arrayOf(operationId)
        ).use { cursor -> while (cursor.moveToNext()) array.put(cursorObject(cursor)) }
        return array.toString()
    }

    private fun FinancialCommand.instrumentIdOf(): Long = when (this) {
        is SetInstrumentQuoteLink -> instrumentId
        is ApplyQuotedCloses -> instrumentId
        else -> error("Not a price-service command")
    }

    /** The instrument's row with its price-service codes, which live beside it. */
    private suspend fun instrumentLinkJson(id: Long): JSONObject? = rowJson("instruments", id)?.put("quote_link",
        db.quotes().link(id)?.let { link ->
            JSONObject().put("eodhd_symbol", link.eodhd_symbol ?: JSONObject.NULL)
                .put("finnhub_symbol", link.finnhub_symbol ?: JSONObject.NULL).put("auto_update", link.auto_update)
                .put("eodhd_currency", link.eodhd_currency ?: JSONObject.NULL)
        } ?: JSONObject.NULL)

    private fun priceBatchJson(command: UpdateInstrumentPrices): JSONObject = JSONObject().put(
        "instruments", JSONArray().apply {
            command.changes.sortedBy { it.instrumentId }.forEach { put(rowJson("instruments", it.instrumentId)) }
        })

    private fun rowJson(table: String, id: Long): JSONObject? = queryObject(
        db.openHelper.readableDatabase, "SELECT * FROM $table WHERE id=?", arrayOf(id.toString()))

    private fun accountAggregateJson(id: Long): JSONObject? {
        val account = rowJson("savings_accounts", id) ?: return null
        val rows = JSONArray()
        db.openHelper.readableDatabase.query(
            """SELECT c.*,p.credit_limit_minor,p.statement_day,p.due_rule_type,p.due_rule_value,
                p.limit_source_account_id,p.statement_day_included,p.limit_ratio_e8,
                p.temp_limit_delta_minor,p.temp_limit_end_epoch_day FROM cash_accounts c
                LEFT JOIN credit_account_profiles p
                ON p.account_id=c.id WHERE c.savings_account_id=? ORDER BY c.id""",
            arrayOf(id.toString())).use { cursor -> while (cursor.moveToNext()) rows.put(cursorObject(cursor)) }
        account.put("balance_accounts", rows)
        return account
    }

    /** Groups in order with their accounts in order; one value makes before/after of any group change comparable. */
    private fun groupLayoutJson(): JSONObject {
        val database = db.openHelper.readableDatabase
        val groups = JSONArray()
        database.query("SELECT id,name,display_order FROM account_groups ORDER BY display_order,id").use { cursor ->
            while (cursor.moveToNext()) groups.put(cursorObject(cursor))
        }
        for (index in 0 until groups.length()) {
            val group = groups.getJSONObject(index)
            val accounts = JSONArray()
            database.query("SELECT id FROM savings_accounts WHERE group_id=? ORDER BY display_order,id",
                arrayOf(group.getString("id"))).use { cursor -> while (cursor.moveToNext()) accounts.put(cursor.getLong(0).toString()) }
            group.put("accounts", accounts)
        }
        return JSONObject().put("groups", groups)
    }

    private fun balanceAccountJson(id: Long): JSONObject? = queryObject(db.openHelper.readableDatabase,
        """SELECT c.*,p.credit_limit_minor,p.statement_day,p.due_rule_type,p.due_rule_value,
            p.limit_source_account_id,p.statement_day_included,p.limit_ratio_e8,
            p.temp_limit_delta_minor,p.temp_limit_end_epoch_day FROM cash_accounts c
            LEFT JOIN credit_account_profiles p
            ON p.account_id=c.id WHERE c.id=?""", arrayOf(id.toString()))

    private fun queryObject(database: SupportSQLiteDatabase, sql: String, args: Array<out Any?>): JSONObject? =
        database.query(sql, args).use { cursor -> if (cursor.moveToFirst()) cursorObject(cursor) else null }

    private fun commandJson(command: FinancialCommand): JSONObject = JSONObject().apply {
        put("command", command::class.simpleName ?: "FinancialCommand")
        put("operationId", command.operation_id)
        // Deletions carry a confirmation code, and an instrument deletion should not keep its name either.
        if (command !is DeleteAccount && command !is DeleteBalanceAccount && command !is DeleteInstrument)
            put("fingerprintSource", command.toString())
    }

    private fun changedFields(beforeJson: String?, afterJson: String?): String {
        if (beforeJson == null || afterJson == null) return "[]"
        return runCatching {
            val before = JSONObject(beforeJson)
            val after = JSONObject(afterJson)
            val keys = linkedSetOf<String>()
            before.keys().forEachRemaining(keys::add)
            after.keys().forEachRemaining(keys::add)
            JSONArray(keys.filter { before.opt(it)?.toString() != after.opt(it)?.toString() }.sorted()).toString()
        }.getOrDefault("[]")
    }

    companion object {
        fun cursorObject(cursor: Cursor): JSONObject = JSONObject().apply {
            cursor.columnNames.forEachIndexed { index, name ->
                put(name, when (cursor.getType(index)) {
                    Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index).toString()
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getString(index)
                    Cursor.FIELD_TYPE_BLOB -> throw IllegalStateException("Blob is not portable")
                    else -> cursor.getString(index)
                })
            }
        }
    }
}
