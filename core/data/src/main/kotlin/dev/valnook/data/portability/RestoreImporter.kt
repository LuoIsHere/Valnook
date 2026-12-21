package dev.valnook.data.portability

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.quote.CloseDates
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

internal data class RestoreCommit(
    val attemptId: String,
    val datasetGeneration: Long,
    val committedAtUtc: String,
    val ledgerTimeZoneChanged: String? = null,
    val ledgerTimeZoneFallback: String? = null,
)

internal enum class RestorePoint {
    AFTER_CLEAR,
    AFTER_CANDIDATE_COPY,
    BEFORE_COMMIT_RECEIPT
}

internal class RestoreImporter(
    private val target: ValnookDatabase,
    private val clock: Clock,
    private val fault: (RestorePoint) -> Unit = {}
) {
    suspend fun commit(staged: StagedRestore, expectedGeneration: Long): RestoreCommit {
        val startedAt = clock.millis()
        val previousZone = clock.zone
        var changedZone: String? = null
        var fallbackZone: String? = null
        check(target.audit().setMaintenance(true, startedAt) == 1)
        val attemptId = UUID.randomUUID().toString()
        try {
            target.withTransaction {
                if (target.audit().generation() != expectedGeneration ||
                    expectedGeneration != staged.generationAtPreview) {
                    throw PortabilityException(PortabilityErrorCode.STALE_PREVIEW)
                }
                clearPortableRows()
                fault(RestorePoint.AFTER_CLEAR)
                copyCandidate(staged.stagingDatabase)
                // Archives from before the default class do not carry it.
                dev.valnook.data.database.ensureDefaultAssetType(target.openHelper.writableDatabase, startedAt)
                // Archives from before schema 24 may carry photos no account shows.
                target.openHelper.writableDatabase.execSQL(dev.valnook.data.database.DELETE_UNSHOWN_ACCOUNT_ICON_IMAGES)
                fault(RestorePoint.AFTER_CANDIDATE_COPY)
                target.maintenance().clearStatisticsCache()
                // The switch is a device setting and stays; the sync record described the replaced history.
                target.fx().clearSyncRecord()
                // Likewise for prices. The fetch record and missing days name instruments by id, and the ids are the
                // backup's now; its closes are dated in the time zone of the device that made it.
                target.quotes().clearInstrumentStates()
                target.quotes().clearGaps()
                target.quotes().clearSyncRecord()
                // Older archives do not carry a ledger time zone, so preserve this device's previous one.
                val effectiveZone = if (staged.manifest.dataSchemaVersion < BackupContract.LEDGER_TIME_ZONE_SINCE) {
                    target.overview().setLedgerTimeZone(previousZone.id)
                    previousZone
                } else {
                    val raw = target.overview().settings()?.ledger_time_zone.orEmpty()
                    if (raw.isBlank()) {
                        dev.valnook.data.time.deviceZoneId()
                    } else {
                        runCatching { java.time.ZoneId.of(raw) }.getOrNull()?.also { parsed ->
                            if (parsed != previousZone) changedZone = parsed.id
                        } ?: dev.valnook.data.time.deviceZoneId().also { fallback ->
                            fallbackZone = fallback.id
                        }
                    }
                }
                CloseDates.align(target, effectiveZone, startedAt)
                val state = target.statistics().state()
                if (state != null) {
                    val baselineDay = Instant.ofEpochMilli(state.baseline_at_ms)
                        .atZone(effectiveZone).toLocalDate().toEpochDay()
                    target.openHelper.writableDatabase.execSQL(
                        """UPDATE statistics_state SET source_revision=source_revision+1,
                            earliest_invalidated_epoch_day=? WHERE id=1""", arrayOf(baselineDay))
                }
                val committedAt = clock.millis()
                fault(RestorePoint.BEFORE_COMMIT_RECEIPT)
                check(target.audit().recordRestoreCommit(attemptId, staged.packageSha256, committedAt) == 1)
                val cloud = target.cloudBackup().state()
                target.cloudBackup().saveState(cloud.copy(
                    pause_reason = "AFTER_RESTORE",
                    schedule_generation = cloud.schedule_generation + 1,
                    next_due_at_utc_ms = null,
                    scheduled_cycle_id = null,
                    attempt_state = "CANCELLED",
                    observed_restore_attempt_id = attemptId,
                    updated_at_ms = committedAt
                ))
            }
        } catch (error: Exception) {
            // Also when cancelled (leaving the backup page): a cancelled coroutine cannot suspend for Room otherwise.
            withContext(NonCancellable) { runCatching { target.audit().setMaintenance(false, clock.millis()) } }
            throw error
        }
        val generation = target.audit().generation()
        return RestoreCommit(attemptId, generation, UTC.format(Instant.ofEpochMilli(clock.millis())),
            changedZone, fallbackZone)
    }

    private fun clearPortableRows() {
        val db = target.openHelper.writableDatabase
        // Rows that point at another row of their own table go first, as each deletion is checked on its own.
        db.execSQL("DELETE FROM bill_attachments")
        db.execSQL("DELETE FROM bill_tag_links")
        db.execSQL("DELETE FROM bill_entries WHERE parent_id IS NOT NULL")
        // Every bill goes before any category: bills point at subcategories as well as top-level ones.
        db.execSQL("DELETE FROM bill_entries")
        db.execSQL("DELETE FROM recurring_bill_tags")
        db.execSQL("DELETE FROM recurring_bills")
        db.execSQL("DELETE FROM bill_categories WHERE parent_id IS NOT NULL")
        listOf(
            "wallet_cards", "wallet_card_images", "audit_event_accounts", "audit_events", "audit_metadata", "statistics_cache",
            "statistics_baseline_items", "statistics_state", "instrument_price_history", "instrument_quote_links", "demo_labels",
            "bill_attachments", "bill_tag_links", "bill_entries", "recurring_bill_tags", "recurring_bills", "bill_tags", "bill_categories", "cash_entries", "cash_movements", "investment_trades", "term_deposits", "investments",
            "instruments", "asset_types", "credit_account_profiles", "cash_accounts", "savings_accounts", "account_groups", "account_icon_images", "operations", "fx_rates", "fx_rate_history",
            "ai_settings", "app_settings", "currencies"
        ).forEach { table -> db.execSQL("DELETE FROM $table") }
    }

    private fun copyCandidate(source: ValnookDatabase) {
        val sourceDb = source.openHelper.readableDatabase
        val targetDb = target.openHelper.writableDatabase
        copyTable(sourceDb, targetDb, "currencies", listOf("code", "fraction_digits"))
        BackupContract.tables.sortedBy { BackupContract.importOrder.indexOf(it.table) }.forEach { table ->
            copyTable(sourceDb, targetDb, table.table, table.databaseColumns)
        }
        copyTable(sourceDb, targetDb, "statistics_state", listOf(
            "id", "source_revision", "rule_version", "baseline_at_ms", "earliest_invalidated_epoch_day"))
        copyTable(sourceDb, targetDb, "statistics_baseline_items", listOf(
            "item_kind", "reference_id", "account_id", "instrument_id", "currency_code", "amount_long", "secondary_long"))
        copyTable(sourceDb, targetDb, "app_settings", listOf(
            "id", "base_currency", "revision", "language", "gain_loss_scheme", "navigation_order", "navigation_visible",
            "ledger_time_zone"))
        copyTable(sourceDb, targetDb, "fx_rates", listOf(
            "source_currency", "target_currency", "rate", "updated_at_ms"))
        copyTable(sourceDb, targetDb, "audit_metadata", listOf(
            "id", "protocol_version", "tracking_start_ms", "tracking_start_database_version",
            "complete_since_start", "legacy_history_before_start"))
    }

    private fun copyTable(
        source: androidx.sqlite.db.SupportSQLiteDatabase,
        destination: androidx.sqlite.db.SupportSQLiteDatabase,
        table: String,
        columns: List<String>
    ) {
        val list = columns.joinToString(",")
        source.query("SELECT $list FROM $table").use { cursor ->
            while (cursor.moveToNext()) {
                val values = ContentValues(columns.size)
                columns.forEachIndexed { index, name -> copyValue(cursor, index, name, values) }
                val id = destination.insert(table, SQLiteDatabase.CONFLICT_ABORT, values)
                if (id == -1L) throw PortabilityException(PortabilityErrorCode.RELATIONSHIP_ERROR)
            }
        }
    }

    private fun copyValue(cursor: Cursor, index: Int, name: String, values: ContentValues) {
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> values.putNull(name)
            Cursor.FIELD_TYPE_INTEGER -> values.put(name, cursor.getLong(index))
            Cursor.FIELD_TYPE_STRING -> values.put(name, cursor.getString(index))
            Cursor.FIELD_TYPE_FLOAT -> values.put(name, cursor.getDouble(index))
            Cursor.FIELD_TYPE_BLOB -> values.put(name, cursor.getBlob(index))
        }
    }

    private companion object {
        val UTC: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
    }
}
