package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.valnook.data.database.FxLocalStateEntity
import dev.valnook.data.database.FxRateHistoryEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.ArchiveManifest
import dev.valnook.data.portability.BackupReadLimits
import dev.valnook.data.portability.CompatibilityRules
import dev.valnook.data.portability.PayloadFileInfo
import dev.valnook.data.portability.PortableJson
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.portability.RestoreImporter
import dev.valnook.data.portability.RestorePoint
import dev.valnook.data.repository.RoomCash
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomSettings
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.data.transaction.TransactionPoint
import dev.valnook.data.appearance.SessionAppearanceStore
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.model.AppThemeMode
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.Direction
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.CreditAccountInput
import dev.valnook.domain.model.CreditDueRule
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.portability.BACKUP_DATA_SCHEMA_VERSION
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.repository.*
import dev.valnook.domain.money.DecimalRules
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import dev.valnook.data.portability.BackupContract
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupPortabilityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-10-03T08:30:00Z"), ZoneId.of("Asia/Hong_Kong"))
    private val databases = mutableListOf<Pair<String, ValnookDatabase>>()

    @Before fun cleanPortabilityCache() {
        context.cacheDir.resolve("valnook-portability").deleteRecursively()
    }

    @After fun closeDatabases() {
        databases.forEach { (name, database) -> database.close(); context.deleteDatabase(name) }
        context.cacheDir.resolve("valnook-portability").deleteRecursively()
    }

    @Test fun portable_backup_round_trips_authoritative_rows_and_excel_is_a_real_workbook() = runBlocking {
        val source = database("source")
        val sourceCommands = RoomFinancialCommands(source, clock)
        val accountId = sourceCommands.execute(SaveAccount(testOperationId(), null, null,
            "=安全名称", "Unicode 备注 中文", listOf(CashBalanceChange("CNY", -12345, null,
                name = "现金账户", note = "允许负余额", includeInAvailableCash = false, showOnAccountsPage = false)),
            showDepositSummary = false, showInvestmentSummary = false)).id
        val secondAccountId = sourceCommands.execute(SaveAccount(testOperationId(), null, null,
            "Schwab", "+formula-looking note", listOf(
                CashBalanceChange("USD", 0, null, name = "Brokerage cash"),
                CashBalanceChange("USD", 98765, null, name = "Settlement cash")
            ))).id
        val thirdAccountId = sourceCommands.execute(SaveAccount(testOperationId(), null, null,
            "汇丰香港", "@not-a-formula", listOf(CashBalanceChange("HKD", 54321, null,
                name = "港币现金")))).id
        val firstOwner = requireNotNull(source.accounts().account(accountId))
        sourceCommands.execute(SaveAccount(testOperationId(), accountId, firstOwner.revision, firstOwner.name, firstOwner.note,
            listOf(BalanceAccountChange("CNY", -63_284, null, name = "Visa 主卡", type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(0, 12, CreditDueRule.AfterStatementDays(20), null)))))
        val creditRoot = RoomOverview(source).snapshot().cash.single { it.name == "Visa 主卡" }.id
        val refreshedFirstOwner = requireNotNull(source.accounts().account(accountId))
        sourceCommands.execute(SaveAccount(testOperationId(), accountId, refreshedFirstOwner.revision,
            refreshedFirstOwner.name, refreshedFirstOwner.note,
            listOf(BalanceAccountChange("CNY", -20_000, null, name = "Visa 附属卡", type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(null, 12, CreditDueRule.FixedDayOfMonth(5), creditRoot)))))
        val typeId = sourceCommands.testType("股票")
        val instrumentId = sourceCommands.testInstrument("平安银行", "000001.SZ", typeId, "CNY", 1_468_200_000_00L)
        val positionId = sourceCommands.execute(CreateInvestmentPosition(testOperationId(), accountId, instrumentId)).id
        sourceCommands.execute(RecordInvestmentTrade(testOperationId(), positionId, Direction.BUY,
            123_456_789L, 100_123_456_78L, clock.millis() - 86_400_000L, false, fee_minor = 37))
        sourceCommands.execute(RecordInvestmentTrade(testOperationId(), positionId, Direction.SELL,
            23_456_789L, 110_000_000_00L, clock.millis() - 43_200_000L, false, fee_minor = 19))
        val sharedPositionId = sourceCommands.execute(
            CreateInvestmentPosition(testOperationId(), secondAccountId, instrumentId)).id
        sourceCommands.execute(RecordInvestmentTrade(testOperationId(), sharedPositionId, Direction.BUY,
            10_000_000L, 99_000_000_00L, clock.millis() - 72_000_000L, false, fee_minor = 5))
        sourceCommands.execute(RecordInvestmentTrade(testOperationId(), sharedPositionId, Direction.SELL,
            10_000_000L, 101_000_000_00L, clock.millis() - 36_000_000L, false, fee_minor = 7))
        val sharedPriceOperation = testOperationId()
        // A price update reaches every account holding the instrument.
        val instrument = requireNotNull(source.instruments().instrument(instrumentId))
        sourceCommands.execute(UpdateInstrumentPrices(sharedPriceOperation,
            listOf(InstrumentPriceChange(instrumentId, instrument.revision, 1_500_000_00L))))
        source.openHelper.readableDatabase.query(
            """SELECT COUNT(*) FROM audit_event_accounts a JOIN audit_events e ON e.event_id=a.event_id
                WHERE e.operation_id=?""", arrayOf(sharedPriceOperation)
        ).use { assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0)) }
        sourceCommands.execute(OpenTermDeposit(testOperationId(), thirdAccountId, "HKD", 88_800,
            350_000_000L, java.time.LocalDate.of(2026, 1, 15).toEpochDay(),
            java.time.LocalDate.of(2027, 1, 15).toEpochDay(), false))
        RoomSettings(source, clock).applyChange(SaveFinancialSettings(0, Currency.of("CNY"), emptyList()))

        val sourceEngine = engine(source)
        val backupOutput = ByteArrayOutputStream()
        val backup = sourceEngine.createBackup(UUID.randomUUID().toString(), backupOutput) {}
        assertTrue(backup.byteCount > 0)
        assertTrue(backup.recordCount > 0)
        val packageBytes = backupOutput.toByteArray()
        PlatformTestStorageRegistry.getInstance().openOutputFile("synthetic-roundtrip.val_backup").use {
            it.write(packageBytes)
        }
        val entries = zipEntries(packageBytes)
        assertTrue("manifest.json" in entries)
        assertTrue("data/audit_events.jsonl" in entries)
        assertTrue("data/credit_account_profiles.jsonl" in entries)
        assertTrue("verification/snapshot_totals.json" in entries)
        val termRows = zipText(packageBytes, "data/term_deposits.jsonl")
        assertTrue(termRows.contains("\"start_date\":\"2026-01-15\""))
        assertTrue(termRows.contains("\"end_date\":\"2027-01-15\""))
        assertFalse(termRows.contains("start_epoch_day"))

        val target = database("target")
        RoomFinancialCommands(target, clock).testAccount("must be replaced")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(packageBytes), "roundtrip.val_backup") {}
        try {
            assertEquals(3, targetEngine.preview(staged).accountCount)
            targetEngine.commitRestore(staged) {}
        } finally {
            targetEngine.close(staged)
        }

        val restored = RoomOverview(target).snapshot()
        assertEquals(listOf("=安全名称", "Schwab", "汇丰香港"), restored.accounts.map { it.name })
        assertEquals(
            -12345L,
            restored.cash.single { it.account_id == accountId && it.name == "现金账户" }.balance_minor,
        )
        assertFalse(restored.accounts.first { it.id == accountId }.showDepositSummary)
        assertFalse(restored.accounts.first { it.id == accountId }.showInvestmentSummary)
        assertFalse(restored.cash.single { it.name == "现金账户" }.includeInAvailableCash)
        assertFalse(restored.cash.single { it.name == "现金账户" }.showOnAccountsPage)
        assertEquals(0L, restored.cash.first { it.id == creditRoot }.creditProfile!!.creditLimitMinor)
        assertEquals(6, restored.cash.size)
        assertEquals(2, restored.cash.count { it.type == BalanceAccountType.CREDIT })
        val restoredChild = restored.cash.single { it.name == "Visa 附属卡" }
        assertEquals(creditRoot, restoredChild.creditProfile?.limitSourceAccountId)
        assertEquals(100_000_000L, restored.positions.first { it.id == positionId }.holding_quantity_e8)
        assertEquals(0L, restored.positions.first { it.id == sharedPositionId }.holding_quantity_e8)
        assertEquals(1, restored.deposits.size)
        assertEquals(37L, target.trades().trade(1)!!.fee_minor)
        assertEquals("CNY", restored.settings.baseCurrency!!.code)
        target.openHelper.readableDatabase.query("SELECT COUNT(*) FROM audit_events").use {
            assertTrue(it.moveToFirst()); assertTrue(it.getInt(0) >= 6)
        }

        val normalizedOutput = ByteArrayOutputStream()
        targetEngine.createBackup(UUID.randomUUID().toString(), normalizedOutput) {}
        val normalizedPayload = zipPayload(normalizedOutput.toByteArray())
        val sourcePayload = zipPayload(packageBytes)
        assertEquals(sourcePayload.keys, normalizedPayload.keys)
        sourcePayload.forEach { (path, bytes) ->
            assertArrayEquals("Normalized payload differs at $path", bytes, normalizedPayload[path])
        }

        val workbookOutput = ByteArrayOutputStream()
        val workbook = targetEngine.exportWorkbook(UUID.randomUUID().toString(), AppLanguage.ZH_HANS,
            false, workbookOutput) {}
        assertTrue(workbook.byteCount > 0)
        val workbookBytes = workbookOutput.toByteArray()
        PlatformTestStorageRegistry.getInstance().openOutputFile("synthetic-report.xlsx").use {
            it.write(workbookBytes)
        }
        val workbookEntries = zipEntries(workbookBytes)
        assertTrue("[Content_Types].xml" in workbookEntries)
        assertTrue("xl/workbook.xml" in workbookEntries)
        // The summary, two sheets per account and the bills sheet.
        assertEquals(8, workbookEntries.count { it.startsWith("xl/worksheets/sheet") })
        val workbookXml = zipText(workbookBytes, "xl/worksheets/sheet1.xml")
        assertTrue(workbookXml.contains("仅供分析"))
        assertTrue(workbookXml.contains("信用账户数"))
        assertFalse(workbookXml.contains("<f>"))
        assertTrue(workbookXml.contains("<hyperlink"))
        target.openHelper.readableDatabase.query(
            "SELECT event_schema_version,correlation_id,business_local_date FROM audit_events WHERE operation_id IS NOT NULL ORDER BY recorded_at_ms LIMIT 1"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
            assertTrue(it.getString(1).isNotBlank())
        }
    }

    @Test fun empty_english_workbook_is_valid_with_the_summary_and_bills_sheets() = runBlocking {
        val output = ByteArrayOutputStream()
        engine(database("empty-workbook")).exportWorkbook(
            UUID.randomUUID().toString(), AppLanguage.ENGLISH, false, output
        ) {}
        val bytes = output.toByteArray()
        assertEquals(2, zipEntries(bytes).count { it.startsWith("xl/worksheets/sheet") })
        val summary = zipText(bytes, "xl/worksheets/sheet1.xml")
        assertTrue(summary.contains("For analysis only"))
        assertFalse(summary.contains("<f>"))
        // The bills sheet keeps its earlier columns and ends with the tags.
        val bills = zipText(bytes, "xl/worksheets/sheet2.xml")
        assertTrue(bills.indexOf("Pictures") in 0 until bills.indexOf("Tags"))
    }

    /** A dividend survives a round trip, and the restore's cost check counts it in realized profit. */
    @Test fun dividends_round_trip_and_pass_the_restore_cost_check() = runBlocking {
        val source = database("dividend-source")
        val commands = RoomFinancialCommands(source, clock)
        val account = commands.testAccount("合成账户")
        val type = commands.testType("合成类型")
        val position = commands.testInvestment(account, "合成派息基金", "SYND", type, "CNY",
            DecimalRules.parse_e8("10"), DecimalRules.parse_e8("10"), DecimalRules.parse_e8("10"))
        commands.execute(RecordDividend(testOperationId(), position, 1234, clock.millis(), false))
        val realized = source.ledger().investment(position)!!.realized_profit
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}
        val target = database("dividend-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(output.toByteArray()), "dividend.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        val restored = target.ledger().investment(position)!!
        assertEquals(0, java.math.BigDecimal("12.34").compareTo(java.math.BigDecimal(restored.realized_profit)))
        assertEquals(realized, restored.realized_profit)
        assertEquals("DIVIDEND", target.trades().replayTrades(position).single { it.quantity_e8 == 0L }.direction)
    }

    @Test fun bills_with_subcategories_on_both_sides_restore() = runBlocking {
        suspend fun ValnookDatabase.billWithSubcategory(amount: Long) {
            val commands = RoomFinancialCommands(this, clock)
            val account = commands.execute(SaveAccount(testOperationId(), null, null, "Synthetic Bank", "",
                listOf(CashBalanceChange("CNY", 100_000, null, name = "Synthetic cash")))).id
            val cash = RoomOverview(this).snapshot().cash.single { it.account_id == account }.id
            fun category(key: String) = openHelper.readableDatabase
                .query("SELECT id FROM bill_categories WHERE builtin_key=?", arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }
            commands.execute(SaveBill(testOperationId(), null, null, dev.valnook.domain.model.BillDraft(
                dev.valnook.domain.model.BillType.EXPENSE, clock.millis(), amount, "CNY", 0, cash, amount,
                categoryId = category("food"), subCategoryId = category("food.lunch"), note = "Synthetic lunch")))
        }
        val source = database("subcategory-source")
        source.billWithSubcategory(2_500)
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}
        val target = database("subcategory-target")
        target.billWithSubcategory(7_000)
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(output.toByteArray()), "subcategory.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        val amounts = target.openHelper.readableDatabase
            .query("SELECT amount_minor FROM bill_entries WHERE sub_category_id IS NOT NULL").use {
                generateSequence { if (it.moveToNext()) it.getLong(0) else null }.toList() }
        assertEquals(listOf(2_500L), amounts)
    }

    @Test fun a_deleted_balance_adjustment_stays_deleted_after_a_restore() = runBlocking {
        val source = database("cash-delete-source")
        val commands = RoomFinancialCommands(source, clock)
        val account = commands.testAccount("合成账户")
        commands.execute(SetCashBalance(testOperationId(), account, "CNY", 10000, null))
        val balanceAccount = source.cash().cashCandidates(account, "CNY").single()
        commands.execute(SetCashBalance(testOperationId(), account, "CNY", 13000, balanceAccount.revision, balanceAccount.id))
        val raise = RoomCash(source.ledger()).observe_entries(account, "CNY", 50).first().first { it.delta_minor == 3000L }
        commands.execute(DeleteCashEntry(testOperationId(), raise.id, raise.revision))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}
        val target = database("cash-delete-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(output.toByteArray()), "cash-delete.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        assertEquals(10000L, target.cash().cashAccount(balanceAccount.id)!!.balance_minor)
        val restored = RoomCash(target.ledger())
        assertEquals(listOf(10000L), restored.observe_entries(account, "CNY", 50).first().map { it.delta_minor })
        assertNull(restored.observe_entry(account, raise.id).first())
    }

    @Test fun data_schema_v1_restores_all_legacy_balance_accounts_as_savings() = runBlocking {
        val source = database("v1-source")
        RoomFinancialCommands(source, clock).execute(SaveAccount(testOperationId(), null, null, "Legacy", "",
            listOf(CashBalanceChange("CNY", -12_345, null, name = "Legacy negative balance"))))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}
        val v1 = downgradeToLegacySchema(output.toByteArray())
        val target = database("v1-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(v1), "legacy-v1.val_backup") {}
        try {
            assertEquals(1, targetEngine.preview(staged).dataSchemaVersion)
            targetEngine.commitRestore(staged) {}
        } finally { targetEngine.close(staged) }
        val restored = RoomOverview(target).snapshot().cash.single()
        assertEquals(-12_345, restored.balance_minor)
        assertEquals(BalanceAccountType.SAVINGS, restored.type)
        assertNull(restored.creditProfile)
    }

    @Test fun legacy_backup_schemas_restore_original_id_and_name_order() = runBlocking {
        val source = database("legacy-order-source")
        val commands = RoomFinancialCommands(source, clock)
        val first = commands.execute(SaveAccount(testOperationId(), null, null, "First", "", listOf(
            CashBalanceChange("CNY", -123, null, name = "Z"), CashBalanceChange("USD", 456, null, name = "A")))).id
        val second = commands.execute(SaveAccount(testOperationId(), null, null, "Second", "", emptyList())).id
        dev.valnook.data.repository.RoomAccountGroupWriter(source, clock)
            .reorderAccounts(dev.valnook.domain.model.AccountGroup.DEFAULT_ID, listOf(second, first))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        for (version in 1..3) {
            val target = database("legacy-order-v$version")
            val targetEngine = engine(target)
            val staged = targetEngine.prepareRestore(ByteArrayInputStream(downgradeToLegacySchema(output.toByteArray(), version)),
                "legacy-order-v$version.val_backup") {}
            try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
            val snapshot = RoomOverview(target).snapshot()
            assertEquals(if (version < 3) listOf(first, second) else listOf(second, first), snapshot.accounts.map { it.id })
            assertTrue(snapshot.accounts.all { it.icon == dev.valnook.domain.model.AccountIcon() })
            assertEquals(if (version < 3) listOf("A", "Z") else listOf("Z", "A"), snapshot.cash.map { it.name })
            assertEquals(if (version < 3) listOf(456L, -123L) else listOf(-123L, 456L), snapshot.cash.map { it.balance_minor })
        }
    }

    /** Archives from before bills (data schema 10, written by v0.0.18) restore with the preset categories and no bills. */
    @Test fun schema10_backup_restores_with_the_preset_categories() = runBlocking {
        val source = database("schema10-bills-source")
        RoomFinancialCommands(source, clock).execute(SaveAccount(testOperationId(), null, null, "Synthetic", "", listOf(
            CashBalanceChange("CNY", 5_000, null, name = "Cash"))))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = database("schema10-bills-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(downgradeToLegacySchema(output.toByteArray(), 10)),
            "schema10.val_backup") {}
        try {
            assertEquals(10, targetEngine.preview(staged).dataSchemaVersion)
            targetEngine.commitRestore(staged) {}
        } finally { targetEngine.close(staged) }
        val presets = dev.valnook.domain.model.BillCategoryPresets.all.map { it.key }.toSet()
        assertEquals(presets, dev.valnook.data.repository.RoomBills(target).observeCategories().first().mapNotNull { it.builtinKey }.toSet())
        assertEquals(5_000L, RoomOverview(target).snapshot().cash.single().balance_minor)
    }

    /** Archives from before account groups (data schema 7, written by v0.0.16) restore into the default group. */
    @Test fun schema7_backup_restores_every_account_into_the_default_group_in_order() = runBlocking {
        val source = database("schema7-groups-source")
        val commands = RoomFinancialCommands(source, clock)
        val first = commands.execute(SaveAccount(testOperationId(), null, null, "First", "", emptyList())).id
        val second = commands.execute(SaveAccount(testOperationId(), null, null, "Second", "", emptyList())).id
        val third = commands.execute(SaveAccount(testOperationId(), null, null, "Third", "", emptyList())).id
        val writer = dev.valnook.data.repository.RoomAccountGroupWriter(source, clock)
        writer.moveAccounts(writer.create("Removed by downgrade"), listOf(first))
        writer.reorderAccounts(dev.valnook.domain.model.AccountGroup.DEFAULT_ID, listOf(third, second))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = database("schema7-groups-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(downgradeToLegacySchema(output.toByteArray(), 7)),
            "schema7.val_backup") {}
        try {
            assertEquals(7, targetEngine.preview(staged).dataSchemaVersion)
            targetEngine.commitRestore(staged) {}
        } finally { targetEngine.close(staged) }
        val snapshot = RoomOverview(target).snapshot()
        assertEquals(listOf(dev.valnook.domain.model.AccountGroup.DEFAULT_ID), snapshot.groups.map { it.id })
        assertTrue(snapshot.accounts.all { it.groupId == dev.valnook.domain.model.AccountGroup.DEFAULT_ID })
        assertEquals(listOf(third, second, first), snapshot.accounts.map { it.id })
    }

    @Test fun previous_statistics_rule_backup_restores_and_upgrades_on_first_read() = runBlocking {
        val source = database("statistics-rule-v2-source")
        RoomFinancialCommands(source, clock).execute(SaveAccount(testOperationId(), null, null, "Rule", "",
            listOf(CashBalanceChange("CNY", 12_345, null, name = "Cash"))))
        // A v0.0.16 install exported statistics rule 2 in both the manifest and the saved state.
        // v0.0.16 导出的备份在清单与统计状态中都记录规则版本 2。
        source.openHelper.writableDatabase.execSQL("UPDATE statistics_state SET rule_version=2 WHERE id=1")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val previousRule = rewriteArchive(output.toByteArray()) { files, manifest ->
            manifest.getJSONObject("rules").put("historicalValuation", 2)
            assertTrue(files.getValue("data/valuation_baselines.jsonl").toString(Charsets.UTF_8)
                .contains("\"ruleVersion\":\"2\""))
        }

        val target = database("statistics-rule-v2-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(previousRule), "rule-v2.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        assertEquals(12_345L, RoomOverview(target).snapshot().cash.single().balance_minor)
        assertEquals(2, target.statistics().state()!!.rule_version)
        dev.valnook.data.repository.RoomStatistics(target, clock).loadCurrent()
        assertEquals(dev.valnook.data.database.STATISTICS_RULE_VERSION, target.statistics().state()!!.rule_version)
    }

    @Test fun restore_faults_roll_back_the_complete_original_dataset() = runBlocking {
        val source = database("fault-source")
        RoomFinancialCommands(source, clock).testAccount("replacement")
        val packageOutput = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), packageOutput) {}

        RestorePoint.entries.forEach { point ->
            val target = database("fault-${point.name.lowercase()}")
            RoomFinancialCommands(target, clock).testAccount("keep")
            val targetEngine = engine(target)
            val staged = targetEngine.prepareRestore(
                ByteArrayInputStream(packageOutput.toByteArray()), "fault.val_backup"
            ) {}
            try {
                val importer = RestoreImporter(target, clock) { current ->
                    if (current == point) error("injected $point")
                }
                try {
                    importer.commit(staged, staged.generationAtPreview)
                    fail("Expected injected restore failure at $point")
                } catch (_: IllegalStateException) {
                    assertEquals(listOf("keep"), RoomOverview(target).snapshot().accounts.map { it.name })
                    target.openHelper.readableDatabase.query(
                        "SELECT maintenance_in_progress FROM local_maintenance_state WHERE id=1"
                    ).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals(0, cursor.getInt(0))
                    }
                }
            } finally {
                targetEngine.close(staged)
            }
        }
    }

    @Test fun a_cancelled_restore_clears_the_maintenance_flag() = runBlocking {
        val source = database("cancel-source")
        RoomFinancialCommands(source, clock).testAccount("replacement")
        val packageOutput = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), packageOutput) {}
        val target = database("cancel-target")
        RoomFinancialCommands(target, clock).testAccount("keep")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(packageOutput.toByteArray()), "cancel.val_backup") {}
        try {
            // Leaving the backup page cancels the restore part way.
            var job: kotlinx.coroutines.Job? = null
            val importer = RestoreImporter(target, clock) { point -> if (point == RestorePoint.AFTER_CLEAR) job!!.cancel() }
            job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                importer.commit(staged, staged.generationAtPreview)
            }
            job.start()
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(listOf("keep"), RoomOverview(target).snapshot().accounts.map { it.name })
            assertEquals(0, maintenanceFlag(target))
        } finally {
            targetEngine.close(staged)
        }
    }

    @Test fun opening_the_database_clears_a_flag_left_by_a_killed_restore() = runBlocking {
        val name = "killed-${UUID.randomUUID()}.db"
        val first = Room.databaseBuilder(context, ValnookDatabase::class.java, name)
            .addCallback(ValnookDatabase.seed).addCallback(ValnookDatabase.defaults).build()
        first.audit().setMaintenance(true, clock.millis())
        assertEquals(1, maintenanceFlag(first))
        first.close()
        // Opened again as on the next launch, before anything restores.
        val again = Room.databaseBuilder(context, ValnookDatabase::class.java, name)
            .addCallback(ValnookDatabase.seed).addCallback(ValnookDatabase.defaults).build()
        try { assertEquals(0, maintenanceFlag(again)) } finally { again.close(); context.deleteDatabase(name) }
    }

    private fun maintenanceFlag(db: ValnookDatabase): Int = db.openHelper.readableDatabase.query(
        "SELECT maintenance_in_progress FROM local_maintenance_state WHERE id=1").use { it.moveToFirst(); it.getInt(0) }

    @Test fun compatibility_uses_numeric_versions_and_rejects_unknown_required_features() {
        // An old reader, so that archives of later versions exist to be refused.
        val reader = AppBuildInfo("valnook", "0.0.5", 5, "20261003.2", "20261003.2", 9)
        CompatibilityRules.validate(manifest(reader.copy(appVersion = "0.0.4", appVersionCode = 4,
            internalBuildRevision = "20261003.1", databaseSchemaVersion = 8)), reader)
        expect(PortabilityErrorCode.INCOMPATIBLE_VERSION) {
            CompatibilityRules.validate(manifest(reader.copy(appVersion = "0.0.10")), reader)
        }
        expect(PortabilityErrorCode.INCOMPATIBLE_VERSION) {
            CompatibilityRules.validate(manifest(reader.copy(internalBuildRevision = "20261003.10")), reader)
        }
        expect(PortabilityErrorCode.INCOMPATIBLE_VERSION) {
            CompatibilityRules.validate(manifest(reader.copy(appVersion = "0.0.x")), reader)
        }
        expect(PortabilityErrorCode.UNKNOWN_FEATURE) {
            CompatibilityRules.validate(manifest(reader, listOf("future-feature-v2")), reader)
        }
    }

    @Test fun strict_json_rejects_duplicate_keys_and_excessive_depth() {
        expect(PortabilityErrorCode.INVALID_DATA) {
            PortableJson.parse("{\"a\":1,\"a\":2}", 32)
        }
        expect(PortabilityErrorCode.LIMIT_EXCEEDED) {
            PortableJson.parse("[".repeat(34) + "]".repeat(34), 32)
        }
    }

    @Test fun duplicate_and_unexpected_zip_entries_are_rejected_before_any_database_change() = runBlocking {
        val target = database("hostile-target")
        RoomFinancialCommands(target, clock).testAccount("keep")
        val targetEngine = engine(target)
        val oneEntry = zipOf("manifest.json" to "{}".toByteArray())
        val central = findSignature(oneEntry, byteArrayOf(0x50, 0x4b, 0x01, 0x02))
        val duplicate = oneEntry.copyOfRange(0, central) + oneEntry
        expect(PortabilityErrorCode.DUPLICATE_ENTRY) {
            runBlocking { targetEngine.prepareRestore(ByteArrayInputStream(duplicate), "duplicate.val_backup") {} }
        }
        val traversal = zipOf("../escape" to "bad".toByteArray())
        expectOneOf(setOf(PortabilityErrorCode.UNEXPECTED_FILE, PortabilityErrorCode.INVALID_ARCHIVE)) {
            runBlocking { targetEngine.prepareRestore(ByteArrayInputStream(traversal), "traversal.val_backup") {} }
        }
        assertFalse(context.cacheDir.resolve("escape").exists())
        val fakeWorkbook = zipOf("[Content_Types].xml" to "xlsx".toByteArray())
        expect(PortabilityErrorCode.UNEXPECTED_FILE) {
            runBlocking { targetEngine.prepareRestore(ByteArrayInputStream(fakeWorkbook), "renamed.val_backup") {} }
        }
        assertEquals("keep", RoomOverview(target).snapshot().accounts.single().name)
    }

    @Test fun archive_size_limit_is_enforced_while_copying_input() = runBlocking {
        val target = database("limited-target")
        val targetEngine = RoomPortabilityEngine(context, target, clock, buildInfo(),
            BackupReadLimits(maxArchiveBytes = 16))
        expect(PortabilityErrorCode.LIMIT_EXCEEDED) {
            runBlocking {
                targetEngine.prepareRestore(ByteArrayInputStream(ByteArray(17)), "large.val_backup") {}
            }
        }
    }

    @Test fun corrupted_package_is_rejected_before_target_rows_change() = runBlocking {
        val source = database("corrupt-source")
        RoomFinancialCommands(source, clock).testAccount("source")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}
        val corrupt = flipFirstDataByte(output.toByteArray(), "data/accounts.jsonl")
        val target = database("corrupt-target")
        RoomFinancialCommands(target, clock).testAccount("keep")
        val targetEngine = engine(target)
        try {
            targetEngine.prepareRestore(ByteArrayInputStream(corrupt), "corrupt.val_backup") {}
            fail("Expected corrupt package rejection")
        } catch (_: PortabilityException) {
            assertEquals("keep", RoomOverview(target).snapshot().accounts.single().name)
        }
    }

    @Test fun limits_shared_across_main_accounts_and_currencies_round_trip_and_bad_ratios_are_rejected() = runBlocking {
        val source = database("cross-parent-source")
        val sourceCommands = RoomFinancialCommands(source, clock)
        val first = sourceCommands.testAccount("root parent")
        val second = sourceCommands.testAccount("child parent")

        suspend fun card(parentId: Long, name: String, currency: String, limit: Long?, from: Long? = null,
            ratio: Long? = null): Long {
            val owner = requireNotNull(source.accounts().account(parentId))
            sourceCommands.execute(SaveAccount(testOperationId(), parentId, owner.revision, owner.name, owner.note,
                listOf(BalanceAccountChange(currency, -1_000, null, name = name, type = BalanceAccountType.CREDIT,
                    credit = CreditAccountInput(limit, 12, CreditDueRule.AfterStatementDays(20), from,
                        limitRatioE8 = ratio)))))
            return RoomOverview(source).snapshot().cash.single { it.account_id == parentId && it.name == name }.id
        }

        val root = card(first, "Root", "CNY", 100_000)
        val child = card(second, "Child", "CNY", null, root)
        val dollar = card(second, "Dollar", "USD", null, root, 720_000_000)
        val output = ByteArrayOutputStream()
        engine(source).createBackup(UUID.randomUUID().toString(), output) {}

        val target = database("cross-parent-target")
        restore(target, output.toByteArray())
        assertEquals(RoomOverview(source).snapshot().cash, RoomOverview(target).snapshot().cash)
        assertEquals(720_000_000L, target.credit().profile(dollar)?.limit_ratio_e8)
        assertEquals(root, target.credit().profile(child)?.limit_source_account_id)

        // The same currency takes no ratio, another currency needs one.
        val bad = listOf<(JSONObject) -> Unit>(
            { row -> if (row.getLong("account_id") == child) row.put("limit_ratio_e8", "100000000") },
            { row -> if (row.getLong("account_id") == dollar) row.put("limit_ratio_e8", JSONObject.NULL) })
        val keep = database("cross-parent-keep")
        RoomFinancialCommands(keep, clock).testAccount("keep")
        bad.forEach { change ->
            val tampered = rewriteArchive(output.toByteArray()) { files, _ ->
                files.rewriteJsonl("data/credit_account_profiles.jsonl", change)
            }
            expect(PortabilityErrorCode.RELATIONSHIP_ERROR) {
                runBlocking { engine(keep).prepareRestore(ByteArrayInputStream(tampered), "cross-parent.val_backup") {} }
            }
        }
        assertEquals("keep", RoomOverview(keep).snapshot().accounts.single().name)

        // A card that takes its own limit again drops the ratio.
        val owner = requireNotNull(source.accounts().account(second))
        val row = requireNotNull(source.cash().cashAccount(dollar))
        sourceCommands.execute(SaveAccount(testOperationId(), second, owner.revision, owner.name, owner.note,
            listOf(BalanceAccountChange("USD", row.balance_minor, row.revision, dollar, row.name, row.note,
                BalanceAccountType.CREDIT, CreditAccountInput(30_000, 12, CreditDueRule.AfterStatementDays(20), null)))))
        assertNull(source.credit().profile(dollar)?.limit_ratio_e8)
    }

    @Test fun audit_is_idempotent_and_rolls_back_with_the_business_transaction() = runBlocking {
        val database = database("audit")
        val operationId = testOperationId()
        val commands = RoomFinancialCommands(database, clock)
        val request = SaveAccount(operationId, null, null, "once", "", emptyList())
        val first = commands.execute(request)
        assertEquals(first, commands.execute(request))
        database.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM audit_events WHERE operation_id=?", arrayOf(operationId)
        ).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }

        val failingOperation = testOperationId()
        val failing = RoomFinancialCommands(database, clock) { point ->
            if (point == TransactionPoint.BEFORE_RECEIPT) error("injected")
        }
        try {
            failing.execute(SaveAccount(failingOperation, null, null, "rollback", "", emptyList()))
            fail("Expected injected failure")
        } catch (_: IllegalStateException) {
            database.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM audit_events WHERE operation_id=?", arrayOf(failingOperation)
            ).use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            assertEquals(listOf("once"), RoomOverview(database).snapshot().accounts.map { it.name })
        }
    }

    private fun database(prefix: String): ValnookDatabase {
        val name = "$prefix-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name)
            .addCallback(ValnookDatabase.seed).addCallback(ValnookDatabase.defaults).build()
        databases += name to db
        return db
    }

    private fun buildInfo() = testBuild()

    private fun engine(database: ValnookDatabase) = RoomPortabilityEngine(context, database, clock, buildInfo())

    /**
     * Flips the first stored byte of [entry]'s data. A byte flipped anywhere else can land in a zip field that
     * nothing reads back, such as a modification time, and the package would still restore.
     */
    private fun flipFirstDataByte(archive: ByteArray, entry: String): ByteArray {
        val name = entry.toByteArray(Charsets.UTF_8)
        fun short(at: Int) = (archive[at].toInt() and 0xff) or ((archive[at + 1].toInt() and 0xff) shl 8)
        // The name is stored twice; the local header's copy sits 30 bytes after that header's signature.
        val signature = byteArrayOf(0x50, 0x4b, 3, 4)
        val start = (30 until archive.size - name.size).first { at ->
            signature.indices.all { archive[at - 30 + it] == signature[it] } && short(at - 4) == name.size &&
                name.indices.all { archive[at + it] == name[it] }
        }
        val data = start + name.size + short(start - 2)
        return archive.copyOf().also { it[data] = (it[data].toInt() xor 0x5a).toByte() }
    }

    private fun manifest(producer: AppBuildInfo, features: List<String> = listOf(
        "audit-v1", "overwrite-restore-v1", "portable-model-v1")) = ArchiveManifest(
        backupId = UUID.randomUUID().toString(),
        createdAtUtc = "2026-10-03T08:30:00Z",
        snapshotAtUtc = "2026-10-03T08:30:00Z",
        snapshotId = UUID.randomUUID().toString(),
        accountCount = 0,
        cashAccountCount = 0,
        tradeCount = 0,
        auditEventCount = 0,
        producer = producer,
        files = emptyList<PayloadFileInfo>(),
        requiredFeatures = features
    )

    private fun expect(code: PortabilityErrorCode, action: () -> Unit) {
        try {
            action()
            fail("Expected $code")
        } catch (error: PortabilityException) {
            assertEquals(code, error.errorCode)
        }
    }

    private fun expectOneOf(codes: Set<PortabilityErrorCode>, action: () -> Unit) {
        try {
            action()
            fail("Expected one of $codes")
        } catch (error: PortabilityException) {
            assertTrue("Unexpected ${error.errorCode}", error.errorCode in codes)
        }
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun findSignature(bytes: ByteArray, signature: ByteArray): Int {
        for (index in 0..bytes.size - signature.size) {
            if (signature.indices.all { bytes[index + it] == signature[it] }) return index
        }
        throw AssertionError("ZIP signature not found")
    }

    private fun zipEntries(bytes: ByteArray): Set<String> {
        val result = linkedSetOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) result += zip.nextEntry?.name ?: break
        }
        return result
    }

    private fun zipText(bytes: ByteArray, target: String): String {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == target) return zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        throw AssertionError("Missing $target")
    }

    private fun zipPayload(bytes: ByteArray): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name !in setOf(
                        "manifest.json",
                        "verification/snapshot_totals.json",
                        // Restore intentionally invalidates derived statistics state before re-export.
                        "data/valuation_baselines.jsonl"
                    )) {
                    result[entry.name] = zip.readBytes()
                }
            }
        }
        return result
    }

    @Test fun schema5_backup_overwrites_existing_wallet_with_empty_collection() = runBlocking {
        val source=database("pre-wallet")
        RoomFinancialCommands(source,clock).testAccount("Legacy bank")
        val bytes=ByteArrayOutputStream();engine(source).createBackup(UUID.randomUUID().toString(),bytes){}
        val target=database("wallet-target")
        val wallet=dev.valnook.data.repository.RoomWallet(target,clock)
        wallet.save(null,null,"Must be replaced",null,null)
        val reader=engine(target)
        val staged=reader.prepareRestore(ByteArrayInputStream(downgradeToLegacySchema(bytes.toByteArray(),5)),"legacy.val_backup"){}
        try{reader.commitRestore(staged){}}finally{reader.close(staged)}
        assertTrue(target.wallet().cards().isEmpty())
        assertEquals("Legacy bank",RoomOverview(target).snapshot().accounts.single().name)
    }

    @Test fun schema8_backup_names_each_face_after_its_card() = runBlocking {
        val source = database("schema8-faces-source")
        val wallet = dev.valnook.data.repository.RoomWallet(source, clock)
        val bitmap = android.graphics.Bitmap.createBitmap(400, 252, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { out ->
            bitmap.eraseColor(0xff446688.toInt()); check(bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP_LOSSY, 90, out)); bitmap.recycle()
        }.toByteArray()
        val image = dev.valnook.domain.model.WalletImage(dev.valnook.domain.model.WalletImageFormat.digest(bytes), bytes, 400, 252, 0xff446688L)
        val card = wallet.save(null, null, "Travel", null, image.key, image)
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = database("schema8-faces-target")
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(downgradeToLegacySchema(output.toByteArray(), 8)),
            "schema8.val_backup") {}
        try {
            assertEquals(8, targetEngine.preview(staged).dataSchemaVersion)
            targetEngine.commitRestore(staged) {}
        } finally { targetEngine.close(staged) }
        val face = dev.valnook.data.repository.RoomWallet(target, clock).observeFaces().first().single()
        assertEquals("Travel", face.label)
        assertEquals(target.wallet().card(card)!!.updated_at_ms, face.addedAtMs)
        assertEquals(listOf("Travel"), face.cardNames)
    }

    /** Base CNY with one manual rate, three days of USD history and the switch on with a sync record. */
    private suspend fun fxSource(prefix: String): ValnookDatabase {
        val source = database(prefix)
        RoomSettings(source, clock).applyChange(SaveFinancialSettings(0, Currency.of("CNY"),
            listOf(dev.valnook.domain.model.FxRate(Currency.of("USD"), Currency.of("CNY"), java.math.BigDecimal("7.1")))))
        source.fx().insertHistory((0L..2L).map { offset ->
            FxRateHistoryEntity("CNY", "USD", 20_000 + offset, 20_000 + offset - (if (offset == 2L) 1 else 0),
                "0.14$offset", 1_000 + offset) })
        source.fx().saveLocalState(FxLocalStateEntity(auto_enabled = true, notice_dismissed = true,
            last_success_day = 20_002, last_success_at_ms = 5, last_attempt_at_ms = 5, data_date = 20_001))
        return source
    }

    /** A target with its own base, history and a sync record; its switch is off and the notice dismissed. */
    private suspend fun fxTarget(prefix: String): ValnookDatabase {
        val target = database(prefix)
        RoomSettings(target, clock).applyChange(SaveFinancialSettings(0, Currency.of("USD"), emptyList()))
        target.fx().insertHistory(listOf(FxRateHistoryEntity("USD", "CNY", 19_000, 19_000, "7.2", 9)))
        target.fx().saveLocalState(FxLocalStateEntity(auto_enabled = false, notice_dismissed = true,
            last_success_day = 19_000, last_success_at_ms = 9, last_attempt_at_ms = 9, last_error = "NETWORK", data_date = 19_000))
        return target
    }

    private suspend fun restore(target: ValnookDatabase, bytes: ByteArray) {
        val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(bytes), "fx.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
    }

    @Test fun fx_history_round_trips_and_restore_keeps_the_local_switch() = runBlocking {
        val source = fxSource("fx-round-trip-source")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        assertTrue("data/fx_rate_history.jsonl" in zipEntries(output.toByteArray()))
        val payload = zipPayload(output.toByteArray()).values.joinToString("") { it.toString(Charsets.UTF_8) }
        listOf("fx_local_state", "auto_enabled", "notice_dismissed", "last_success").forEach { assertFalse(it, payload.contains(it)) }
        assertEquals(BACKUP_DATA_SCHEMA_VERSION.toLong(), JSONObject(zipText(output.toByteArray(), "manifest.json")).getLong("dataSchemaVersion"))

        val target = fxTarget("fx-round-trip-target")
        restore(target, output.toByteArray())
        assertEquals(source.fx().history("CNY"), target.fx().history("CNY"))
        assertTrue(target.fx().history("USD").isEmpty())
        assertEquals(source.overview().rates(), target.overview().rates())
        // Device-local: the target's switch and notice choice stay, its sync record is forgotten.
        assertEquals(FxLocalStateEntity(auto_enabled = false, notice_dismissed = true), target.fx().localState())
    }

    @Test fun a_card_with_statement_day_spending_on_the_next_statement_saves_and_round_trips() = runBlocking {
        val source = database("cycle-source")
        val commands = RoomFinancialCommands(source, clock)
        fun card(included: Boolean, limit: Long = 500_000, revision: Long? = null, id: Long? = null) =
            CashBalanceChange("CNY", -12_000, revision, id, name = "Synthetic card", type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(limit, 12, CreditDueRule.AfterStatementDays(20), null, statementDayIncluded = included))
        val accountId = commands.execute(SaveAccount(testOperationId(), null, null, "Synthetic bank", "",
            listOf(card(included = false)))).id
        fun saved() = kotlinx.coroutines.runBlocking { RoomOverview(source).snapshot().cash.single { it.account_id == accountId } }
        assertEquals(false, saved().creditProfile?.statementDayIncluded)
        // Another edit keeps the switch where it is; turning it on is saved too.
        val owner = requireNotNull(source.accounts().account(accountId))
        commands.execute(SaveAccount(testOperationId(), accountId, owner.revision, owner.name, owner.note,
            listOf(card(included = false, limit = 600_000, revision = saved().revision, id = saved().id))))
        assertEquals(false to 600_000L, saved().creditProfile?.let { it.statementDayIncluded to it.creditLimitMinor })

        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = database("cycle-target")
        restore(target, output.toByteArray())
        assertEquals(false, RoomOverview(target).snapshot().cash.single { it.name == "Synthetic card" }.creditProfile?.statementDayIncluded)
        // A backup from before the switch existed reads cycles as they were read then.
        restore(target, downgradeToLegacySchema(output.toByteArray(), 15))
        assertEquals(true, RoomOverview(target).snapshot().cash.single { it.name == "Synthetic card" }.creditProfile?.statementDayIncluded)

        val again = requireNotNull(source.accounts().account(accountId))
        commands.execute(SaveAccount(testOperationId(), accountId, again.revision, again.name, again.note,
            listOf(card(included = true, limit = 600_000, revision = saved().revision, id = saved().id))))
        assertEquals(true, saved().creditProfile?.statementDayIncluded)
    }

    @Test fun ai_settings_round_trip_and_an_older_backup_restores_the_defaults() = runBlocking {
        val source = database("ai-source")
        val keys = dev.valnook.data.ai.MemoryAiKeyStore()
        val service = dev.valnook.data.ai.RoomAiService(source, keys, dev.valnook.data.ai.MemoryAiCheckStore(), clock, { true })
        service.saveConnection(dev.valnook.domain.ai.AiConnection(null, "http://192.168.0.10:11434/v1/", "local-model",
            "{\"temperature\": 0.1}"), "synthetic-key")
        service.saveDefaults(9 * 60 + 30, false, null, null, null)
        service.savePersonal("Synthetic rule.", "Sam", "Penny")
        service.saveKeepImages(false)
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        // The settings travel; the key never does, nor does it reach the workbook or the web admin.
        val payload = zipPayload(output.toByteArray()).values.joinToString("") { it.toString(Charsets.UTF_8) }
        assertTrue(payload.contains("local-model") && payload.contains("Synthetic rule."))
        assertFalse(payload.contains("synthetic-key"))
        val workbook = ByteArrayOutputStream()
        engine(source).exportWorkbook(testOperationId(), AppLanguage.ENGLISH, false, workbook) {}
        assertFalse(zipPayload(workbook.toByteArray()).values.any { it.toString(Charsets.UTF_8).contains("synthetic-key") })
        val web = dev.valnook.webadmin.RoomWebAdminReadRepository(source, RoomOverview(source),
            dev.valnook.data.repository.RoomStatistics(source, clock), dev.valnook.data.repository.RoomDeposits(source.deposits()),
            dev.valnook.data.repository.RoomInvestments(source))
        assertFalse(web.snapshot().toString().contains("synthetic-key"))

        val target = database("ai-target")
        restore(target, output.toByteArray())
        val restored = target.ai().settings()!!
        assertEquals("http://192.168.0.10:11434/v1", restored.base_url)
        assertEquals("local-model", restored.model)
        assertEquals(570, restored.default_time_minutes)
        assertEquals(listOf("Synthetic rule.", "Sam", "Penny"), listOf(restored.my_rules, restored.user_nickname, restored.ai_nickname))
        assertFalse(restored.default_keep_images)

        // Plain http beyond the local network can no longer be saved, but a backup that holds one still restores:
        // the address is then refused when a request is made, with a message saying why.
        source.ai().save(source.ai().settings()!!.copy(base_url = "http://192.0.2.10:11434/v1"))
        val kept = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), kept) {}
        restore(target, kept.toByteArray())
        assertEquals("http://192.0.2.10:11434/v1", target.ai().settings()!!.base_url)

        // A backup from before the switch existed keeps pictures, as cards always did.
        restore(target, downgradeToLegacySchema(output.toByteArray(), 14))
        val older = target.ai().settings()!!
        assertEquals("local-model", older.model)
        assertTrue(older.default_keep_images)

        // A backup from before AI settings existed leaves the defaults.
        restore(target, downgradeToLegacySchema(output.toByteArray(), 13))
        assertNull(target.ai().settings())
    }

    @Test fun the_device_appearance_round_trips_and_an_older_backup_leaves_it() = runBlocking {
        val custom = GlassTuning.STRONG.with(GlassParameter.BLUR_RADIUS, 2.5f)
        val carried = AppearanceSettings(theme = AppThemeMode.DARK, pageGlow = true, classicOnPowerSave = false,
            glassStrength = GlassStrength.LIGHT, customGlass = custom)
        suspend fun backup(settings: AppearanceSettings): ByteArray {
            val output = ByteArrayOutputStream()
            RoomPortabilityEngine(context, database("appearance-source-${UUID.randomUUID()}"), clock, buildInfo(),
                appearance = SessionAppearanceStore(settings)).createBackup(testOperationId(), output) {}
            return output.toByteArray()
        }
        val tuned = backup(carried)
        val json = JSONObject(zipText(tuned, "preferences/appearance.json"))
        assertEquals("DARK", json.getString("theme"))
        assertEquals("LIGHT", json.getString("glassStrength"))
        assertEquals("2.5", json.getJSONObject("customGlass").getString(GlassParameter.BLUR_RADIUS.key))

        val device = SessionAppearanceStore(AppearanceSettings.Classic)
        val target = database("appearance-target")
        suspend fun restoreOnDevice(bytes: ByteArray) {
            val targetEngine = RoomPortabilityEngine(context, target, clock, buildInfo(), appearance = device)
            val staged = targetEngine.prepareRestore(ByteArrayInputStream(bytes), "appearance.val_backup") {}
            try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        }
        restoreOnDevice(tuned)
        assertEquals(carried, device.settings.value)

        // Never tuned: no custom values travel, and none come back.
        val plain = backup(AppearanceSettings())
        assertTrue(JSONObject(zipText(plain, "preferences/appearance.json")).isNull("customGlass"))
        restoreOnDevice(plain)
        assertEquals(AppearanceSettings(), device.settings.value)

        // A backup from before it carried the appearance leaves the device's own.
        device.save(carried)
        restoreOnDevice(downgradeToLegacySchema(tuned, 20))
        assertEquals(carried, device.settings.value)

        // A value outside its range is brought within it; a missing value or an unknown theme is refused.
        fun edited(edit: JSONObject.() -> Unit) = rewriteArchive(tuned) { files, _ ->
            files["preferences/appearance.json"] = JSONObject(files.getValue("preferences/appearance.json")
                .toString(Charsets.UTF_8)).apply(edit).toString().toByteArray()
        }
        restoreOnDevice(edited { getJSONObject("customGlass").put(GlassParameter.HOLD_SCALE.key, "9") })
        assertEquals(GlassParameter.HOLD_SCALE.max, device.settings.value.customGlass!![GlassParameter.HOLD_SCALE])
        listOf<JSONObject.() -> Unit>({ getJSONObject("customGlass").remove(GlassParameter.TINT.key) },
            { put("theme", "FUTURE_THEME") }, { remove("pageGlow") }).forEach { edit ->
            val error = assertThrows(PortabilityException::class.java) {
                runBlocking { restoreOnDevice(edited(edit)) }
            }
            assertEquals(PortabilityErrorCode.INVALID_DATA, error.errorCode)
        }
    }

    @Test fun the_default_time_choice_and_a_limit_ratio_round_trip_and_a_v16_backup_restores_the_defaults() = runBlocking {
        val source = database("v17-source")
        val commands = RoomFinancialCommands(source, clock)
        fun card(name: String, limit: Long?, from: Long?, revision: Long? = null, id: Long? = null) =
            CashBalanceChange("CNY", 0, revision, id, name = name, type = BalanceAccountType.CREDIT,
                credit = CreditAccountInput(limit, 12, CreditDueRule.AfterStatementDays(20), from))
        val bank = commands.execute(SaveAccount(testOperationId(), null, null, "Synthetic bank", "",
            listOf(card("Synthetic root", 500_000, null)))).id
        fun cash(name: String) = kotlinx.coroutines.runBlocking { RoomOverview(source).snapshot().cash.single { it.name == name } }
        val root = cash("Synthetic root").id
        suspend fun saveShared(limit: Long?, from: Long?) {
            val owner = requireNotNull(source.accounts().account(bank))
            val shared = RoomOverview(source).snapshot().cash.singleOrNull { it.name == "Synthetic shared" }
            commands.execute(SaveAccount(testOperationId(), bank, owner.revision, owner.name, owner.note, listOf(
                card("Synthetic root", 500_000, null, cash("Synthetic root").revision, root),
                card("Synthetic shared", limit, from, shared?.revision, shared?.id))))
        }
        saveShared(null, root)
        val shared = cash("Synthetic shared").id
        assertNull(cash("Synthetic shared").creditProfile?.limitRatioE8)
        dev.valnook.data.ai.RoomAiService(source, dev.valnook.data.ai.MemoryAiKeyStore(), dev.valnook.data.ai.MemoryAiCheckStore(),
            clock, { true }).saveDefaults(9 * 60, false, null, null, null)
        source.openHelper.writableDatabase.execSQL("UPDATE ai_settings SET default_time_now=1")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}

        val target = database("v17-target")
        restore(target, output.toByteArray())
        assertTrue(target.ai().settings()!!.default_time_now)
        assertEquals(540, target.ai().settings()!!.default_time_minutes)
        // A backup from before the two columns: the fixed default time and no ratio.
        restore(target, downgradeToLegacySchema(output.toByteArray(), 16))
        assertFalse(target.ai().settings()!!.default_time_now)
        assertEquals(540, target.ai().settings()!!.default_time_minutes)
        assertNull(target.credit().profile(shared)?.limit_ratio_e8)
        assertEquals(root, target.credit().profile(shared)?.limit_source_account_id)

        // A ratio is above zero and only on a card that shares another's limit in another currency; the switch is a
        // boolean.
        val bad = listOf<Triple<PortabilityErrorCode, String, (JSONObject) -> Unit>>(
            Triple(PortabilityErrorCode.RELATIONSHIP_ERROR, "data/credit_account_profiles.jsonl") { row ->
                if (row.getLong("account_id") == shared) row.put("limit_ratio_e8", "0") },
            Triple(PortabilityErrorCode.RELATIONSHIP_ERROR, "data/credit_account_profiles.jsonl") { row ->
                if (row.getLong("account_id") == root) row.put("limit_ratio_e8", "100000000") },
            Triple(PortabilityErrorCode.INVALID_DATA, "data/ai_settings.jsonl") { row -> row.put("default_time_now", "yes") })
        bad.forEach { (code, path, change) ->
            val tampered = rewriteArchive(output.toByteArray()) { files, _ -> files.rewriteJsonl(path, change) }
            expect(code) { runBlocking { engine(target).prepareRestore(ByteArrayInputStream(tampered), "bad.val_backup") {} } }
        }
    }

    @Test fun offshore_yuan_round_trips_and_a_v17_backup_restores_with_it_added() = runBlocking {
        val source = database("cnh-source")
        val commands = RoomFinancialCommands(source, clock)
        val bank = commands.testAccount("Synthetic HK bank")
        commands.execute(SetCashBalance(testOperationId(), bank, "CNY", 10_000, null))
        val before = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), before) {}
        commands.execute(SetCashBalance(testOperationId(), bank, "CNH", 25_050, null))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        fun listed(bytes: ByteArray) = JSONArray(zipText(bytes, "data/currencies.json")).let { array ->
            (0 until array.length()).map { array.getJSONObject(it).getString("code") }.toSet() }
        val all = Currency.supported.map { it.code }.toSet()
        assertEquals(all, listed(output.toByteArray()))
        fun codes(db: ValnookDatabase) = db.openHelper.readableDatabase.query("SELECT code FROM currencies").use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        suspend fun balances(db: ValnookDatabase) =
            RoomOverview(db).snapshot().cash.map { it.currency.code to it.balance_minor }.sortedBy { it.first }

        val target = database("cnh-target")
        restore(target, output.toByteArray())
        assertEquals(listOf("CNH" to 25_050L, "CNY" to 10_000L), balances(target))
        assertEquals(all, codes(target))

        // A backup from before CNH existed lists every other currency; after the restore CNH is there to use.
        val older = downgradeToLegacySchema(before.toByteArray(), 17)
        assertEquals(all - "CNH", listed(older))
        restore(target, older)
        assertEquals(listOf("CNY" to 10_000L), balances(target))
        assertEquals(all, codes(target))
        assertEquals(dev.valnook.data.database.CurrencyEntity("CNH", 2), target.accounts().currency("CNH"))
        RoomFinancialCommands(target, clock).execute(SetCashBalance(testOperationId(), bank, "CNH", 300, null))
        assertEquals(listOf("CNH" to 300L, "CNY" to 10_000L), balances(target))

        // Each version lists exactly its own currencies: CNH in a version 17 backup, or none in a version 18 one, is
        // a damaged file.
        val cnhIn17 = rewriteArchive(downgradeToLegacySchema(output.toByteArray(), 18)) { _, manifest ->
            manifest.put("dataSchemaVersion", 17) }
        val noCnhIn18 = rewriteArchive(downgradeToLegacySchema(before.toByteArray(), 18)) { files, manifest ->
            files.keepCurrenciesOf(17, manifest) }
        listOf(cnhIn17, noCnhIn18).forEach { bad ->
            expect(PortabilityErrorCode.INVALID_DATA) {
                runBlocking { engine(target).prepareRestore(ByteArrayInputStream(bad), "bad.val_backup") {} } }
        }
        assertEquals(listOf("CNH" to 300L, "CNY" to 10_000L), balances(target))
    }

    @Test fun price_sources_and_instrument_codes_round_trip_and_a_v18_backup_restores_prices_as_typed() = runBlocking {
        val source = database("quote-source")
        val commands = RoomFinancialCommands(source, clock)
        val account = commands.testAccount("Synthetic broker")
        val type = commands.testType("Synthetic funds")
        val instrument = source.ledger().investment(commands.testInvestment(account, "Synthetic US fund", "SPY", type,
            "USD", 0, dev.valnook.domain.money.DecimalRules.parse_e8("600"), null))!!.instrument_id
        val today = clock.instant().atZone(clock.zone).toLocalDate().toEpochDay()
        fun start(day: Long) = dev.valnook.data.quote.CloseDates.startOf(day, clock.zone)
        listOf("TRADE" to 1L, "EODHD" to 2L, "FINNHUB" to 3L).forEach { (from, days) ->
            source.statistics().insertPrice(dev.valnook.data.database.InstrumentPriceEntity(instrument_id = instrument,
                price_e5 = 60_000_000 + days, currency_code = "USD", effective_at_ms = start(today - days),
                created_at_ms = clock.millis(), source = from, close_day = (today - days).takeIf { from != "TRADE" }))
        }
        val link = dev.valnook.data.database.InstrumentQuoteLinkEntity(instrument, "SPY.US", "SPY", true, revision = 2,
            updated_at_ms = 5, eodhd_currency = "USD")
        source.quotes().saveLink(link)
        // This device's record of fetching stays behind.
        source.quotes().saveInstrumentState(dev.valnook.data.database.InstrumentQuoteStateEntity(instrument,
            last_close_day = 20_433, last_error = "SYNTHETIC_ERROR"))
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        assertFalse(zipPayload(output.toByteArray()).values.any { it.toString(Charsets.UTF_8).contains("SYNTHETIC_ERROR") })
        fun sources(db: ValnookDatabase) = db.openHelper.readableDatabase
            .query("SELECT source FROM instrument_price_history ORDER BY effective_at_ms").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        assertEquals(listOf("FINNHUB", "EODHD", "TRADE", "MANUAL"), sources(source))
        fun closes(db: ValnookDatabase) = db.openHelper.readableDatabase
            .query("SELECT close_day,effective_at_ms FROM instrument_price_history WHERE close_day IS NOT NULL ORDER BY close_day")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getLong(1)) } }
        val days = listOf(today - 3, today - 2).map { it to start(it) }
        assertEquals(days, closes(source))

        // A target with a fetch record of its own: it named the replaced instruments, so it goes.
        val target = database("quote-target")
        target.quotes().saveInstrumentState(dev.valnook.data.database.InstrumentQuoteStateEntity(77, last_close_day = 1))
        target.quotes().insertGaps(listOf(dev.valnook.data.database.QuoteGapEntity(instrument_id = 77, from_day = 1,
            to_day = 2, status = dev.valnook.data.database.QuoteGapStatus.PENDING, created_at_ms = 1)))
        restore(target, output.toByteArray())
        assertEquals(sources(source), sources(target))
        assertEquals(days, closes(target))
        assertEquals(listOf(link), target.quotes().links())
        // The target's own switch is off, so the price is not updated there and can be typed.
        assertFalse(target.quotes().priceSynced(instrument))
        assertNull(target.quotes().instrumentState(77))
        assertNull(target.quotes().instrumentState(instrument))
        assertTrue(target.quotes().pendingGaps().isEmpty())

        // From before closes had a day of their own: it is worked out from their time, here of a device in New York
        // that had stored one of the days twice, and they are dated where this device is.
        val elsewhere = rewriteRows(downgradeToLegacySchema(output.toByteArray(), 19), "data/price_history.jsonl") { lines ->
            fun shifted(line: String) = JSONObject(line).apply {
                if (getString("price_source") in listOf("EODHD", "FINNHUB")) put("effective_at_ms",
                    dev.valnook.data.quote.CloseDates.startOf(if (getString("price_source") == "EODHD") today - 2 else today - 3,
                        java.time.ZoneId.of("America/New_York")).toString())
            }
            val rows = lines.map(::shifted)
            val twice = JSONObject(rows.single { it.getString("price_source") == "EODHD" }.toString())
                .put("id", "900").put("price_e5", "61000000")
            (rows + twice).map { it.toString() }
        }
        restore(target, elsewhere)
        assertEquals(days, closes(target))
        assertEquals(61_000_000L, target.openHelper.readableDatabase
            .query("SELECT price_e5 FROM instrument_price_history WHERE close_day=${today - 2}").use { it.moveToFirst(); it.getLong(0) })
        assertEquals(listOf(link.copy(eodhd_currency = null)), target.quotes().links())

        // A backup from before sources were recorded: every price as typed by hand, and no codes.
        restore(target, downgradeToLegacySchema(output.toByteArray(), 18))
        assertEquals(listOf("MANUAL", "MANUAL", "MANUAL", "MANUAL"), sources(target))
        assertTrue(target.quotes().links().isEmpty())

        // A source this version does not know, or a link no form could save, is a damaged file.
        val bad = listOf<Pair<String, (JSONObject) -> Unit>>(
            "data/price_history.jsonl" to { row -> if (row.getString("price_source") == "EODHD") row.put("price_source", "OTHER") },
            "data/price_history.jsonl" to { row -> if (row.getString("price_source") == "EODHD") row.put("close_date", JSONObject.NULL) },
            "data/price_history.jsonl" to { row -> if (row.getString("price_source") == "TRADE") row.put("close_date", "2026-01-02") },
            "data/instrument_quote_links.jsonl" to { row -> row.put("eodhd_currency", "usd") },
            "data/instrument_quote_links.jsonl" to { row -> row.put("finnhub_symbol", JSONObject.NULL) },
            "data/instrument_quote_links.jsonl" to { row -> row.put("eodhd_symbol", " ") })
        bad.forEach { (path, change) ->
            val tampered = rewriteArchive(output.toByteArray()) { files, _ -> files.rewriteJsonl(path, change) }
            expect(PortabilityErrorCode.INVALID_DATA) {
                runBlocking { engine(target).prepareRestore(ByteArrayInputStream(tampered), "bad.val_backup") {} } }
        }
        assertTrue(target.quotes().links().isEmpty())
    }

    @Test fun bill_tags_round_trip_and_an_older_backup_restores_without_them() = runBlocking {
        val source = database("tags-source")
        val commands = RoomFinancialCommands(source, clock)
        val account = commands.execute(SaveAccount(testOperationId(), null, null, "Synthetic Bank", "",
            listOf(CashBalanceChange("CNY", 100_000, null, name = "Synthetic cash")))).id
        val cash = RoomOverview(source).snapshot().cash.single { it.account_id == account }.id
        val trip = commands.execute(SaveBillTag(testOperationId(), null, null, "Trip", "red")).id
        val work = commands.execute(SaveBillTag(testOperationId(), null, null, "Work", "blue")).id
        commands.execute(SetBillTagHidden(testOperationId(), work, 1, true))
        commands.execute(ReorderBillTags(testOperationId(), listOf(work, trip)))
        val bill = commands.execute(SaveBill(testOperationId(), null, null, dev.valnook.domain.model.BillDraft(
            dev.valnook.domain.model.BillType.EXPENSE, clock.millis(), 2_000, "CNY", 0, cash, 2_000,
            categoryId = source.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'")
                .use { it.moveToFirst(); it.getLong(0) }, note = "Synthetic dinner", tagIds = listOf(trip, work)))).id
        dev.valnook.data.ai.RoomAiService(source, dev.valnook.data.ai.MemoryAiKeyStore(), dev.valnook.data.ai.MemoryAiCheckStore(),
            clock, { true }).savePersonal("rule", "", "")
        source.openHelper.writableDatabase.execSQL("UPDATE ai_settings SET auto_tag=1")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val bytes = output.toByteArray()
        assertTrue("bill-tags-v1" in JSONObject(zipText(bytes, "manifest.json")).getJSONArray("requiredFeatures").toString())

        // The target's own tags go; the source's come back with their colours, order, hidden state and bills.
        val target = database("tags-target")
        RoomFinancialCommands(target, clock).execute(SaveBillTag(testOperationId(), null, null, "Synthetic old", "green"))
        restore(target, bytes)
        val bills = dev.valnook.data.repository.RoomBills(target)
        assertEquals(listOf(Triple("Work", "blue", true), Triple("Trip", "red", false)),
            bills.observeTags().first().map { Triple(it.name, it.colorKey, it.hidden) })
        assertEquals(listOf(trip, work).sorted(), bills.observeBill(bill).first()!!.tagIds)
        fun autoTag(db: ValnookDatabase) = db.openHelper.readableDatabase.query("SELECT auto_tag FROM ai_settings").use {
            assertTrue(it.moveToFirst()); it.getInt(0) }
        assertEquals(1, autoTag(target))

        // A backup from before tags restores with none, and the AI does not tag bills.
        restore(target, downgradeToLegacySchema(bytes, 21))
        assertTrue(bills.observeTags().first().isEmpty())
        assertEquals(emptyList<Long>(), bills.observeBill(bill).first()!!.tagIds)
        assertEquals(0, autoTag(target))

        // Tags a device could not have made are refused before anything changes.
        val other = database("tags-bad-target")
        listOf<(JSONObject) -> Unit>({ it.put("name", "#Trip") }, { it.put("normalized_name", "TRIP") },
            { it.put("color_key", "gold") }, { it.put("name", "a,b"); it.put("normalized_name", "a,b") })
            .forEach { change ->
                val tampered = rewriteRows(bytes, "data/bill_tags.jsonl") { lines ->
                    lines.map { line -> JSONObject(line).also { if (it.getString("name") == "Trip") change(it) }.toString() } }
                expect(PortabilityErrorCode.INVALID_DATA) { runBlocking { engine(other).prepareRestore(ByteArrayInputStream(tampered), "bad.val_backup") {} } }
            }
        val clash = rewriteRows(bytes, "data/bill_tags.jsonl") { lines ->
            lines.map { line -> JSONObject(line).also { if (it.getString("name") == "Work") { it.put("name", "TRIP"); it.put("normalized_name", "trip") } }.toString() } }
        expectOneOf(setOf(PortabilityErrorCode.INVALID_DATA, PortabilityErrorCode.RELATIONSHIP_ERROR)) {
            runBlocking { engine(other).prepareRestore(ByteArrayInputStream(clash), "clash.val_backup") {} } }
        val missing = rewriteRows(bytes, "data/bill_tag_links.jsonl") { lines ->
            lines.map { line -> JSONObject(line).apply { if (getString("tag_id") == work.toString()) put("tag_id", "999") }.toString() } }
        expectOneOf(setOf(PortabilityErrorCode.INVALID_DATA, PortabilityErrorCode.RELATIONSHIP_ERROR)) {
            runBlocking { engine(other).prepareRestore(ByteArrayInputStream(missing), "missing.val_backup") {} } }
        assertTrue(dev.valnook.data.repository.RoomBills(other).observeTags().first().isEmpty())
    }

    @Test fun ai_settings_a_form_could_not_hold_are_rejected() = runBlocking {
        val source = database("ai-bad-source")
        dev.valnook.data.ai.RoomAiService(source, dev.valnook.data.ai.MemoryAiKeyStore(), dev.valnook.data.ai.MemoryAiCheckStore(),
            clock, { true }).savePersonal("rule", "", "")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = database("ai-bad-target")
        listOf<(JSONObject) -> Unit>({ it.put("id", 2) }, { it.put("base_url", "ftp://x.test") }, { it.put("extra_params", "[1]") },
            { it.put("default_time_minutes", 1440) }, { it.put("my_rules", "x".repeat(2001)) }, { it.put("user_nickname", "x".repeat(21)) })
            .forEach { change ->
                val tampered = rewriteRows(output.toByteArray(), "data/ai_settings.jsonl") { lines -> lines.map { JSONObject(it).also(change).toString() } }
                expect(PortabilityErrorCode.INVALID_DATA) { runBlocking { engine(target).prepareRestore(ByteArrayInputStream(tampered), "bad.val_backup") {} } }
            }
    }

    @Test fun schema9_backup_restores_with_an_empty_history_and_its_rates() = runBlocking {
        val source = fxSource("fx-schema9-source")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = fxTarget("fx-schema9-target")
        restore(target, downgradeToLegacySchema(output.toByteArray(), 9))
        assertTrue(target.fx().history("CNY").isEmpty() && target.fx().history("USD").isEmpty())
        assertEquals(source.overview().rates(), target.overview().rates())
        assertEquals(FxLocalStateEntity(auto_enabled = false, notice_dismissed = true), target.fx().localState())
    }

    @Test fun fx_history_with_another_base_or_bad_rows_is_rejected_before_target_rows_change() = runBlocking {
        val source = fxSource("fx-bad-source")
        val output = ByteArrayOutputStream()
        engine(source).createBackup(testOperationId(), output) {}
        val target = fxTarget("fx-bad-target")
        val before = target.fx().history("USD")
        val cases = listOf<Pair<PortabilityErrorCode, (JSONObject) -> Unit>>(
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("base_currency", "EUR") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("quote_currency", "CNY") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("source_date", "2026-12-31") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("rate", "-0.14") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("rate", "1.4E-1") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("rate", "0") },
            PortabilityErrorCode.INVALID_DATA to { row -> row.put("local_date", "2026-02-30") }
        )
        cases.forEach { (code, change) ->
            val tampered = rewriteFxRows(output.toByteArray()) { lines ->
                listOf(JSONObject(lines.first()).also(change).toString()) + lines.drop(1)
            }
            expect(code) { runBlocking { engine(target).prepareRestore(ByteArrayInputStream(tampered), "bad.val_backup") {} } }
        }
        // Constraint failures surface while loading the candidate, before the relationship checks run.
        val constraint = setOf(PortabilityErrorCode.INVALID_DATA, PortabilityErrorCode.RELATIONSHIP_ERROR)
        val unknownQuote = rewriteFxRows(output.toByteArray()) { lines ->
            listOf(JSONObject(lines.first()).put("quote_currency", "XYZ").toString()) + lines.drop(1)
        }
        expectOneOf(constraint) {
            runBlocking { engine(target).prepareRestore(ByteArrayInputStream(unknownQuote), "xyz.val_backup") {} }
        }
        val duplicate = rewriteFxRows(output.toByteArray()) { lines -> lines + lines.first() }
        expectOneOf(constraint) {
            runBlocking { engine(target).prepareRestore(ByteArrayInputStream(duplicate), "dup.val_backup") {} }
        }
        assertEquals(before, target.fx().history("USD"))
    }

    /** Rewrites the history file and keeps sizes, hashes and record counts consistent, so only the content is wrong. */
    private fun rewriteFxRows(bytes: ByteArray, change: (List<String>) -> List<String>): ByteArray =
        rewriteRows(bytes, "data/fx_rate_history.jsonl", change)

    private fun rewriteRows(bytes: ByteArray, path: String, change: (List<String>) -> List<String>): ByteArray =
        rewriteArchive(bytes) { files, manifest ->
            val lines = change(files.getValue(path).toString(Charsets.UTF_8).lines().filter { it.isNotBlank() })
            files[path] = lines.joinToString("") { it + "\n" }.toByteArray()
            val totals = JSONObject(files.getValue("verification/snapshot_totals.json").toString(Charsets.UTF_8))
            totals.getJSONObject("recordCounts").put(path, lines.size.toString())
            files["verification/snapshot_totals.json"] = totals.toString().toByteArray()
            val rows = manifest.getJSONArray("files")
            repeat(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                if (row.getString("path") == path) row.put("recordCount", lines.size)
            }
        }

    private fun downgradeToLegacySchema(bytes: ByteArray, version: Int = 1): ByteArray = rewriteArchive(bytes) { files, manifest ->
        files.keepCurrenciesOf(version, manifest)
        if (version < 6) { files.remove("data/wallet_cards.jsonl"); files.remove("data/wallet_card_images.jsonl") }
        if (version < 8) files.remove("data/account_groups.jsonl")
        if (version < 10) files.remove("data/fx_rate_history.jsonl")
        if (version < 11) { files.remove("data/bill_categories.jsonl"); files.remove("data/bill_entries.jsonl") }
        if (version < 13) files.remove("data/bill_attachments.jsonl")
        if (version < 14) files.remove("data/ai_settings.jsonl")
        if (version < 19) {
            files.remove("data/instrument_quote_links.jsonl")
            files["data/price_history.jsonl"] = files.getValue("data/price_history.jsonl").toString(Charsets.UTF_8)
                .lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                    JSONObject(line).apply { remove("price_source") }.toString() + "\n" }.toByteArray()
        }
        if (version < 22) {
            files.remove("data/bill_tags.jsonl"); files.remove("data/bill_tag_links.jsonl")
            if (version >= 14) files["data/ai_settings.jsonl"] = files.getValue("data/ai_settings.jsonl").toString(Charsets.UTF_8)
                .lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                    JSONObject(line).apply { remove("auto_tag") }.toString() + "\n" }.toByteArray()
        }
        if (version < 21) files["preferences/appearance.json"] = JSONObject(files.getValue("preferences/appearance.json")
            .toString(Charsets.UTF_8)).apply { listOf("theme", "liquidGlass", "pageGlow", "classicOnPowerSave",
                "glassStrength", "customGlass").forEach { remove(it) } }.toString().toByteArray()
        if (version < 20) listOf("data/price_history.jsonl" to "close_date",
            "data/instrument_quote_links.jsonl" to "eodhd_currency").forEach { (path, column) ->
            files[path]?.let { bytes -> files[path] = bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
                .joinToString("") { line -> JSONObject(line).apply { remove(column) }.toString() + "\n" }.toByteArray() }
        }
        if (version in 14..16) files["data/ai_settings.jsonl"] = files.getValue("data/ai_settings.jsonl").toString(Charsets.UTF_8)
            .lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                JSONObject(line).apply { if (version == 14) remove("default_keep_images"); remove("default_time_now") }.toString() + "\n" }.toByteArray()
        if (version == 11) files["data/bill_entries.jsonl"] = files.getValue("data/bill_entries.jsonl").toString(Charsets.UTF_8)
            .lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                JSONObject(line).apply { remove("account_deleted") }.toString() + "\n" }.toByteArray()
        if(version < 4) files.remove("data/account_icon_images.jsonl")
        if (version in 6..8) files["data/wallet_card_images.jsonl"] = files.getValue("data/wallet_card_images.jsonl").toString(Charsets.UTF_8)
            .lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                JSONObject(line).apply { remove("label"); remove("added_at_ms") }.toString() + "\n" }.toByteArray()
        if (version == 1) files.remove("data/credit_account_profiles.jsonl")
        if (version in 2..16) files["data/credit_account_profiles.jsonl"] = files.getValue("data/credit_account_profiles.jsonl")
            .toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }.joinToString("") { line ->
                JSONObject(line).apply { if (version <= 15) remove("statement_day_included"); remove("limit_ratio_e8") }.toString() + "\n" }.toByteArray()
        listOf("data/accounts.jsonl", "data/cash_accounts.jsonl").forEach { path ->
            files[path] = files.getValue(path).toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
                .joinToString("\n", postfix = "\n") { line -> JSONObject(line).apply { if (version < 8) remove("group_id"); if (version < 3) remove("display_order"); if(version < 4) { remove("icon_type"); remove("icon_value") }; if(version < 5) listOf("show_deposit_summary", "show_investment_summary", "include_in_available_cash", "show_on_accounts_page").forEach { remove(it) }; if (version < 11) { remove("is_favorite"); remove("favorite_order") } }.toString() }.toByteArray()
        }
        val totals = JSONObject(files.getValue("verification/snapshot_totals.json").toString(Charsets.UTF_8))
        if (version < 6) {
            totals.getJSONObject("recordCounts").remove("data/wallet_cards.jsonl")
            totals.getJSONObject("recordCounts").remove("data/wallet_card_images.jsonl")
        }
        if (version < 8) totals.getJSONObject("recordCounts").remove("data/account_groups.jsonl")
        if (version < 10) totals.getJSONObject("recordCounts").remove("data/fx_rate_history.jsonl")
        if (version < 11) listOf("data/bill_categories.jsonl", "data/bill_entries.jsonl").forEach { totals.getJSONObject("recordCounts").remove(it) }
        if (version < 13) totals.getJSONObject("recordCounts").remove("data/bill_attachments.jsonl")
        if (version < 14) totals.getJSONObject("recordCounts").remove("data/ai_settings.jsonl")
        if (version < 19) totals.getJSONObject("recordCounts").remove("data/instrument_quote_links.jsonl")
        if (version < 22) listOf("data/bill_tags.jsonl", "data/bill_tag_links.jsonl").forEach { totals.getJSONObject("recordCounts").remove(it) }
        if(version < 4) totals.getJSONObject("recordCounts").remove("data/account_icon_images.jsonl")
        if (version == 1) totals.getJSONObject("recordCounts").remove("data/credit_account_profiles.jsonl")
        files["verification/snapshot_totals.json"] = totals.toString().toByteArray()
        manifest.put("dataSchemaVersion", version)
        manifest.put("requiredFeatures", JSONArray(listOf("audit-v1", "overwrite-restore-v1", "portable-model-v1") +
            (if (version >= 2) listOf("credit-accounts-v1") else emptyList()) +
            (if (version >= 3) listOf("account-order-v1") else emptyList()) +
            (if (version >= 4) listOf("account-icons-v1") else emptyList()) +
            (if (version >= 5) listOf("account-presentation-v1") else emptyList()) +
            (if (version >= 6) listOf("wallet-cards-v1") else emptyList()) +
            (if (version >= 7) listOf("wallet-face-style-v1") else emptyList()) +
            (if (version >= 8) listOf("account-groups-v1") else emptyList()) +
            (if (version >= 9) listOf("wallet-face-library-v1") else emptyList()) +
            (if (version >= 10) listOf("fx-rate-history-v1") else emptyList()) +
            (if (version >= 11) listOf("bills-v1") else emptyList()) +
            (if (version >= 13) listOf("bill-images-v1") else emptyList()) +
            (if (version >= 14) listOf("ai-settings-v1") else emptyList()) +
            (if (version >= 19) listOf("price-sources-v1") else emptyList()) +
            (if (version >= 22) listOf("bill-tags-v1") else emptyList())))
        // Files the older version did not have leave the manifest too.
        val fileRows = manifest.getJSONArray("files")
        val kept = JSONArray()
        repeat(fileRows.length()) { index -> fileRows.getJSONObject(index).let { if (it.getString("path") in files) kept.put(it) } }
        manifest.put("files", kept)
    }
}

