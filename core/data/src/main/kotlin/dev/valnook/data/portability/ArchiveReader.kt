package dev.valnook.data.portability

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import dev.valnook.data.ai.AiJson
import dev.valnook.data.database.AccountGroupEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.database.insertDefaultAccountGroup
import dev.valnook.data.transaction.labelKey
import dev.valnook.domain.ai.AiConnection
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.model.AccountGroupRules
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillCategoryPresets
import dev.valnook.domain.model.BillColors
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillImageRules
import dev.valnook.domain.model.BillRateSource
import dev.valnook.domain.model.BillRules
import dev.valnook.domain.model.BillTagRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.RecurringBillRules
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.ReimburseState
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.model.Currency
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.quote.InstrumentQuoteLink
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

data class StagedRestore(
    val candidateId: String,
    val sourceName: String,
    val packageFile: File,
    val packageSha256: String,
    val extractedDirectory: File,
    val stagingDatabaseName: String,
    val stagingDatabase: ValnookDatabase,
    val manifest: ArchiveManifest,
    val totalRecordCount: Long,
    val auditCoverageStartMs: Long?,
    val auditCoverageComplete: Boolean,
    val generationAtPreview: Long,
    val workDirectory: File,
    /** Set when the file was an encrypted backup: the id of the root key it was made with. */
    val encryptedKeyId: String? = null,
    /** A cloud backup's key that this device takes over when the restore commits; closed with the staging. */
    val restoredKey: dev.valnook.data.encryption.RestoredKey? = null,
    /** What an encrypted backup carried besides the data, still encrypted; null for none and for a plain backup. */
    val secure: SecureEntries? = null,
    /**
     * The AI service key [secure] carried, opened while the backup's key was at hand, as UTF-8. It replaces this
     * device's key when the restore commits; [RoomPortabilityEngine.close] clears it. Never logged or shown.
     */
    val aiKey: ByteArray? = null,
    /**
     * The price data services' keys [secure] carried, opened like [aiKey], as [dev.valnook.data.quote.QuoteKeysText]
     * writes them. They replace this device's keys when the restore commits; [RoomPortabilityEngine.close] clears them.
     */
    val quoteKeys: ByteArray? = null,
    /** The device appearance the backup carried, put back once the restore commits; null for a backup before it did. */
    val appearance: dev.valnook.domain.model.AppearanceSettings? = null
)

internal class ArchiveReader(
    private val context: android.content.Context,
    private val readerBuild: AppBuildInfo,
    private val limits: BackupReadLimits,
    private val workRoot: File
) {
    /**
     * Reads [packageFile], a plain ZIP, into a staging database. [keyId] is set when the ZIP came out of an encrypted
     * backup, made with that root key: only then may it hold [BackupContract.encryptedOnlyPaths].
     */
    suspend fun stage(
        packageFile: File,
        packageSha256: String,
        sourceName: String,
        generationAtPreview: Long,
        keyId: dev.valnook.crypto.KeyId? = null
    ): StagedRestore {
        if (packageFile.length() > limits.maxArchiveBytes) limit()
        val work = File(workRoot, "read-${UUID.randomUUID()}").also(BackupSnapshotWriter::secureDirectory)
        val extracted = File(work, "extracted").also(BackupSnapshotWriter::secureDirectory)
        var staging: ValnookDatabase? = null
        var stagingName: String? = null
        try {
            extract(packageFile, extracted, encrypted = keyId != null)
            val manifestFile = BackupSnapshotWriter.safeFile(extracted, "manifest.json")
            val manifest = ArchiveManifest.parse(readTextBounded(manifestFile, limits.maxManifestBytes), limits)
            CompatibilityRules.validate(manifest, readerBuild)
            val expectedPayloadPaths = BackupContract.payloadPathsFor(manifest.dataSchemaVersion)
            if (manifest.files.map { it.path }.toSet() != expectedPayloadPaths) {
                throw PortabilityException(PortabilityErrorCode.MISSING_FILE)
            }
            var totalRecords = 0L
            manifest.files.forEach { declared ->
                val file = BackupSnapshotWriter.safeFile(extracted, declared.path)
                if (file.length() != declared.uncompressedBytes) mismatch()
                if (BackupSnapshotWriter.sha256(file) != declared.sha256) {
                    throw PortabilityException(PortabilityErrorCode.HASH_MISMATCH)
                }
                totalRecords = checkedAdd(totalRecords, declared.recordCount)
            }
            if (totalRecords > limits.maxRecords) limit()

            stagingName = "valnook-restore-${UUID.randomUUID()}.db"
            staging = ValnookDatabase.staging(context, stagingName)
            // Force schema creation before loading the isolated candidate.
            staging.openHelper.writableDatabase
            val counts = loadCandidate(staging, extracted, manifest.dataSchemaVersion)
            val appearance = if (manifest.dataSchemaVersion < BackupAppearance.SINCE) null
                else BackupAppearance.read(readAppearance(extracted))
            manifest.files.forEach { declared ->
                if (counts[declared.path] != declared.recordCount) {
                    throw PortabilityException(PortabilityErrorCode.RECORD_COUNT_MISMATCH)
                }
            }
            validateCandidate(staging, extracted, manifest, counts)
            val secure = keyId?.let { SecureEntries.read(extracted, it) }
            val metadata = staging.audit().metadata()
            return StagedRestore(
                candidateId = UUID.randomUUID().toString(),
                sourceName = displayName(sourceName),
                packageFile = packageFile,
                packageSha256 = packageSha256,
                extractedDirectory = extracted,
                stagingDatabaseName = stagingName,
                stagingDatabase = staging,
                manifest = manifest,
                totalRecordCount = totalRecords,
                auditCoverageStartMs = metadata.tracking_start_ms,
                auditCoverageComplete = metadata.complete_since_start && !metadata.legacy_history_before_start,
                generationAtPreview = generationAtPreview,
                workDirectory = work,
                secure = secure,
                appearance = appearance
            )
        } catch (error: Exception) {
            staging?.close()
            stagingName?.let(context::deleteDatabase)
            work.deleteRecursively()
            packageFile.parentFile?.takeIf { it.name.startsWith("input-") }?.deleteRecursively()
            if (error is CancellationException) throw error
            throw mapError(error)
        }
    }

    fun close(staged: StagedRestore) {
        staged.stagingDatabase.close()
        context.deleteDatabase(staged.stagingDatabaseName)
        staged.workDirectory.deleteRecursively()
        staged.packageFile.parentFile?.takeIf { it.name.startsWith("input-") }?.deleteRecursively()
    }

    private fun extract(source: File, root: File, encrypted: Boolean) {
        val seen = linkedSetOf<String>()
        var totalBytes = 0L
        var entries = 0
        try {
            ZipInputStream(FileInputStream(source), Charsets.UTF_8).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    if (entries > limits.maxEntries) limit()
                    val name = entry.name
                    val secure = encrypted && name in BackupContract.encryptedOnlyPaths
                    if (entry.isDirectory || (name !in BackupContract.zipPaths && !secure)) {
                        throw PortabilityException(PortabilityErrorCode.UNEXPECTED_FILE)
                    }
                    if (!seen.add(name)) throw PortabilityException(PortabilityErrorCode.DUPLICATE_ENTRY)
                    if (entry.method != ZipEntry.DEFLATED && entry.method != ZipEntry.STORED) invalid()
                    val maxEntry = when {
                        name == "manifest.json" -> limits.maxManifestBytes
                        secure -> SecureEntries.maxBytes(name)
                        else -> limits.maxPayloadBytes
                    }
                    val output = BackupSnapshotWriter.safeFile(root, name)
                    output.parentFile?.let(BackupSnapshotWriter::secureDirectory)
                    var entryBytes = 0L
                    FileOutputStream(output).use { sink ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            entryBytes = checkedAdd(entryBytes, read.toLong())
                            totalBytes = checkedAdd(totalBytes, read.toLong())
                            if (entryBytes > maxEntry || totalBytes > limits.maxExpandedBytes) limit()
                            sink.write(buffer, 0, read)
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (error: ZipException) {
            throw PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE, error)
        }
        if ("manifest.json" !in seen) throw PortabilityException(PortabilityErrorCode.MISSING_FILE)
    }

    private suspend fun loadCandidate(db: ValnookDatabase, root: File, dataSchemaVersion: Int): Map<String, Long> {
        val counts = linkedMapOf<String, Long>()
        db.withTransaction {
            counts["data/currencies.json"] = loadCurrencies(db, root, dataSchemaVersion)
            BackupContract.tablesFor(dataSchemaVersion).sortedBy { BackupContract.importOrder.indexOf(it.table) }.forEach { table ->
                counts[table.path] = loadTable(db, root, table)
            }
            if (dataSchemaVersion < 3) dev.valnook.data.database.initializeAccountDisplayOrder(db.openHelper.writableDatabase)
            // Archives written before groups existed restore every account into the default group.
            if (dataSchemaVersion < 8) insertDefaultAccountGroup(db.openHelper.writableDatabase, System.currentTimeMillis())
            // Archives written before the face library name and date each face after the card that uses it.
            if (dataSchemaVersion < 9) dev.valnook.data.database.backfillWalletFaceLibrary(db.openHelper.writableDatabase)
            // Archives written before bills existed start with the preset categories, like a new database.
            if (dataSchemaVersion < 11) dev.valnook.data.database.insertDefaultBillCategories(db.openHelper.writableDatabase,
                System.currentTimeMillis())
            // Before data schema 12 a bill only lost its account when the account was deleted.
            if (dataSchemaVersion == 11) db.openHelper.writableDatabase.execSQL(
                "UPDATE bill_entries SET account_deleted=1 WHERE type<>'TRANSFER' AND cash_account_id IS NULL")
            // Before data schema 20 a close was dated only by the start of its day where it was fetched.
            if (dataSchemaVersion < 20) {
                db.quotes().keepOneCloseADay()
                db.quotes().fillCloseDays()
            }
            counts["data/valuation_baselines.jsonl"] = loadValuationBaselines(db, root)
            counts["data/audit_metadata.json"] = loadAuditMetadata(db, root)
            counts.putAll(loadPreferences(db, root, dataSchemaVersion))
            counts["verification/snapshot_totals.json"] = 1L
            val now = System.currentTimeMillis()
            val local = ContentValues().apply {
                put("id", 1)
                put("dataset_generation", 1)
                put("maintenance_in_progress", 0)
                putNull("last_restore_attempt_id")
                putNull("last_restore_backup_sha256")
                putNull("last_restore_committed_at_ms")
                putNull("upload_pause_reason")
                put("updated_at_ms", now)
            }
            insert(db, "local_maintenance_state", local)
        }
        return counts
    }

    /**
     * Loads the archive's currencies, which must be exactly those of its data version, then adds every currency that
     * version could not hold, so the restored data offers the same currencies as a new install. Returns how many the
     * archive listed, to match its declared record count.
     */
    private fun loadCurrencies(db: ValnookDatabase, root: File, dataSchemaVersion: Int): Long {
        val file = BackupSnapshotWriter.safeFile(root, "data/currencies.json")
        val list = PortableJson.parse(readTextBounded(file, limits.maxPayloadBytes), limits.maxJsonDepth) as? List<*>
            ?: invalid()
        val expected = BackupContract.currenciesFor(dataSchemaVersion)
        val seen = mutableSetOf<String>()
        list.forEach { item ->
            val value = item as? Map<*, *> ?: invalid()
            if (value.keys != setOf("code", "fractionDigits")) invalid()
            val code = value["code"] as? String ?: invalid()
            val digitsRaw = value["fractionDigits"] as? String ?: invalid()
            val digits = digitsRaw.toIntOrNull() ?: invalid()
            if (!seen.add(code) || code !in expected || Currency.of(code).fraction_digits != digits) invalid()
            insert(db, "currencies", ContentValues().apply {
                put("code", code)
                put("fraction_digits", digits)
            })
        }
        if (seen != expected) invalid()
        Currency.supported.filter { it.code !in seen }.forEach { currency ->
            insert(db, "currencies", ContentValues().apply {
                put("code", currency.code)
                put("fraction_digits", currency.fraction_digits)
            })
        }
        return list.size.toLong()
    }

    private fun loadTable(db: ValnookDatabase, root: File, table: PortableTable): Long {
        val file = BackupSnapshotWriter.safeFile(root, table.path)
        var count = 0L
        readLinesBounded(file) { line ->
            insert(db, table.table, PortableJson.parseRow(line, table, limits.maxJsonDepth))
            count++
            if (count > limits.maxRecords) limit()
        }
        return count
    }

    private fun loadValuationBaselines(db: ValnookDatabase, root: File): Long {
        var count = 0L
        readLinesBounded(BackupSnapshotWriter.safeFile(root, "data/valuation_baselines.jsonl")) { line ->
            val value = PortableJson.parse(line, limits.maxJsonDepth) as? Map<*, *> ?: invalid()
            when (value["recordType"] as? String ?: invalid()) {
                "STATE" -> {
                    requireKeys(value, setOf("recordType", "id", "sourceRevision", "ruleVersion",
                        "baselineAtMs", "earliestInvalidatedEpochDay"))
                    insert(db, "statistics_state", ContentValues().apply {
                        put("id", long(value, "id"))
                        put("source_revision", long(value, "sourceRevision"))
                        put("rule_version", long(value, "ruleVersion"))
                        put("baseline_at_ms", long(value, "baselineAtMs"))
                        nullableLong(this, "earliest_invalidated_epoch_day", value["earliestInvalidatedEpochDay"])
                    })
                }
                "ITEM" -> {
                    requireKeys(value, setOf("recordType", "itemKind", "referenceId", "accountId",
                        "instrumentId", "currencyCode", "amountLong", "secondaryLong"))
                    insert(db, "statistics_baseline_items", ContentValues().apply {
                        put("item_kind", value["itemKind"] as? String ?: invalid())
                        put("reference_id", long(value, "referenceId"))
                        nullableLong(this, "account_id", value["accountId"])
                        nullableLong(this, "instrument_id", value["instrumentId"])
                        put("currency_code", value["currencyCode"] as? String ?: invalid())
                        put("amount_long", long(value, "amountLong"))
                        nullableLong(this, "secondary_long", value["secondaryLong"])
                    })
                }
                else -> invalid()
            }
            count++
        }
        return count
    }

    private fun loadAuditMetadata(db: ValnookDatabase, root: File): Long {
        val value = PortableJson.parse(readTextBounded(
            BackupSnapshotWriter.safeFile(root, "data/audit_metadata.json"), limits.maxPayloadBytes),
            limits.maxJsonDepth) as? Map<*, *> ?: invalid()
        requireKeys(value, setOf("protocolVersion", "trackingStartMs", "trackingStartDatabaseVersion",
            "completeSinceStart", "legacyHistoryBeforeStart"))
        if (number(value, "protocolVersion") != 1L) incompatible()
        insert(db, "audit_metadata", ContentValues().apply {
            put("id", 1)
            put("protocol_version", 1)
            put("tracking_start_ms", long(value, "trackingStartMs"))
            put("tracking_start_database_version", number(value, "trackingStartDatabaseVersion"))
            put("complete_since_start", bool(value, "completeSinceStart"))
            put("legacy_history_before_start", bool(value, "legacyHistoryBeforeStart"))
        })
        return 1
    }

    private fun readAppearance(root: File): Map<*, *> = PortableJson.parse(readTextBounded(
        BackupSnapshotWriter.safeFile(root, "preferences/appearance.json"), limits.maxPayloadBytes),
        limits.maxJsonDepth) as? Map<*, *> ?: invalid()

    private fun loadPreferences(db: ValnookDatabase, root: File, dataSchemaVersion: Int): Map<String, Long> {
        val financial = PortableJson.parse(readTextBounded(
            BackupSnapshotWriter.safeFile(root, "preferences/financial.json"), limits.maxPayloadBytes),
            limits.maxJsonDepth) as? Map<*, *> ?: invalid()
        val appearance = readAppearance(root)
        val baseFinancial = setOf("settingsPresent", "id", "baseCurrency", "revision", "rates")
        requireKeys(financial, if (dataSchemaVersion < BackupContract.LEDGER_TIME_ZONE_SINCE) baseFinancial
            else baseFinancial + "ledgerTimeZone")
        val dataAppearance = setOf("settingsPresent", "language", "gainLossScheme", "navigationOrder", "navigationVisible")
        requireKeys(appearance, if (dataSchemaVersion < BackupAppearance.SINCE) dataAppearance
            else dataAppearance + BackupAppearance.keys)
        val present = financial["settingsPresent"] as? Boolean ?: invalid()
        if (present != (appearance["settingsPresent"] as? Boolean ?: invalid())) invalid()
        if (present) {
            val navigationOrder = appearance["navigationOrder"] as? String ?: invalid()
            val navigationVisible = appearance["navigationVisible"] as? String ?: invalid()
            validateNavigation(navigationOrder, navigationVisible)
            val restoredNavigation = dev.valnook.domain.model.NavigationConfiguration.restore(navigationOrder,navigationVisible)
            insert(db, "app_settings", ContentValues().apply {
                put("id", stringLong(financial["id"]))
                val base = financial["baseCurrency"]
                if (base == null) putNull("base_currency") else put("base_currency", base as? String ?: invalid())
                put("revision", stringLong(financial["revision"]))
                put("language", enumValue(appearance, "language", setOf("SYSTEM", "ZH_HANS", "ENGLISH")))
                put("gain_loss_scheme", enumValue(appearance, "gainLossScheme", setOf("GREEN_GAIN", "RED_GAIN")))
                put("navigation_order", restoredNavigation.order.joinToString(",") { it.name })
                put("navigation_visible", restoredNavigation.visible.joinToString(",") { it.name })
                val ledgerZone = if (dataSchemaVersion < BackupContract.LEDGER_TIME_ZONE_SINCE) ""
                    else financial["ledgerTimeZone"] as? String ?: invalid()
                put("ledger_time_zone", ledgerZone)
            })
        }
        val rates = financial["rates"] as? List<*> ?: invalid()
        val pairs = mutableSetOf<Pair<String, String>>()
        rates.forEach { item ->
            val rate = item as? Map<*, *> ?: invalid()
            requireKeys(rate, setOf("source_currency", "target_currency", "rate", "updated_at_ms"))
            val source = rate["source_currency"] as? String ?: invalid()
            val target = rate["target_currency"] as? String ?: invalid()
            val decimal = (rate["rate"] as? String ?: invalid()).toBigDecimalOrNull() ?: invalid()
            if (!pairs.add(source to target) || decimal.signum() <= 0 || decimal.precision() > 40 ||
                decimal.stripTrailingZeros().scale() > 12) invalid()
            insert(db, "fx_rates", ContentValues().apply {
                put("source_currency", source)
                put("target_currency", target)
                put("rate", decimal.stripTrailingZeros().toPlainString())
                put("updated_at_ms", stringLong(rate["updated_at_ms"]))
            })
        }
        return mapOf("preferences/financial.json" to 1L, "preferences/appearance.json" to 1L)
    }

    private suspend fun validateCandidate(
        db: ValnookDatabase,
        root: File,
        manifest: ArchiveManifest,
        counts: Map<String, Long>
    ) {
        val sql = db.openHelper.readableDatabase
        sql.query("PRAGMA foreign_key_check").use { if (it.moveToFirst()) relationship() }
        if (db.quotes().unknownPriceSources() != 0 || db.quotes().mismatchedCloseDays() != 0) invalid()
        db.quotes().links().forEach { link ->
            runCatching { InstrumentQuoteLink(link.eodhd_symbol, link.finnhub_symbol, link.auto_update, link.eodhd_currency) }
                .onFailure { invalid() }
        }
        sql.query("SELECT 1 FROM savings_accounts WHERE display_order<0 LIMIT 1")
            .use { if (it.moveToFirst()) invalid() }
        sql.query("SELECT 1 FROM cash_accounts WHERE display_order<0 LIMIT 1")
            .use { if (it.moveToFirst()) invalid() }
        validateAccountGroups(sql)
        sql.query("SELECT id,data,width,height,tint,label,added_at_ms FROM wallet_card_images").use { cursor ->
            while (cursor.moveToNext()) {
                val image = dev.valnook.domain.model.WalletImage(cursor.getString(0),cursor.getBlob(1),cursor.getInt(2),cursor.getInt(3),cursor.getLong(4))
                if (!dev.valnook.data.image.WalletImages.valid(image)) invalid()
                // Only a face no card used before the library existed can be left without a name.
                val label = cursor.getString(5)
                if ((label.isNotEmpty() && runCatching { dev.valnook.domain.model.WalletRules.name(label) }.getOrNull() != label) ||
                    cursor.getLong(6) < 0) invalid()
            }
        }
        validateWalletCards(sql::query)
        sql.query("SELECT id,data FROM account_icon_images").use { cursor ->
            while (cursor.moveToNext()) {
                if (!dev.valnook.data.transaction.AccountIconImages.valid(cursor.getString(0), cursor.getBlob(1))) invalid()
            }
        }
        sql.query("SELECT icon_type,icon_value FROM savings_accounts").use { cursor ->
            while (cursor.moveToNext()) {
                val type = cursor.getString(0)
                val value = cursor.getString(1)
                when (type) {
                    "SYMBOL" -> if (!Regex("[a-z][a-z0-9_]{0,63}").matches(value)) invalid()
                    "IMAGE" -> sql.query("SELECT 1 FROM account_icon_images WHERE id=?", arrayOf(value)).use {
                        if (!it.moveToFirst()) invalid()
                    }
                    else -> invalid()
                }
            }
        }
        validateCreditAccounts(sql)
        validateFxHistory(sql)
        validateBills(sql)
        validateRecurringBills(db)
        if (counts["data/accounts.jsonl"] != manifest.accountCount ||
            counts["data/cash_accounts.jsonl"] != manifest.cashAccountCount ||
            counts["data/investment_trades.jsonl"] != manifest.tradeCount ||
            counts["data/audit_events.jsonl"] != manifest.auditEventCount) summaryMismatch()
        sql.query("SELECT 1 FROM operations WHERE result_kind IS NULL OR result_id IS NULL LIMIT 1")
            .use { if (it.moveToFirst()) invalid() }
        sql.query("""SELECT 1 FROM investments p WHERE p.opening_quantity_e8!=0 OR p.opening_cost_price_e8 IS NOT NULL
            OR p.opening_at_ms!=0 OR p.algorithm_version!=${manifest.positionCostRule} LIMIT 1""")
            .use { if (it.moveToFirst()) incompatible() }
        val rederived = validatePositionCosts(sql, manifest.positionCostRule)
        if (manifest.positionCostRule != BackupContract.POSITION_COST_RULE) rederived.forEach { values ->
            db.openHelper.writableDatabase.execSQL("""UPDATE investments SET remaining_cost=?,realized_profit=?,
                algorithm_version=${BackupContract.POSITION_COST_RULE} WHERE id=?""", values)
        }
        sql.query("""SELECT 1 FROM term_deposits WHERE status NOT IN ('OPEN','CLOSED')
            OR start_epoch_day>end_epoch_day OR principal_minor<=0 OR annual_rate_percent_e8<0
            OR (status='OPEN' AND (close_operation_id IS NOT NULL OR closed_at_ms IS NOT NULL))
            OR (status='CLOSED' AND (close_operation_id IS NULL OR closed_at_ms IS NULL)) LIMIT 1""")
            .use { if (it.moveToFirst()) invalid() }
        sql.query("""SELECT before_json,after_json,changed_fields_json,cash_effects_json FROM audit_events""")
            .use { cursor -> while (cursor.moveToNext()) {
                listOf(0, 1, 2, 3).forEach { index ->
                    if (!cursor.isNull(index)) PortableJson.parse(cursor.getString(index), limits.maxJsonDepth)
                }
            } }
        val totals = PortableJson.parse(readTextBounded(
            BackupSnapshotWriter.safeFile(root, "verification/snapshot_totals.json"), limits.maxPayloadBytes),
            limits.maxJsonDepth) as? Map<*, *> ?: invalid()
        requireKeys(totals, setOf("snapshotId", "snapshotAtUtc", "recordCounts", "cashBalanceMinorByCurrency"))
        if (totals["snapshotId"] != manifest.snapshotId || totals["snapshotAtUtc"] != manifest.snapshotAtUtc) summaryMismatch()
        val declaredCounts = totals["recordCounts"] as? Map<*, *> ?: invalid()
        counts.filterKeys { it != "verification/snapshot_totals.json" }.forEach { (path, count) ->
            if (declaredCounts[path] != count.toString()) summaryMismatch()
        }
        val declaredCash = totals["cashBalanceMinorByCurrency"] as? Map<*, *> ?: invalid()
        val actualCash = linkedMapOf<String, String>()
        sql.query("SELECT currency_code,COALESCE(SUM(balance_minor),0) FROM cash_accounts GROUP BY currency_code ORDER BY currency_code")
            .use { cursor -> while (cursor.moveToNext()) actualCash[cursor.getString(0)] = cursor.getLong(1).toString() }
        if (declaredCash != actualCash) summaryMismatch()
        val state = db.statistics().state()
        if (state != null && state.rule_version !in BackupContract.RESTORABLE_HISTORICAL_VALUATION_RULES) incompatible()
    }

    private fun validateWalletCards(query: (String) -> android.database.Cursor) {
        query("SELECT face_style,image_key FROM wallet_cards WHERE face_style IS NOT NULL").use { cursor ->
            while (cursor.moveToNext()) {
                val decoded = runCatching { dev.valnook.domain.model.WalletFaceStyle.decode(cursor.getString(0)) }
                if (!cursor.isNull(1) || decoded.isFailure) invalid()
            }
        }
        val sqlText = "SELECT name,display_order,revision,binding_lost,bound_cash_account_id,bound_account_id FROM wallet_cards"
        query(sqlText).use { cursor ->
            val orders = mutableSetOf<Long>()
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                val hasCash = !cursor.isNull(4)
                val hasAccount = !cursor.isNull(5)
                if (runCatching { dev.valnook.domain.model.WalletRules.name(name) }.getOrNull() != name ||
                    cursor.getLong(1) < 0 || !orders.add(cursor.getLong(1)) || cursor.getLong(2) < 1 ||
                    (hasCash && hasAccount) ||
                    (cursor.getInt(3) == 1 && (hasCash || hasAccount))) invalid()
            }
        }
    }

    /** The default group must exist with its reserved empty name, and every account must belong to a stored group. */
    private fun validateAccountGroups(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        var hasDefault = false
        val orders = mutableSetOf<Long>()
        db.query("SELECT id,name,display_order FROM account_groups").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                if (cursor.getLong(0) == AccountGroupEntity.DEFAULT_ID) {
                    hasDefault = true
                    if (name.isNotEmpty()) invalid()
                } else if (runCatching { AccountGroupRules.name(name) }.getOrNull() != name) invalid()
                if (cursor.getLong(2) < 0 || !orders.add(cursor.getLong(2))) invalid()
            }
        }
        if (!hasDefault) invalid()
        db.query("SELECT 1 FROM savings_accounts a LEFT JOIN account_groups g ON g.id=a.group_id WHERE g.id IS NULL LIMIT 1")
            .use { if (it.moveToFirst()) relationship() }
    }

    /** Every history row belongs to the archive's base currency and holds a plain positive rate published on or before its day. */
    private fun validateFxHistory(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val base = db.query("SELECT base_currency FROM app_settings LIMIT 1").use {
            if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
        }
        db.query("SELECT base_currency,quote_currency,local_day,source_date,rate,fetched_at_ms FROM fx_rate_history").use { cursor ->
            while (cursor.moveToNext()) {
                val rate = cursor.getString(4)
                if (cursor.getString(0) != base || cursor.getString(1) == base ||
                    cursor.getLong(3) > cursor.getLong(2) || cursor.getLong(3) < MIN_FX_DAY || cursor.getLong(2) > MAX_FX_DAY ||
                    cursor.getLong(5) < 0 || rate.length > 64 || !FX_RATE.matches(rate) || BigDecimal(rate).signum() <= 0) invalid()
            }
        }
    }

    /** Categories two levels deep with known presets, and bills whose fields agree with their type. */
    private fun validateBills(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val kinds = mutableMapOf<Long, Pair<String, Long?>>()
        db.query("""SELECT id,kind,parent_id,builtin_key,custom_name,icon_key,color_key,sort_order,revision
            FROM bill_categories""").use { cursor ->
            while (cursor.moveToNext()) {
                val kind = cursor.getString(1)
                val builtin = if (cursor.isNull(3)) null else cursor.getString(3)
                val custom = if (cursor.isNull(4)) null else cursor.getString(4)
                if (kind !in BillCategoryKind.entries.map { it.name } ||
                    (builtin != null && BillCategoryPresets.preset(builtin)?.kind?.name != kind) ||
                    (builtin == null && custom == null) ||
                    (custom != null && runCatching { BillRules.categoryName(custom) }.getOrNull() != custom) ||
                    !BILL_ICON.matches(cursor.getString(5)) || cursor.getString(6) !in BillColors.keys ||
                    cursor.getLong(7) < 0 || cursor.getLong(8) < 1) invalid()
                kinds[cursor.getLong(0)] = kind to if (cursor.isNull(2)) null else cursor.getLong(2)
            }
        }
        kinds.values.forEach { (kind, parent) ->
            if (parent != null) kinds[parent]?.let { (parentKind, grandparent) ->
                if (parentKind != kind || grandparent != null) invalid()
            } ?: relationship()
        }
        val types = BillType.entries.map { it.name }
        db.query("""SELECT type,amount_minor,discount_minor,account_amount_minor,rate,rate_source,transfer_kind,
            cash_account_id,to_cash_account_id,to_amount_minor,fee_minor,category_id,sub_category_id,reimburse_state,
            counterparty,note,revision,currency_code,account_currency_code,to_currency_code FROM bill_entries""").use { cursor ->
            while (cursor.moveToNext()) {
                val type = cursor.getString(0)
                val rate = cursor.getString(4)
                val transfer = if (cursor.isNull(6)) null else cursor.getString(6)
                val category = if (cursor.isNull(11)) null else kinds[cursor.getLong(11)]
                val sub = if (cursor.isNull(12)) null else kinds[cursor.getLong(12)]
                if (type !in types || cursor.getLong(1) <= 0 || cursor.getLong(2) < 0 || cursor.getLong(2) >= cursor.getLong(1) ||
                    cursor.getLong(3) <= 0 || rate.length > 64 || !FX_RATE.matches(rate) || BigDecimal(rate).signum() <= 0 ||
                    cursor.getString(5) !in BillRateSource.entries.map { it.name } ||
                    cursor.getString(13) !in ReimburseState.entries.map { it.name } ||
                    cursor.getString(14).length > 200 || cursor.getString(15).length > BillRules.MAX_NOTE_LENGTH ||
                    cursor.getLong(16) < 1) invalid()
                if (type == BillType.TRANSFER.name) {
                    if (transfer !in TransferKind.entries.map { it.name } || !cursor.isNull(11) || !cursor.isNull(12) ||
                        // Only a transfer to an outside account has no receiving side of the user's.
                        (transfer != TransferKind.TO_EXTERNAL.name) != (!cursor.isNull(19) && !cursor.isNull(9)) ||
                        cursor.getString(17) != cursor.getString(18) ||
                        // A fee may be negative but never takes the whole amount out of the transfer.
                        cursor.getLong(10) <= -cursor.getLong(1)) invalid()
                } else {
                    // An expense or income names a top-level category of its own kind and, optionally, one of its subcategories.
                    if (transfer != null || !cursor.isNull(8) || !cursor.isNull(9) || !cursor.isNull(19) || cursor.getLong(10) != 0L) invalid()
                    if (type == BillType.EXPENSE.name || type == BillType.INCOME.name) {
                        if (category == null || category.first != type || category.second != null ||
                            (sub != null && sub.second != cursor.getLong(11))) invalid()
                    }
                }
            }
        }
        db.query("SELECT 1 FROM bill_entries WHERE account_deleted<>0 AND (cash_account_id IS NOT NULL OR type='TRANSFER') LIMIT 1")
            .use { if (it.moveToFirst()) invalid() }
        // Refunds and reimbursements hang off an expense, in its currency (a reimbursement off one to be paid back);
        // no other bill has a parent, and only an expense is to be paid back.
        db.query("""SELECT 1 FROM bill_entries c LEFT JOIN bill_entries p ON p.id=c.parent_id
            WHERE (c.type IN ('REFUND','REIMBURSEMENT') AND (p.id IS NULL OR p.type<>'EXPENSE' OR
                p.currency_code<>c.currency_code OR c.discount_minor<>0 OR c.reimbursable<>0 OR
                (c.type='REIMBURSEMENT' AND c.is_deleted=0 AND p.reimbursable=0)))
               OR (c.type NOT IN ('REFUND','REIMBURSEMENT') AND c.parent_id IS NOT NULL)
               OR (c.reimbursable<>0 AND c.type<>'EXPENSE') LIMIT 1""").use { if (it.moveToFirst()) relationship() }
        // Pictures sit on a bill other than a refund or reimbursement, at most four each, with figures a stored picture has.
        db.query("SELECT image_key,byte_size,width,height,sort_order FROM bill_attachments").use { cursor ->
            while (cursor.moveToNext()) {
                val image = BillImage(cursor.getString(0), cursor.getLong(1), cursor.getLong(2).toIntOrMax(), cursor.getLong(3).toIntOrMax())
                if (!BillImageRules.valid(image) || cursor.getLong(4) !in 0 until BillImageRules.MAX_PER_BILL) invalid()
            }
        }
        db.query("""SELECT 1 FROM bill_attachments a LEFT JOIN bill_entries b ON b.id=a.bill_id
            WHERE b.id IS NULL OR b.type IN ('REFUND','REIMBURSEMENT') LIMIT 1""").use { if (it.moveToFirst()) relationship() }
        // Tags: names a tag can have, keyed as the app keys them (the unique index then refuses names that clash), a
        // known colour, and no more than the app allows.
        var tags = 0
        db.query("SELECT name,normalized_name,color_key,sort_order,revision FROM bill_tags").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                if (++tags > BillTagRules.MAX_TAGS || runCatching { BillTagRules.name(name) }.getOrNull() != name ||
                    cursor.getString(1) != labelKey(name) || cursor.getString(2) !in BillColors.keys ||
                    cursor.getLong(3) < 0 || cursor.getLong(4) < 1) invalid()
            }
        }
        // A tag sits on an expense, income or transfer that exists, at most ten to a bill.
        db.query("""SELECT 1 FROM bill_tag_links l LEFT JOIN bill_entries b ON b.id=l.bill_id LEFT JOIN bill_tags t ON t.id=l.tag_id
            WHERE b.id IS NULL OR t.id IS NULL OR b.type IN ('REFUND','REIMBURSEMENT') LIMIT 1""").use { if (it.moveToFirst()) relationship() }
        db.query("SELECT 1 FROM bill_tag_links GROUP BY bill_id HAVING COUNT(*)>? LIMIT 1",
            arrayOf(BillTagRules.MAX_PER_BILL)).use { if (it.moveToFirst()) invalid() }
        // AI settings: only row 1, with text a saved form could hold. Default ids may point at nothing; they fall back.
        db.query("""SELECT id,base_url,model,extra_params,thinking_off_params,thinking_on_params,default_time_minutes,
            my_rules,user_nickname,ai_nickname FROM ai_settings""").use { cursor ->
            while (cursor.moveToNext()) {
                val url = cursor.getString(1)
                if (cursor.getLong(0) != 1L || (url.isNotEmpty() && !AiConnection.validBaseUrl(url)) ||
                    cursor.getString(2).length > AiRules.MODEL_MAX || (3..5).any { !AiJson.validParams(cursor.getString(it)) } ||
                    cursor.getLong(6) !in 0 until 24 * 60 || cursor.getString(7).length > AiRules.MY_RULES_MAX ||
                    (8..9).any { cursor.getString(it).length > AiRules.NICKNAME_MAX }) invalid()
            }
        }
        // A bill's cash entries point at a bill that exists.
        db.query("""SELECT 1 FROM cash_entries e WHERE e.source_kind IN ('BILL','BILL_TRANSFER_IN')
            AND (e.source_id IS NULL OR NOT EXISTS (SELECT 1 FROM bill_entries b WHERE b.id=e.source_id)) LIMIT 1""")
            .use { if (it.moveToFirst()) relationship() }
    }

    /** Validates recurring bills, their tag links, and bill_entries source references via Room DAOs. */
    private suspend fun validateRecurringBills(db: ValnookDatabase) {
        val units = RepeatUnit.entries.map { it.name }.toSet()
        val states = RecurringState.entries.map { it.name }.toSet()
        val reasons = RecurringPauseReason.entries.map { it.name }.toSet()
        val types = setOf(BillType.EXPENSE.name, BillType.INCOME.name, BillType.TRANSFER.name)
        val rows = db.recurring().all()
        if (rows.size > RecurringBillRules.MAX_ITEMS) invalid()
        val byId = rows.associate { it.recurring.id to it.recurring }
        val tagIds = db.bills().tags().map { it.id }.toSet()
        rows.forEach { row ->
            val r = row.recurring
            val validRule = r.repeat_unit in units &&
                r.repeat_every in 1..RecurringBillRules.MAX_EVERY &&
                r.time_minutes in 0..RecurringBillRules.MAX_TIME_MINUTES &&
                (!r.month_end || r.repeat_unit == RepeatUnit.MONTH.name || r.repeat_unit == RepeatUnit.YEAR.name) &&
                !(r.end_epoch_day != null && r.end_count != null) &&
                (r.end_epoch_day == null || r.end_epoch_day >= r.anchor_epoch_day) &&
                (r.end_count == null || r.end_count in 1..RecurringBillRules.MAX_END_COUNT)
            if (r.uid.isBlank() || runCatching { RecurringBillRules.name(r.name) }.getOrNull() != r.name ||
                r.type !in types || r.amount_minor <= 0 || !validRule || r.next_index < 0 ||
                r.state !in states ||
                (r.state == RecurringState.PAUSED.name && r.pause_reason !in reasons) ||
                (r.state != RecurringState.PAUSED.name && r.pause_reason != null) ||
                r.revision < 1 || r.note.length > BillRules.MAX_NOTE_LENGTH || r.counterparty.length > 200) invalid()
            val linkedTags = row.tag_ids?.split(',')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty()
            if (linkedTags.size > BillTagRules.MAX_PER_BILL) invalid()
            if (linkedTags.any { it !in tagIds }) relationship()
        }
        db.recurring().billsWithRecurringSource().forEach { b ->
            if ((b.recurring_id == null) != (b.recurring_index == null)) relationship()
            val rec = b.recurring_id?.let(byId::get) ?: relationship()
            val idx = b.recurring_index ?: relationship()
            if (idx < 0 || idx >= rec.next_index) relationship()
        }
    }

    /**
     * The same rules as saving a card: a limit source may be in any main account and must have its own limit; a source
     * in another currency needs a ratio above zero, one in the same currency none.
     */
    private fun validateCreditAccounts(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.query("""SELECT 1 FROM credit_account_profiles p
            JOIN cash_accounts a ON a.id=p.account_id
            LEFT JOIN credit_account_profiles source ON source.account_id=p.limit_source_account_id
            LEFT JOIN cash_accounts source_account ON source_account.id=p.limit_source_account_id
            WHERE p.statement_day NOT BETWEEN 1 AND 31
               OR p.due_rule_type NOT IN ('AFTER_STATEMENT_DAYS','FIXED_DAY_OF_MONTH')
               OR (p.due_rule_type='AFTER_STATEMENT_DAYS' AND p.due_rule_value NOT BETWEEN 1 AND 365)
               OR (p.due_rule_type='FIXED_DAY_OF_MONTH' AND p.due_rule_value NOT BETWEEN 1 AND 31)
               OR (p.limit_source_account_id IS NULL AND (p.credit_limit_minor IS NULL OR p.credit_limit_minor<0))
               OR (p.limit_source_account_id IS NOT NULL AND p.credit_limit_minor IS NOT NULL)
               OR p.limit_source_account_id=p.account_id
               OR (p.limit_source_account_id IS NOT NULL AND source.account_id IS NULL)
               OR (p.limit_source_account_id IS NOT NULL AND source.limit_source_account_id IS NOT NULL)
               OR (p.limit_source_account_id IS NOT NULL AND (source.credit_limit_minor IS NULL OR source.credit_limit_minor<0))
               OR (p.limit_source_account_id IS NOT NULL AND source_account.currency_code=a.currency_code
                   AND p.limit_ratio_e8 IS NOT NULL)
               OR (p.limit_source_account_id IS NOT NULL AND source_account.currency_code!=a.currency_code
                   AND p.limit_ratio_e8 IS NULL)
               OR (p.limit_ratio_e8 IS NOT NULL AND (p.limit_ratio_e8<=0 OR p.limit_source_account_id IS NULL))
               OR ((p.temp_limit_delta_minor IS NULL) != (p.temp_limit_end_epoch_day IS NULL))
               OR (p.temp_limit_delta_minor IS NOT NULL AND (p.temp_limit_delta_minor<=0 OR p.limit_source_account_id IS NOT NULL))
            LIMIT 1""").use { if (it.moveToFirst()) relationship() }
        db.query("""SELECT 1 FROM credit_account_profiles root
            JOIN credit_account_profiles child ON child.limit_source_account_id=root.account_id
            WHERE root.limit_source_account_id IS NOT NULL LIMIT 1""")
            .use { if (it.moveToFirst()) relationship() }
    }

    /** Moving-average chain under one cost rule. Rule 4 booked purchases at the rounded cash amount. */
    private class CostChain(private val rule: Int) {
        var remaining: BigDecimal = BigDecimal.ZERO
        var realized: BigDecimal = BigDecimal.ZERO

        fun buy(quantityE8: Long, priceE8: Long, amount: BigDecimal, fee: BigDecimal) {
            val cost = if (rule == 4) amount
                else BigDecimal.valueOf(quantityE8, 8).multiply(BigDecimal.valueOf(priceE8, 8))
            remaining = remaining.add(cost).add(fee)
        }

        fun dividend(amount: BigDecimal) { realized = realized.add(amount) }

        fun sell(quantityE8: Long, heldE8: Long, amount: BigDecimal, fee: BigDecimal) {
            val allocated = if (quantityE8 == heldE8) remaining else remaining
                .multiply(BigDecimal.valueOf(quantityE8))
                .divide(BigDecimal.valueOf(heldE8), 32, RoundingMode.HALF_UP)
            realized = realized.add(amount.subtract(fee).subtract(allocated))
            remaining = if (quantityE8 == heldE8) BigDecimal.ZERO else remaining.subtract(allocated)
        }
    }

    /**
     * Verifies every declared position cost under the archive's rule and returns
     * `[remaining_cost, realized_profit, id]` re-derived under the current rule.
     */
    private fun validatePositionCosts(db: androidx.sqlite.db.SupportSQLiteDatabase, rule: Int): List<Array<Any?>> {
        val rederived = mutableListOf<Array<Any?>>()
        db.query("""SELECT p.id,p.holding_quantity_e8,p.remaining_cost,p.realized_profit,
            p.chronology_valid,p.position_state,c.fraction_digits,t.id,t.direction,t.quantity_e8,
            t.amount_minor,t.fee_minor,t.is_deleted,t.execution_price_e8
            FROM investments p JOIN instruments i ON i.id=p.instrument_id
            JOIN currencies c ON c.code=i.currency_code
            LEFT JOIN investment_trades t ON t.investment_id=p.id
            ORDER BY p.id,t.occurred_at_ms,t.id""").use { cursor ->
            var positionId = Long.MIN_VALUE
            var declaredHolding = 0L
            var declaredCost: BigDecimal? = null
            var declaredRealized: BigDecimal? = null
            var declaredValid = false
            var declaredState = ""
            var fractionDigits = 0
            var quantity = 0L
            var declared = CostChain(rule)
            var latest = CostChain(BackupContract.POSITION_COST_RULE)
            var hasTrade = false
            var bought = false
            fun finish() {
                if (positionId == Long.MIN_VALUE) return
                val expectedState = if (quantity > 0) "HOLDING" else if (hasTrade) "CLOSED" else "PENDING"
                if (!declaredValid || quantity != declaredHolding || declaredCost == null || declaredRealized == null ||
                    declared.remaining.compareTo(declaredCost) != 0 || declared.realized.compareTo(declaredRealized) != 0 ||
                    declaredState != expectedState) summaryMismatch()
                rederived += arrayOf(latest.remaining.stripTrailingZeros().toPlainString(),
                    latest.realized.stripTrailingZeros().toPlainString(), positionId)
            }
            while (cursor.moveToNext()) {
                val current = cursor.getLong(0)
                if (current != positionId) {
                    finish()
                    positionId = current
                    declaredHolding = cursor.getLong(1)
                    declaredCost = portableDecimal(if (cursor.isNull(2)) null else cursor.getString(2))
                    declaredRealized = portableDecimal(if (cursor.isNull(3)) null else cursor.getString(3))
                    declaredValid = cursor.getInt(4) != 0
                    declaredState = cursor.getString(5)
                    fractionDigits = cursor.getInt(6)
                    quantity = 0L
                    declared = CostChain(rule)
                    latest = CostChain(BackupContract.POSITION_COST_RULE)
                    hasTrade = false
                    bought = false
                }
                if (cursor.isNull(7) || cursor.getInt(12) != 0) continue
                hasTrade = true
                val direction = cursor.getString(8)
                val tradeQuantity = cursor.getLong(9)
                val amount = BigDecimal.valueOf(cursor.getLong(10), fractionDigits)
                val fee = BigDecimal.valueOf(cursor.getLong(11), fractionDigits)
                // A dividend moves no units, has no fee, and follows a purchase.
                if (direction == "DIVIDEND") {
                    if (tradeQuantity != 0L || cursor.getLong(11) != 0L || cursor.getLong(10) <= 0 || !bought) invalid()
                    declared.dividend(amount)
                    latest.dividend(amount)
                    continue
                }
                if (tradeQuantity <= 0) invalid()
                if (direction == "BUY") {
                    bought = true
                    quantity = checkedAdd(quantity, tradeQuantity)
                    declared.buy(tradeQuantity, cursor.getLong(13), amount, fee)
                    latest.buy(tradeQuantity, cursor.getLong(13), amount, fee)
                } else if (direction == "SELL") {
                    if (quantity <= 0 || tradeQuantity > quantity) invalid()
                    declared.sell(tradeQuantity, quantity, amount, fee)
                    latest.sell(tradeQuantity, quantity, amount, fee)
                    quantity -= tradeQuantity
                } else invalid()
            }
            finish()
        }
        return rederived
    }

    private fun portableDecimal(raw: String?): BigDecimal? {
        if (raw == null || raw.length > 128) return null
        return raw.toBigDecimalOrNull()?.takeIf { it.precision() <= 40 } ?: invalid()
    }

    private fun readLinesBounded(file: File, action: (String) -> Unit) {
        FileInputStream(file).use { input ->
            val line = ByteArrayOutputStream()
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                // Whole runs between line breaks are copied at once rather than byte by byte.
                var start = 0
                for (index in 0 until read) {
                    if (buffer[index] != '\n'.code.toByte()) continue
                    line.write(buffer, start, index - start)
                    if (line.size() > limits.maxJsonLineBytes) limit()
                    if (line.size() > 0) action(decodeUtf8(line.toByteArray()).removeSuffix("\r"))
                    line.reset()
                    start = index + 1
                }
                line.write(buffer, start, read - start)
                if (line.size() > limits.maxJsonLineBytes) limit()
            }
            if (line.size() > 0) action(decodeUtf8(line.toByteArray()).removeSuffix("\r"))
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: Exception) {
        throw PortabilityException(PortabilityErrorCode.INVALID_DATA, error)
    }

    private fun readTextBounded(file: File, maxBytes: Long): String {
        if (file.length() > maxBytes || file.length() > Int.MAX_VALUE) limit()
        return decodeUtf8(file.readBytes())
    }

    private fun insert(db: ValnookDatabase, table: String, values: ContentValues) {
        val result = db.openHelper.writableDatabase.insert(table, SQLiteDatabase.CONFLICT_ABORT, values)
        if (result == -1L) relationship()
    }

    /** The pages a backup's navigation lists: the wallet arrived with data schema 6, bills with 11, calendar with 25. */
    private fun validateNavigation(order: String, visible: String) {
        val orderValues = order.split(',')
        val all = setOf("ACCOUNTS", "INVESTMENTS", "STATISTICS", "SETTINGS") +
            (if ("WALLET" in orderValues) setOf("WALLET") else emptySet()) +
            (if ("BILLS" in orderValues) setOf("BILLS") else emptySet()) +
            (if ("CALENDAR" in orderValues) setOf("CALENDAR") else emptySet())
        if ("BILLS" in orderValues && "WALLET" !in orderValues) invalid()
        if ("CALENDAR" in orderValues && "BILLS" !in orderValues) invalid()
        val visibleValues = visible.split(',').filter(String::isNotBlank)
        if (orderValues.toSet() != all || orderValues.size != all.size ||
            visibleValues.any { it !in all } || visibleValues.toSet().size != visibleValues.size ||
            "SETTINGS" !in visibleValues) invalid()
    }

    private fun enumValue(map: Map<*, *>, key: String, allowed: Set<String>): String {
        val value = map[key] as? String ?: invalid()
        if (value !in allowed) invalid()
        return value
    }

    private fun long(map: Map<*, *>, key: String): Long = stringLong(map[key])
    private fun stringLong(value: Any?): Long {
        val raw = value as? String ?: invalid()
        if (!LONG.matches(raw)) invalid()
        return raw.toLongOrNull() ?: invalid()
    }
    private fun number(map: Map<*, *>, key: String): Long =
        ((map[key] as? PortableJson.JsonNumber)?.raw ?: invalid()).toLongOrNull() ?: invalid()
    private fun bool(map: Map<*, *>, key: String): Int = if (map[key] as? Boolean ?: invalid()) 1 else 0
    private fun nullableLong(values: ContentValues, key: String, value: Any?) {
        if (value == null) values.putNull(key) else values.put(key, stringLong(value))
    }
    private fun requireKeys(value: Map<*, *>, expected: Set<String>) { if (value.keys != expected) invalid() }
    private fun displayName(value: String): String = value.substringAfterLast('/').substringAfterLast('\\').take(200)
    private fun checkedAdd(left: Long, right: Long): Long = try { Math.addExact(left, right) } catch (_: ArithmeticException) { limit() }
    private fun mapError(error: Exception): Exception = when (error) {
        is PortabilityException -> error
        is java.io.IOException -> PortabilityException(PortabilityErrorCode.INVALID_ARCHIVE, error)
        else -> PortabilityException(PortabilityErrorCode.INVALID_DATA, error)
    }
    private fun invalid(): Nothing = throw PortabilityException(PortabilityErrorCode.INVALID_DATA)
    /** Out-of-range values become one no picture can have, so they fail the check. */
    private fun Long.toIntOrMax(): Int = if (this in 0..Int.MAX_VALUE) toInt() else Int.MAX_VALUE
    private fun relationship(): Nothing = throw PortabilityException(PortabilityErrorCode.RELATIONSHIP_ERROR)
    private fun mismatch(): Nothing = throw PortabilityException(PortabilityErrorCode.HASH_MISMATCH)
    private fun summaryMismatch(): Nothing = throw PortabilityException(PortabilityErrorCode.SUMMARY_MISMATCH)
    private fun incompatible(): Nothing = throw PortabilityException(PortabilityErrorCode.INCOMPATIBLE_VERSION)
    private fun limit(): Nothing = throw PortabilityException(PortabilityErrorCode.LIMIT_EXCEEDED)

    private companion object {
        val LONG = Regex("-?(0|[1-9][0-9]*)")
        val FX_RATE = Regex("[0-9]+(?:\\.[0-9]+)?")
        val BILL_ICON = Regex("[a-z0-9][a-z0-9-]{0,47}")
        val MIN_FX_DAY = java.time.LocalDate.of(1900, 1, 1).toEpochDay()
        val MAX_FX_DAY = java.time.LocalDate.of(2999, 12, 31).toEpochDay()
        const val COPY_BUFFER_SIZE = 64 * 1024
    }
}
