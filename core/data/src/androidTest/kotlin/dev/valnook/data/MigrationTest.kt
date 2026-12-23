package dev.valnook.data

import androidx.room.testing.MigrationTestHelper
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.data.database.*
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.Direction
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.UUID
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule val helper=MigrationTestHelper(InstrumentationRegistry.getInstrumentation(),
        ValnookDatabase::class.java,emptyList(),FrameworkSQLiteOpenHelperFactory())
    private val context=ApplicationProvider.getApplicationContext<android.content.Context>()
    @Test fun v1_to_v2_turns_cash_movements_into_entries_and_adds_the_currency_catalog() {
        val name = "migration-v1-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 1).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'Bank','',1,1)")
                execSQL("INSERT INTO cash_balances VALUES (1,'CNY',4000,3,90)")
                execSQL("INSERT INTO asset_types VALUES (1,'Fund','fund',1,1)")
                execSQL("INSERT INTO investments VALUES (1,1,1,'Fund A','FA','CNY',0,100000000,1000000000,1,1,1,1)")
                listOf("set", "trade", "open").forEach {
                    execSQL("INSERT INTO operations VALUES ('$it','fixture','fingerprint',NULL,NULL,10)")
                }
                execSQL("""INSERT INTO investment_trades VALUES
                    (1,1,'trade','BUY',100000000,1000000000,1000,'CNY',1,50,60)""")
                execSQL("""INSERT INTO term_deposits VALUES
                    (1,1,'CNY',2000,250000000,100,200,'SIMPLE',1,'HALF_UP',14,'OPEN',1,NULL,'open',NULL,NULL,70,70)""")
                execSQL("INSERT INTO cash_movements VALUES (1,'set',1,'CNY','SET',7000,0,7000,30)")
                execSQL("INSERT INTO cash_movements VALUES (2,'trade',1,'CNY','TRADE',-1000,7000,6000,60)")
                execSQL("INSERT INTO cash_movements VALUES (3,'open',1,'CNY','TERM_OPEN',-2000,6000,4000,70)")
                close()
            }
            helper.runMigrationsAndValidate(name, 2, true, MIGRATION_1_2).apply {
                query("""SELECT id,original_operation_id,source_kind,source_id,delta_minor,occurred_at_ms,revision,
                    is_deleted FROM cash_entries ORDER BY id""").use {
                    assertTrue(it.moveToNext()); assertEquals("set", it.getString(1))
                    assertEquals("CASH_SET", it.getString(2))
                    assertTrue(it.isNull(3)); assertEquals(7000L, it.getLong(4)); assertEquals(30L, it.getLong(5))
                    assertTrue(it.moveToNext()); assertEquals("TRADE", it.getString(2)); assertEquals(1L, it.getLong(3))
                    assertEquals(-1000L, it.getLong(4)); assertEquals(50L, it.getLong(5))
                    assertTrue(it.moveToNext()); assertEquals("TERM_OPEN", it.getString(2))
                    assertEquals(1L, it.getLong(3)); assertEquals(-2000L, it.getLong(4))
                    assertEquals(1L, it.getLong(6)); assertEquals(0L, it.getLong(7))
                    assertFalse(it.moveToNext())
                }
                query("SELECT revision,is_deleted,updated_at_ms FROM investment_trades WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0))
                    assertEquals(0L, it.getLong(1)); assertEquals(60L, it.getLong(2))
                }
                query("SELECT balance_minor,revision FROM cash_balances").use {
                    assertTrue(it.moveToFirst()); assertEquals(4000L, it.getLong(0)); assertEquals(3L, it.getLong(1))
                }
                query("SELECT fraction_digits FROM currencies WHERE code IN ('CNY','JPY','KWD') ORDER BY code").use {
                    assertTrue(it.moveToNext()); assertEquals(2, it.getInt(0))
                    assertTrue(it.moveToNext()); assertEquals(0, it.getInt(0))
                    assertTrue(it.moveToNext()); assertEquals(3, it.getInt(0))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v16_to_v17_preserves_cards_and_adds_only_empty_local_identity() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-private-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,16).apply {
                execSQL("INSERT INTO wallet_cards(id,name,image_key,bound_cash_account_id,display_order,created_at_ms,updated_at_ms,revision,binding_lost) VALUES (4,'Preserved',NULL,NULL,7,100,200,3,0)")
                close()
            }
            helper.runMigrationsAndValidate(name,17,true,MIGRATION_16_17).apply {
                query("SELECT name,display_order,revision FROM wallet_cards WHERE id=4").use {
                    assertTrue(it.moveToFirst());assertEquals("Preserved",it.getString(0));assertEquals(7,it.getInt(1));assertEquals(3,it.getInt(2))
                }
                query("SELECT count(*) FROM local_wallet_identity").use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
                execSQL("PRAGMA foreign_keys=ON")
                execSQL("INSERT INTO local_wallet_identity(card_id,token) VALUES (4,'local-only-token')")
                execSQL("DELETE FROM wallet_cards WHERE id=4")
                query("SELECT count(*) FROM local_wallet_identity").use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
                query("PRAGMA foreign_key_check").use{assertFalse(it.moveToFirst())}
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v15_wallet_migration_preserves_navigation_and_starts_empty() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-wallet-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,15).apply {
                execSQL("INSERT INTO app_settings(id,base_currency,language,gain_loss_scheme,revision,navigation_order,navigation_visible) VALUES (1,NULL,'SYSTEM','GREEN_GAIN',1,'INVESTMENTS,ACCOUNTS,SETTINGS,STATISTICS','ACCOUNTS,SETTINGS')")
                close()
            }
            helper.runMigrationsAndValidate(name,16,true,MIGRATION_15_16).apply {
                query("SELECT navigation_order,navigation_visible FROM app_settings").use {
                    assertTrue(it.moveToFirst());assertEquals("INVESTMENTS,ACCOUNTS,WALLET,SETTINGS,STATISTICS",it.getString(0))
                    assertEquals(setOf("ACCOUNTS","SETTINGS","WALLET"),it.getString(1).split(',').toSet())
                }
                query("SELECT COUNT(*) FROM wallet_cards").use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
                close()
            }
        }finally{context.deleteDatabase(name)}
    }
    @Test fun v14_account_preferences_default_to_existing_behavior() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v14-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,14).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Bank','',0,0)")
                execSQL("INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms,name,note,currency_locked,created_at_ms) VALUES (1,1,'CNY',-123,1,0,'Cash','',1,0)")
                close()
            }
            helper.runMigrationsAndValidate(name,15,true,MIGRATION_14_15).apply {
                query("SELECT show_deposit_summary,show_investment_summary FROM savings_accounts").use {
                    assertTrue(it.moveToFirst());assertEquals(1,it.getInt(0));assertEquals(1,it.getInt(1))
                }
                query("SELECT include_in_available_cash,show_on_accounts_page,balance_minor FROM cash_accounts").use {
                    assertTrue(it.moveToFirst());assertEquals(1,it.getInt(0));assertEquals(1,it.getInt(1));assertEquals(-123,it.getInt(2))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v3_shared_catalog_cost_cache_and_irreversible_locks_preserve_history(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v3-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 3).apply {
                execSQL("INSERT INTO currencies VALUES ('USD',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'账户一','备注',0,0)")
                execSQL("INSERT INTO savings_accounts VALUES (2,'账户二','',0,0)")
                execSQL("INSERT INTO asset_types VALUES (1,'ETF','etf',0,0)")
                // Equal codes in the old schema are not proof of a shared identity.
                execSQL("INSERT INTO investments VALUES (1,1,1,'QQQ','QQQ','USD',1000000000,600000000,18012345678,0,3,0,30,10000000000,'HOLDING',30)")
                execSQL("INSERT INTO investments VALUES (2,2,1,'QQQ','QQQ','USD',0,0,18000000000,0,3,0,30,NULL,'PENDING',0)")
                execSQL("INSERT INTO operations VALUES ('old-sell','SELL','preserve-me','INVESTMENT_TRADE',1,30)")
                execSQL("INSERT INTO operations VALUES ('old-deleted','BUY','preserve-deleted','INVESTMENT_TRADE',2,30)")
                execSQL("INSERT INTO investment_trades VALUES (1,1,'old-sell','SELL',400000000,13000000000,52000,'USD',0,30,30,2,0,30)")
                execSQL("INSERT INTO investment_trades VALUES (2,2,'old-deleted','BUY',100000000,10000000000,10000,'USD',0,20,20,2,1,30)")
                close()
            }
            helper.runMigrationsAndValidate(name, 4, true, MIGRATION_3_4).apply {
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                query("SELECT COUNT(*) FROM instruments WHERE currency_locked=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0))
                }
                query("SELECT remaining_cost,realized_profit,algorithm_version FROM investments WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals("600", it.getString(0))
                    assertEquals("120", it.getString(1)); assertEquals(2, it.getInt(2))
                }
                query("SELECT current_price_e5 FROM instruments WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(18012346L, it.getLong(0))
                }
                query("SELECT request_fingerprint FROM operations WHERE operation_id='old-sell'").use {
                    assertTrue(it.moveToFirst()); assertEquals("preserve-me", it.getString(0))
                }
                query("SELECT COUNT(*) FROM investment_trades").use {
                    assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v2_archive_backfill_ignores_deleted_trades_and_keeps_unknown_cost() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v2-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,2).apply {
                execSQL("INSERT INTO currencies VALUES ('USD',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'旧账户','',0,0)")
                execSQL("INSERT INTO asset_types VALUES (1,'旧类型','旧类型',0,0)")
                execSQL("INSERT INTO investments VALUES (1,1,1,'清仓','QQQ','USD',1000000000,0,12000000000,0,2,10,30)")
                execSQL("INSERT INTO investments VALUES (2,1,1,'草稿','','USD',0,0,0,0,3,15,40)")
                for(id in 1..2) {
                    execSQL("INSERT INTO operations VALUES (?,?,?,?,?,?)",arrayOf<Any>("old-$id","fixture","fingerprint","INVESTMENT_TRADE",id,20))
                    execSQL("INSERT INTO investment_trades VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any>(id,id,"old-$id",if(id==1)"SELL" else "BUY",1000000000,12000000000,120000,"USD",0,20,20,1,if(id==1)0 else 1,20))
                }
                close()
            }
            helper.runMigrationsAndValidate(name,3,true,MIGRATION_2_3).apply {
                query("SELECT position_state,last_activity_at_ms,opening_cost_price_e8 FROM investments ORDER BY id").use {
                    assertTrue(it.moveToNext());assertEquals("CLOSED",it.getString(0));assertEquals(20L,it.getLong(1));assertTrue(it.isNull(2))
                    assertTrue(it.moveToNext());assertEquals("PENDING",it.getString(0));assertEquals(15L,it.getLong(1));assertTrue(it.isNull(2))
                }
                query("PRAGMA foreign_key_check").use{assertFalse(it.moveToFirst())}
                close()
            }
        } finally {context.deleteDatabase(name)}
    }
    @Test fun v4_to_v5_performs_only_the_authorized_business_reset_and_keeps_currency_catalog() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v4-reset-${UUID.randomUUID()}.db"
        helper.createDatabase(name,4).apply {
            execSQL("INSERT INTO currencies VALUES ('CNY',2)")
            execSQL("INSERT INTO currencies VALUES ('USD',2)")
            execSQL("INSERT INTO savings_accounts VALUES (1,'旧账户','旧备注',0,0,1)")
            execSQL("INSERT INTO cash_balances VALUES (1,'CNY',91010,4,50)")
            execSQL("INSERT INTO asset_types VALUES (1,'旧类型','旧类型',0,0)")
            execSQL("INSERT INTO instruments VALUES (1,1,'旧投资','OLD','CNY',12000000,1,1,50,0,50)")
            execSQL("INSERT INTO investments VALUES (1,1,1,1000000000,1300000000,3,0,50,10000000000,0,'130','30',1,2,'HOLDING',50)")
            execSQL("INSERT INTO operations VALUES ('old-buy','BUY','fingerprint','INVESTMENT_TRADE',1,50)")
            execSQL("INSERT INTO investment_trades VALUES (1,1,'old-buy','BUY',300000000,10000000000,30000,'CNY',1,50,50,1,0,50)")
            execSQL("INSERT INTO app_settings VALUES (1,'CNY',1)")
            execSQL("INSERT INTO fx_rates VALUES ('USD','CNY','7.2',50)")
            close()
        }
        try {
            helper.runMigrationsAndValidate(name,5,true,MIGRATION_4_5).apply {
                query("PRAGMA foreign_key_check").use{assertFalse(it.moveToFirst())}
                query("SELECT GROUP_CONCAT(code, ',') FROM currencies ORDER BY code").use {
                    assertTrue(it.moveToFirst());assertEquals("CNY,USD",it.getString(0))
                }
                listOf("savings_accounts","cash_accounts","asset_types","instruments","investments",
                    "investment_trades","term_deposits","cash_entries","cash_movements","operations",
                    "app_settings","fx_rates").forEach { table ->
                    query("SELECT COUNT(*) FROM $table").use {
                        assertTrue(it.moveToFirst());assertEquals("$table should be reset",0,it.getInt(0))
                    }
                }
                query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='cash_balances'").use {
                    assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))
                }
                close()
            }
        } finally {context.deleteDatabase(name)}
    }
    @Test fun v5_to_v6_preserves_trades_with_zero_fee_and_updates_cost_algorithm() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v5-fee-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,5).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision) VALUES (1,'账户','',0,0,1)")
                execSQL("INSERT INTO asset_types VALUES (1,'A股股票','a股股票',0,0)")
                execSQL("INSERT INTO instruments VALUES (1,1,'贵州茅台','600519.SH','CNY',146820000,1,1,1,0,0,0)")
                execSQL("INSERT INTO investments VALUES (1,1,1,100000000,100000000,1,0,0,10000000000,0,'100','0',1,2,'HOLDING',0)")
                execSQL("INSERT INTO operations VALUES ('buy','ACCOUNT_TRADE','fingerprint','INVESTMENT_TRADE',1,0)")
                execSQL("INSERT INTO investment_trades VALUES (1,1,'buy','BUY',100000000,10000000000,10000,'CNY',0,NULL,1,0,1,0,0)")
                close()
            }
            helper.runMigrationsAndValidate(name,6,true,MIGRATION_5_6).apply {
                query("SELECT fee_minor FROM investment_trades WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(0L,it.getLong(0))
                }
                query("SELECT algorithm_version FROM investments WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(3,it.getInt(0))
                }
                query("SELECT remaining_cost,realized_profit,holding_quantity_e8 FROM investments WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals("100",it.getString(0))
                    assertEquals("0",it.getString(1));assertEquals(100000000L,it.getLong(2))
                }
                query("SELECT operation_id,amount_minor,quantity_e8,execution_price_e8 FROM investment_trades WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals("buy",it.getString(0))
                    assertEquals(10000L,it.getLong(1));assertEquals(100000000L,it.getLong(2))
                    assertEquals(10000000000L,it.getLong(3))
                }
                query("SELECT request_fingerprint,result_kind,result_id FROM operations WHERE operation_id='buy'").use {
                    assertTrue(it.moveToFirst());assertEquals("fingerprint",it.getString(0))
                    assertEquals("INVESTMENT_TRADE",it.getString(1));assertEquals(1L,it.getLong(2))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally {context.deleteDatabase(name)}
    }

    @Test fun v6_to_v7_preserves_rows_and_creates_reliable_statistics_baseline() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v6-statistics-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,6).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision) VALUES (1,'账户','备注',1,1,1)")
                execSQL("INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,currency_locked,created_at_ms) VALUES (1,'CNY',12345,1,1,1,'现金','',1,1)")
                execSQL("INSERT INTO asset_types VALUES (1,'股票','股票',1,1)")
                execSQL("INSERT INTO instruments VALUES (1,1,'示例','EX','CNY',12000000,0,1,0,1,1,1)")
                execSQL("INSERT INTO app_settings(id,base_currency,revision,language,gain_loss_scheme) VALUES (1,'CNY',1,'ZH_HANS','GREEN_GAIN')")
                close()
            }
            helper.runMigrationsAndValidate(name,7,true,MIGRATION_6_7).apply {
                query("SELECT name,note FROM savings_accounts WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals("账户",it.getString(0));assertEquals("备注",it.getString(1))
                }
                query("SELECT navigation_order,navigation_visible FROM app_settings WHERE id=1").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("ACCOUNTS,INVESTMENTS,STATISTICS,SETTINGS",it.getString(0))
                    assertEquals("ACCOUNTS,INVESTMENTS,STATISTICS,SETTINGS",it.getString(1))
                }
                query("SELECT COUNT(*) FROM instrument_price_history WHERE instrument_id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(1,it.getInt(0))
                }
                query("SELECT amount_long FROM statistics_baseline_items WHERE item_kind='CASH' AND reference_id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(12345L,it.getLong(0))
                }
                query("SELECT rule_version,source_revision FROM statistics_state WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(1,it.getInt(0));assertEquals(1L,it.getLong(1))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v7_to_v8_turns_opening_position_into_buy_and_uses_deposit_business_date() {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val name="migration-v7-business-dates-${UUID.randomUUID()}.db"
        val startDay=java.time.LocalDate.of(2025,1,2).toEpochDay()
        try {
            helper.createDatabase(name,7).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'账户','',5000,5000,1)")
                execSQL("INSERT INTO cash_accounts VALUES (1,'CNY',100000,1,5000,1,'现金','',1,5000)")
                execSQL("INSERT INTO asset_types VALUES (1,'股票','股票',5000,5000)")
                execSQL("INSERT INTO instruments VALUES (1,1,'示例','EX','CNY',12000000,1,1,1,5000,5000,5000)")
                execSQL("""INSERT INTO investments VALUES
                    (1,1,1,200000000,200000000,1,5000,6000,10000000000,1234,'200','0',1,3,'HOLDING',1234)""")
                execSQL("INSERT INTO operations VALUES ('deposit-open','OPEN_DEPOSIT','fixture','TERM_DEPOSIT',1,9000)")
                execSQL("""INSERT INTO term_deposits VALUES
                    (1,1,'CNY',50000,300000000,$startDay,${startDay+90},'ACTUAL_DAYS_365',1,
                    'HALF_UP',370,'OPEN',1,NULL,1,NULL,'deposit-open',NULL,NULL,9000,9000,1)""")
                execSQL("""INSERT INTO cash_entries VALUES
                    (1,'deposit-open',1,'CNY',1,'TERM_OPEN',1,-50000,9000,'',1,0,9000,9000)""")
                execSQL("INSERT INTO statistics_state VALUES (1,3,1,0,NULL)")
                execSQL("INSERT INTO statistics_cache VALUES ('TOTAL_ASSETS',$startDay,'1',1,3,1,9000)")
                close()
            }
            helper.runMigrationsAndValidate(name,8,true,MIGRATION_7_8).apply {
                query("""SELECT direction,quantity_e8,execution_price_e8,occurred_at_ms,
                    cash_linked,fee_minor FROM investment_trades WHERE investment_id=1""").use {
                    assertTrue(it.moveToFirst());assertEquals("BUY",it.getString(0))
                    assertEquals(200000000L,it.getLong(1));assertEquals(10000000000L,it.getLong(2))
                    assertEquals(1234L,it.getLong(3));assertEquals(0,it.getInt(4));assertEquals(0L,it.getLong(5))
                    assertFalse(it.moveToNext())
                }
                query("""SELECT opening_quantity_e8,opening_cost_price_e8,opening_at_ms,
                    algorithm_version FROM investments WHERE id=1""").use {
                    assertTrue(it.moveToFirst());assertEquals(0L,it.getLong(0));assertTrue(it.isNull(1))
                    assertEquals(0L,it.getLong(2));assertEquals(4,it.getInt(3))
                }
                val businessTime=java.time.LocalDate.ofEpochDay(startDay)
                    .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                query("SELECT occurred_at_ms FROM cash_entries WHERE source_kind='TERM_OPEN'").use {
                    assertTrue(it.moveToFirst());assertEquals(businessTime,it.getLong(0))
                }
                query("SELECT COUNT(*) FROM statistics_cache").use {
                    assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))
                }
                query("SELECT source_revision,rule_version,earliest_invalidated_epoch_day FROM statistics_state WHERE id=1").use {
                    assertTrue(it.moveToFirst());assertEquals(4L,it.getLong(0));assertEquals(2,it.getInt(1))
                    assertEquals(0L,it.getLong(2))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v8_to_v9_adds_audit_coverage_and_local_generation_without_changing_business_rows() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v8-audit-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 8).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'保留账户','备注',100,100,1)")
                execSQL("INSERT INTO operations VALUES ('legacy-operation','ACCOUNT_SAVE','fingerprint','ACCOUNT',1,100)")
                close()
            }
            helper.runMigrationsAndValidate(name, 9, true, MIGRATION_8_9).apply {
                query("SELECT name,note,revision FROM savings_accounts WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals("保留账户", it.getString(0))
                    assertEquals("备注", it.getString(1)); assertEquals(1L, it.getLong(2))
                }
                query("SELECT protocol_version,tracking_start_database_version,complete_since_start,legacy_history_before_start FROM audit_metadata WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)); assertEquals(9, it.getInt(1))
                    assertEquals(1, it.getInt(2)); assertEquals(1, it.getInt(3))
                }
                query("SELECT dataset_generation,maintenance_in_progress FROM local_maintenance_state WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0)); assertEquals(0, it.getInt(1))
                }
                query("SELECT COUNT(*) FROM audit_events").use {
                    assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v9_to_v10_adds_local_cloud_state_without_changing_business_or_portable_rows() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v9-cloud-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 9).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'保留账户','备注',100,100,1)")
                close()
            }
            helper.runMigrationsAndValidate(name, 10, true, MIGRATION_9_10).apply {
                query("SELECT name,note,revision FROM savings_accounts WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals("保留账户", it.getString(0))
                    assertEquals("备注", it.getString(1)); assertEquals(1L, it.getLong(2))
                }
                query("SELECT automatic_enabled,interval_hours,pause_reason,connection_generation,schedule_generation FROM cloud_backup_state WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertEquals(24, it.getInt(1))
                    assertEquals("NONE", it.getString(2)); assertEquals(1L, it.getLong(3)); assertEquals(1L, it.getLong(4))
                }
                query("SELECT COUNT(*) FROM cloud_backup_attempts").use {
                    assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v10_to_v11_adds_empty_credit_profiles_and_preserves_balance_accounts() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v10-credit-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 10).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (1,'保留账户','备注',100,100,1)")
                execSQL("INSERT INTO cash_accounts VALUES (1,'CNY',-12345,4,200,7,'历史余额账户','保留',1,100)")
                close()
            }
            helper.runMigrationsAndValidate(name, 11, true, MIGRATION_10_11).apply {
                query("SELECT savings_account_id,currency_code,balance_minor,revision,name,note FROM cash_accounts WHERE id=7").use {
                    assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0)); assertEquals("CNY", it.getString(1))
                    assertEquals(-12345L, it.getLong(2)); assertEquals(4L, it.getLong(3))
                    assertEquals("历史余额账户", it.getString(4)); assertEquals("保留", it.getString(5))
                }
                query("SELECT COUNT(*) FROM credit_account_profiles").use {
                    assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v11_to_v12_preserves_previous_order_and_financial_values() {
        val name = "ordering-migration-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 11).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (7,'First','note',10,20,4)")
                execSQL("INSERT INTO savings_accounts VALUES (9,'Second','',11,21,5)")
                execSQL("INSERT INTO cash_accounts VALUES (7,'CNY',-123,3,20,2,'Z','',1,10)")
                execSQL("INSERT INTO cash_accounts VALUES (7,'CNY',456,4,20,3,'A','',1,10)")
                execSQL("INSERT INTO cash_accounts VALUES (9,'CNY',789,5,21,4,'B','',1,11)")
                close()
            }
            helper.runMigrationsAndValidate(name, 12, true, MIGRATION_11_12).apply {
                query("SELECT id,revision FROM savings_accounts ORDER BY display_order,id").use {
                    assertTrue(it.moveToNext()); assertEquals(7L, it.getLong(0)); assertEquals(4L, it.getLong(1))
                    assertTrue(it.moveToNext()); assertEquals(9L, it.getLong(0))
                }
                query("SELECT id,balance_minor,revision FROM cash_accounts WHERE savings_account_id=7 ORDER BY display_order,id").use {
                    assertTrue(it.moveToNext()); assertEquals(3L, it.getLong(0)); assertEquals(456L, it.getLong(1))
                    assertTrue(it.moveToNext()); assertEquals(2L, it.getLong(0)); assertEquals(-123L, it.getLong(1)); assertEquals(3L, it.getLong(2))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v12_to_v13_preserves_accounts_cash_revisions_and_adds_default_icon() {
        val name = "icon-migration-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 12).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts VALUES (7,'Bank','note',10,20,4,2)")
                execSQL("INSERT INTO cash_accounts VALUES (7,'CNY',-12345,3,20,2,'Cash','',1,10,0)")
                close()
            }
            helper.runMigrationsAndValidate(name, 13, true, MIGRATION_12_13).apply {
                query("SELECT name,revision,display_order,icon_type,icon_value FROM savings_accounts WHERE id=7").use {
                    assertTrue(it.moveToFirst()); assertEquals("Bank", it.getString(0)); assertEquals(4L, it.getLong(1))
                    assertEquals(2L, it.getLong(2)); assertEquals("SYMBOL", it.getString(3)); assertEquals("account_balance", it.getString(4))
                }
                query("SELECT balance_minor,revision FROM cash_accounts WHERE id=2").use {
                    assertTrue(it.moveToFirst()); assertEquals(-12345L, it.getLong(0)); assertEquals(3L, it.getLong(1))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v13_to_v14_keeps_the_legacy_connection_and_invalidates_every_old_schedule() {
        val name = "migration-cloud-provider-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 13).apply {
                execSQL("""INSERT INTO cloud_backup_state VALUES
                    (1,'synthetic-account','Synthetic account','legacy-folder',3,1,24,'NONE',7,123,'cycle',
                    'UPLOADING',NULL,100,90,0,'banner','AUTH_REQUIRED',NULL,1)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 14, true, MIGRATION_13_14).apply {
                query("SELECT provider,account_reference,automatic_enabled,connection_generation,schedule_generation,next_due_at_utc_ms,attempt_state FROM cloud_backup_state").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("GOOGLE_DRIVE", it.getString(0)); assertEquals("synthetic-account", it.getString(1))
                    assertEquals(0, it.getInt(2)); assertEquals(4L, it.getLong(3)); assertEquals(8L, it.getLong(4))
                    assertTrue(it.isNull(5)); assertEquals("CANCELLED", it.getString(6))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v17_to_v18_preserves_front_and_private_identity() {
        val name="face-migration-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name,17).apply {
                execSQL("INSERT INTO wallet_cards VALUES (4,'Card',NULL,NULL,3,100,200,2,0)")
                execSQL("INSERT INTO local_wallet_identity VALUES (4,'private-token')");close()
            }
            helper.runMigrationsAndValidate(name,18,true,MIGRATION_17_18).apply {
                query("SELECT name,display_order,revision,face_style FROM wallet_cards WHERE id=4").use {
                    assertTrue(it.moveToFirst());assertEquals("Card",it.getString(0));assertEquals(3,it.getInt(1));assertEquals(2,it.getInt(2));assertTrue(it.isNull(3))
                }
                query("SELECT token FROM local_wallet_identity WHERE card_id=4").use{assertTrue(it.moveToFirst());assertEquals("private-token",it.getString(0))}
                query("PRAGMA foreign_key_check").use{assertFalse(it.moveToFirst())};close()
            }
        } finally {context.deleteDatabase(name)}
    }
    @Test fun v18_to_v19_rebooks_purchases_at_unrounded_notional() {
        val name = "migration-cost-rule-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 18).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'账户','',1,1)")
                execSQL("INSERT INTO asset_types VALUES (1,'基金','基金',1,1)")
                (1..3).forEach {
                    execSQL("INSERT INTO instruments VALUES ($it,1,'标的$it','S$it','CNY',6929400,1,1,1,1,1,1)")
                }
                // Holding: 2.309 x 69.294 settled as 160.00, plus 1 x 10.005 settled as 10.01 with a 0.10 fee.
                execSQL("""INSERT INTO investments VALUES
                    (1,1,1,0,330900000,7,1,1,NULL,0,'170.11','0',1,4,'HOLDING',20),
                    (2,1,2,0,0,3,1,1,NULL,0,'0','0',1,4,'CLOSED',40),
                    (3,1,3,0,0,1,1,1,NULL,0,'0','0',1,4,'PENDING',0)""")
                listOf("b1", "d1", "f1", "b2", "s2").forEach {
                    execSQL("INSERT INTO operations VALUES ('$it','TRADE','fixture','INVESTMENT_TRADE',1,1)")
                }
                execSQL("""INSERT INTO investment_trades VALUES
                    (1,1,'b1','BUY',230900000,6929400000,16000,'CNY',0,NULL,10,1,1,0,1,0),
                    (2,1,'d1','BUY',100000000,100000000,100,'CNY',0,NULL,5,1,2,1,1,0),
                    (3,1,'f1','BUY',100000000,1000500000,1001,'CNY',0,NULL,20,1,1,0,1,10),
                    (4,2,'b2','BUY',230900000,6929400000,16000,'CNY',0,NULL,30,1,1,0,1,0),
                    (5,2,'s2','SELL',230900000,6929400000,16000,'CNY',0,NULL,40,1,1,0,1,0)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 19, true, MIGRATION_18_19).apply {
                query("""SELECT id,remaining_cost,realized_profit,chronology_valid,algorithm_version,
                    holding_quantity_e8,revision,position_state FROM investments ORDER BY id""").use {
                    assertTrue(it.moveToNext())
                    assertEquals("170.104846", it.getString(1)); assertEquals("0", it.getString(2))
                    assertEquals(1, it.getInt(3)); assertEquals(5, it.getInt(4))
                    assertEquals(330900000L, it.getLong(5)); assertEquals(7L, it.getLong(6))
                    assertEquals("HOLDING", it.getString(7))
                    assertTrue(it.moveToNext())
                    assertEquals("0", it.getString(1)); assertEquals("0.000154", it.getString(2))
                    assertEquals(5, it.getInt(4)); assertEquals("CLOSED", it.getString(7))
                    assertTrue(it.moveToNext())
                    assertEquals("0", it.getString(1)); assertEquals("0", it.getString(2))
                    assertEquals(5, it.getInt(4)); assertEquals("PENDING", it.getString(7))
                    assertFalse(it.moveToNext())
                }
                query("SELECT amount_minor FROM investment_trades ORDER BY id").use {
                    val amounts = generateSequence { if (it.moveToNext()) it.getLong(0) else null }.toList()
                    assertEquals(listOf(16000L, 100L, 1001L, 16000L, 16000L), amounts)
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun v19_to_v20_puts_every_account_in_the_default_group_and_keeps_order() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-groups-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 19).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (1,'Third','',1,1,1,2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (2,'First','',1,1,4,0)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (3,'Second','',1,1,1,1)")
                execSQL("INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,currency_locked,created_at_ms) VALUES (2,'CNY',-123,3,1,5,'Cash','',1,1)")
                close()
            }
            helper.runMigrationsAndValidate(name, 20, true, MIGRATION_19_20).apply {
                query("SELECT id,name,display_order,collapsed FROM account_groups").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(AccountGroupEntity.DEFAULT_ID, it.getLong(0)); assertEquals("", it.getString(1))
                    assertEquals(0L, it.getLong(2)); assertEquals(0, it.getInt(3))
                    assertFalse(it.moveToNext())
                }
                query("SELECT id,group_id,revision FROM savings_accounts ORDER BY display_order,id").use {
                    val rows = generateSequence { if (it.moveToNext()) Triple(it.getLong(0), it.getLong(1), it.getLong(2)) else null }.toList()
                    assertEquals(listOf(2L, 3L, 1L), rows.map { row -> row.first })
                    assertTrue(rows.all { row -> row.second == AccountGroupEntity.DEFAULT_ID })
                    assertEquals(4L, rows.first().third)
                }
                query("SELECT balance_minor,revision FROM cash_accounts WHERE id=5").use {
                    assertTrue(it.moveToFirst()); assertEquals(-123L, it.getLong(0)); assertEquals(3L, it.getLong(1))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v20_to_v21_names_each_face_after_its_first_card_and_keeps_cards_unchanged(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-faces-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 20).apply {
                execSQL("INSERT INTO wallet_card_images(id,data,width,height,tint) VALUES ('shared',x'01',1000,631,1)")
                execSQL("INSERT INTO wallet_card_images(id,data,width,height,tint) VALUES ('orphan',x'02',1000,631,2)")
                execSQL("INSERT INTO wallet_cards(id,name,image_key,bound_cash_account_id,display_order,created_at_ms,updated_at_ms,revision,binding_lost,face_style) VALUES (1,'Second','shared',NULL,1,10,50,2,0,NULL)")
                execSQL("INSERT INTO wallet_cards(id,name,image_key,bound_cash_account_id,display_order,created_at_ms,updated_at_ms,revision,binding_lost,face_style) VALUES (2,'First','shared',NULL,0,20,80,1,0,NULL)")
                execSQL("INSERT INTO wallet_cards(id,name,image_key,bound_cash_account_id,display_order,created_at_ms,updated_at_ms,revision,binding_lost,face_style) VALUES (3,'Plain',NULL,NULL,2,30,30,1,0,NULL)")
                close()
            }
            helper.runMigrationsAndValidate(name, 21, true, MIGRATION_20_21).apply {
                query("SELECT id,label,added_at_ms,tint FROM wallet_card_images ORDER BY id").use {
                    assertTrue(it.moveToFirst()); assertEquals("orphan", it.getString(0)); assertEquals("", it.getString(1)); assertEquals(0L, it.getLong(2))
                    assertTrue(it.moveToNext()); assertEquals("shared", it.getString(0)); assertEquals("First", it.getString(1)); assertEquals(50L, it.getLong(2))
                    assertEquals(1L, it.getLong(3)); assertFalse(it.moveToNext())
                }
                query("SELECT id,name,image_key,updated_at_ms,revision FROM wallet_cards ORDER BY id").use {
                    val rows = generateSequence { if (it.moveToNext()) listOf(it.getLong(0), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4)) else null }.toList()
                    assertEquals(listOf(listOf(1L, "Second", "shared", 50L, 2L), listOf(2L, "First", "shared", 80L, 1L), listOf(3L, "Plain", null, 30L, 1L)), rows)
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                val clock = java.time.Clock.fixed(java.time.Instant.parse("2026-10-08T04:00:00Z"), java.time.ZoneOffset.UTC)
                val faces = dev.valnook.data.repository.RoomWallet(db, clock).observeFaces().first()
                assertEquals(listOf("shared", "orphan"), faces.map { it.key })
                assertEquals(listOf("First", "Second"), faces.first().cardNames)
                assertFalse(faces.last().inUse)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    /** A v0.0.16 install (schema 18) must reach the current schema and open normally. */
    @Test fun v18_install_upgrades_through_every_step_and_opens_with_room(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v18-chain-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 18).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (1,'Bank','note',1,1,1,1)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (2,'Broker','',1,1,1,0)")
                execSQL("INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,currency_locked,created_at_ms) VALUES (1,'CNY',4500,1,1,1,'Cash','',1,1)")
                close()
            }
            helper.runMigrationsAndValidate(name, DATABASE_SCHEMA_VERSION, true, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).close()
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).build()
            try {
                db.openHelper.readableDatabase.query("PRAGMA integrity_check").use {
                    assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0))
                }
                val snapshot = dev.valnook.data.repository.RoomOverview(db).snapshot()
                assertEquals(listOf(2L, 1L), snapshot.accounts.map { it.id })
                assertTrue(snapshot.accounts.all { it.groupId == AccountGroupEntity.DEFAULT_ID })
                assertEquals(listOf(AccountGroupEntity.DEFAULT_ID), snapshot.groups.map { it.id })
                assertEquals(4500L, snapshot.cash.single().balance_minor)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    /** Rates under two bases, a multi-currency account and a statistics cache row; valid in schemas 17 to 21. */
    private fun androidx.sqlite.db.SupportSQLiteDatabase.insertFxSample() {
        execSQL("INSERT INTO currencies VALUES ('CNY',2),('USD',2),('HKD',2),('EUR',2)")
        execSQL("""INSERT INTO app_settings(id,base_currency,revision,language,gain_loss_scheme,navigation_order,navigation_visible)
            VALUES (1,'CNY',3,'SYSTEM','GREEN_GAIN','ACCOUNTS,WALLET,INVESTMENTS,STATISTICS,SETTINGS','ACCOUNTS,WALLET,INVESTMENTS,STATISTICS,SETTINGS')""")
        execSQL("INSERT INTO fx_rates VALUES ('USD','CNY','7.12',10),('HKD','CNY','0.915',10),('CNY','USD','0.1404',11),('EUR','USD','1.08',11)")
        execSQL("INSERT INTO statistics_state VALUES (1,5,3,1000,NULL)")
        execSQL("INSERT INTO statistics_cache VALUES ('NET_WORTH',20000,'123.45',1,5,3,2000)")
        execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,revision,display_order) VALUES (1,'Bank','',1,1,1,0)")
        execSQL("""INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,currency_locked,created_at_ms)
            VALUES (1,'USD',1000,1,1,1,'USD cash','',1,1),(1,'CNY',5000,1,1,2,'CNY cash','',1,1)""")
    }

    /** Switch off, notice not dismissed, never synced, empty history; rates and cached statistics untouched. */
    private fun androidx.sqlite.db.SupportSQLiteDatabase.assertFxUpgrade() {
        query("SELECT source_currency,target_currency,rate,updated_at_ms FROM fx_rates ORDER BY target_currency,source_currency").use {
            val rows = generateSequence { if (it.moveToNext()) listOf(it.getString(0), it.getString(1), it.getString(2), it.getLong(3)) else null }.toList()
            assertEquals(listOf(listOf("HKD", "CNY", "0.915", 10L), listOf("USD", "CNY", "7.12", 10L),
                listOf("CNY", "USD", "0.1404", 11L), listOf("EUR", "USD", "1.08", 11L)), rows)
        }
        query("SELECT id,auto_enabled,notice_dismissed,last_success_day,last_success_at_ms,last_attempt_at_ms,last_error,data_date FROM fx_local_state").use {
            assertTrue(it.moveToFirst())
            assertEquals(1L, it.getLong(0)); assertEquals(0L, it.getLong(1)); assertEquals(0L, it.getLong(2))
            (3..7).forEach { column -> assertTrue(it.isNull(column)) }
            assertFalse(it.moveToNext())
        }
        query("SELECT COUNT(*) FROM fx_rate_history").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
        query("SELECT value_decimal,complete,rule_version FROM statistics_cache").use {
            assertTrue(it.moveToFirst()); assertEquals("123.45", it.getString(0)); assertEquals(1L, it.getLong(1)); assertEquals(3L, it.getLong(2))
        }
        query("SELECT base_currency,revision FROM app_settings").use {
            assertTrue(it.moveToFirst()); assertEquals("CNY", it.getString(0)); assertEquals(3L, it.getLong(1))
        }
        query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun v21_to_v22_adds_the_switch_off_and_an_empty_history_without_touching_rates() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-fx-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 21).apply { insertFxSample(); close() }
            helper.runMigrationsAndValidate(name, 22, true, MIGRATION_21_22).apply { assertFxUpgrade(); close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v22_to_v23_keeps_the_connection_and_starts_with_no_saved_list() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-cloud-index-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 22).apply {
                execSQL("""INSERT INTO cloud_backup_state(id,account_reference,account_display,folder_id,connection_generation,automatic_enabled,interval_hours,
                    pause_reason,schedule_generation,attempt_state,cleanup_incomplete,updated_at_ms,provider)
                    VALUES (1,'account','Name','folder',3,1,24,'NONE',2,'IDLE',0,1,'ONEDRIVE')""")
                close()
            }
            helper.runMigrationsAndValidate(name, 23, true, MIGRATION_22_23).apply {
                query("SELECT account_reference,folder_id,provider,automatic_enabled,backups_refreshed_at_utc_ms FROM cloud_backup_state").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("account", it.getString(0)); assertEquals("folder", it.getString(1)); assertEquals("ONEDRIVE", it.getString(2))
                    assertEquals(1L, it.getLong(3)); assertTrue(it.isNull(4))
                }
                query("SELECT COUNT(*) FROM cloud_backup_index").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v23_to_v24_removes_photos_no_account_shows() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-icons-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 23).apply {
                execSQL("INSERT INTO account_icon_images(id,data) VALUES ('shown',X'01'),('orphan',X'02'),('savings',X'03')")
                execSQL("""INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms,icon_type,icon_value)
                    VALUES (1,'Bank','',1,1,'IMAGE','shown'),(2,'Second','',1,1,'IMAGE','shown'),(3,'Savings','',1,1,'SYMBOL','savings')""")
                close()
            }
            helper.runMigrationsAndValidate(name, 24, true, MIGRATION_23_24).apply {
                query("SELECT id FROM account_icon_images").use {
                    assertTrue(it.moveToFirst()); assertEquals("shown", it.getString(0)); assertFalse(it.moveToNext())
                }
                query("SELECT COUNT(*) FROM savings_accounts").use { assertTrue(it.moveToFirst()); assertEquals(3L, it.getLong(0)) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v24_to_v25_adds_bills_with_the_preset_categories_and_keeps_sub_accounts() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-bills-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 24).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Bank','',1,1)")
                execSQL("""INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,
                    currency_locked,created_at_ms,display_order) VALUES (1,'CNY',4500,3,1,7,'Cash','',1,1,2)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 25, true, MIGRATION_24_25).apply {
                query("SELECT balance_minor,revision,display_order,is_favorite,favorite_order FROM cash_accounts WHERE id=7").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(listOf(4500L, 3L, 2L, 0L, 0L), (0..4).map(it::getLong))
                }
                val presets = dev.valnook.domain.model.BillCategoryPresets.all
                query("SELECT COUNT(*) FROM bill_categories").use { assertTrue(it.moveToFirst()); assertEquals(presets.size.toLong(), it.getLong(0)) }
                // Each subcategory sits under its preset parent, and siblings are numbered from 0 in preset order.
                query("""SELECT c.builtin_key,p.builtin_key,c.sort_order FROM bill_categories c
                    LEFT JOIN bill_categories p ON p.id=c.parent_id WHERE c.builtin_key IN ('food','food.lunch','income.pay')""").use {
                    val rows = generateSequence { if (it.moveToNext()) Triple(it.getString(0), it.getString(1), it.getLong(2)) else null }.toSet()
                    assertEquals(setOf(Triple("food", null, 0L), Triple("food.lunch", "food", 1L), Triple("income.pay", null, 0L)), rows)
                }
                query("SELECT COUNT(*) FROM bill_entries").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v25_to_v26_marks_bills_that_lost_their_account_to_a_deletion() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-bill-accounts-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 25).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO operations(operation_id,kind,request_fingerprint,result_kind,result_id,created_at_ms) VALUES ('a','B','x','BILL',1,1),('b','B','y','BILL',2,1),('c','B','z','BILL',3,1)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Bank','',1,1)")
                execSQL("""INSERT INTO cash_accounts(savings_account_id,currency_code,balance_minor,revision,updated_at_ms,id,name,note,
                    currency_locked,created_at_ms) VALUES (1,'CNY',100,1,1,7,'Cash','',1,1)""")
                // A database made at schema 25 by the helper has no presets; one category is enough here.
                execSQL("""INSERT INTO bill_categories(id,kind,parent_id,builtin_key,custom_name,icon_key,color_key,sort_order,hidden,
                    last_cash_account_id,revision,created_at_ms,updated_at_ms) VALUES (5,'EXPENSE',NULL,'food',NULL,'utensils','orange',0,0,NULL,1,1,1)""")
                val food = 5L
                fun bill(id: Long, op: String, type: String, cash: Long?, kind: String?, category: Long?) = execSQL("""INSERT INTO bill_entries(id,operation_id,
                    type,occurred_at_ms,amount_minor,currency_code,discount_minor,cash_account_id,account_currency_code,account_amount_minor,
                    rate,rate_source,transfer_kind,to_cash_account_id,to_currency_code,to_amount_minor,fee_minor,counterparty,category_id,
                    sub_category_id,count_in_stats,reimbursable,reimburse_state,parent_id,batch_id,note,revision,is_deleted,created_at_ms,
                    updated_at_ms) VALUES (?,?,?,1,100,'CNY',0,?,'CNY',100,'1','SAME',?,NULL,NULL,NULL,0,'',?,NULL,1,0,'NONE',NULL,NULL,'',1,0,1,1)""",
                    arrayOf<Any?>(id, op, type, cash, kind, category))
                bill(1, "a", "EXPENSE", null, null, food)
                bill(2, "b", "EXPENSE", 7, null, food)
                bill(3, "c", "TRANSFER", null, "FROM_EXTERNAL", null)
                close()
            }
            helper.runMigrationsAndValidate(name, 26, true, MIGRATION_25_26).apply {
                query("SELECT id,account_deleted FROM bill_entries ORDER BY id").use {
                    val rows = generateSequence { if (it.moveToNext()) it.getLong(0) to it.getLong(1) else null }.toList()
                    assertEquals(listOf(1L to 1L, 2L to 0L, 3L to 0L), rows)
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v26_to_v27_adds_empty_picture_tables_and_keeps_bills() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-bill-images-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 26).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO operations(operation_id,kind,request_fingerprint,result_kind,result_id,created_at_ms) VALUES ('a','B','x','BILL',1,1)")
                execSQL("""INSERT INTO bill_categories(id,kind,parent_id,builtin_key,custom_name,icon_key,color_key,sort_order,hidden,
                    last_cash_account_id,revision,created_at_ms,updated_at_ms) VALUES (5,'EXPENSE',NULL,'food',NULL,'utensils','orange',0,0,NULL,1,1,1)""")
                execSQL("""INSERT INTO bill_entries(id,operation_id,type,occurred_at_ms,amount_minor,currency_code,discount_minor,
                    cash_account_id,account_currency_code,account_amount_minor,rate,rate_source,transfer_kind,to_cash_account_id,
                    to_currency_code,to_amount_minor,fee_minor,counterparty,category_id,sub_category_id,count_in_stats,reimbursable,
                    reimburse_state,parent_id,batch_id,note,revision,is_deleted,created_at_ms,updated_at_ms,account_deleted)
                    VALUES (1,'a','EXPENSE',1,100,'CNY',0,NULL,'CNY',100,'1','SAME',NULL,NULL,NULL,NULL,0,'',5,NULL,1,0,'NONE',NULL,NULL,
                    'Synthetic',1,0,1,1,0)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 27, true, MIGRATION_26_27).apply {
                query("SELECT COUNT(*) FROM bill_attachments").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                query("SELECT COUNT(*) FROM bill_image_files").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                query("SELECT note FROM bill_entries WHERE id=1").use { assertTrue(it.moveToFirst()); assertEquals("Synthetic", it.getString(0)) }
                // A picture can now sit on the bill.
                execSQL("""INSERT INTO bill_attachments(bill_id,image_key,byte_size,width,height,sort_order,created_at_ms)
                    VALUES (1,'${"a".repeat(64)}',100,10,10,0,1)""")
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v27_to_v28_adds_ai_settings_with_no_row_so_the_defaults_apply(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-ai-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 27).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                close()
            }
            helper.runMigrationsAndValidate(name, 28, true, MIGRATION_27_28).apply {
                query("SELECT COUNT(*) FROM ai_settings").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                // A row written with only its id takes the defaults the design gives.
                execSQL("INSERT INTO ai_settings(id) VALUES (1)")
                query("SELECT bill_chat,share_text,share_image,query_enabled,enabled,default_time_minutes,base_url FROM ai_settings").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(listOf(1L, 1L, 0L, 0L, 0L, 720L), (0..5).map(it::getLong))
                    assertEquals("", it.getString(6))
                }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                db.ai().clear()
                assertNull(db.ai().settings())
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v28_to_v29_keeps_ai_settings_and_keeps_pictures_by_default(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-ai-keep-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 28).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO ai_settings(id,model,send_habits,my_rules) VALUES (1,'synthetic-model',1,'Synthetic rule.')")
                close()
            }
            helper.runMigrationsAndValidate(name, 29, true, MIGRATION_28_29).apply {
                // The row keeps what it had; the new switch is on, as cards always started before.
                query("SELECT model,send_habits,my_rules,default_keep_images FROM ai_settings").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("synthetic-model", it.getString(0))
                    assertEquals(1L, it.getLong(1))
                    assertEquals("Synthetic rule.", it.getString(2))
                    assertEquals(1L, it.getLong(3))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v29_to_v30_keeps_credit_cards_with_statement_day_spending_on_that_statement(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-credit-cycle-${UUID.randomUUID()}.db"
        try {
            // A synthetic card as schema 29 stores it.
            helper.createDatabase(name, 29).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Synthetic bank','',1,1)")
                execSQL("""INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms,name,note,
                    currency_locked,created_at_ms) VALUES (5,1,'CNY',-12000,1,0,'Synthetic card','',1,0)""")
                execSQL("""INSERT INTO credit_account_profiles(account_id,credit_limit_minor,statement_day,due_rule_type,
                    due_rule_value,limit_source_account_id) VALUES (5,500000,12,'AFTER_STATEMENT_DAYS',20,NULL)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 30, true, MIGRATION_29_30).apply {
                query("SELECT statement_day,due_rule_value,statement_day_included FROM credit_account_profiles WHERE account_id=5").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(listOf(12L, 20L, 1L), (0..2).map(it::getLong))
                }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                val card = dev.valnook.data.repository.RoomCash(db.cash()).observeCashAccount(5).first()
                assertEquals(true, card?.creditProfile?.statementDayIncluded)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v30_to_v31_records_every_known_cloud_picture_as_in_the_plain_folder(): Unit = runBlocking {
        val name = "migration-picture-pool-${UUID.randomUUID()}.db"
        val key = "d".repeat(64)
        try {
            helper.createDatabase(name, 30).apply {
                execSQL("""INSERT INTO bill_image_files(image_key,local_saved_at_ms,cloud_size,cloud_quick_xor,cloud_seen_at_ms,
                    cloud_delete_requested_at_ms) VALUES ('$key',10,2048,'synthetic-hash',20,NULL)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 31, true, MIGRATION_30_31).apply {
                query("SELECT local_saved_at_ms,cloud_size,cloud_quick_xor,cloud_seen_at_ms,cloud_pool FROM bill_image_files").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(listOf(10L, 2048L), listOf(it.getLong(0), it.getLong(1)))
                    assertEquals("synthetic-hash", it.getString(2))
                    assertEquals(20L, it.getLong(3))
                    assertTrue(it.isNull(4))
                }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                assertNull(db.bills().imageFile(key)!!.cloud_pool)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v31_to_v32_keeps_the_fixed_default_time_and_cards_without_a_limit_ratio(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-time-ratio-${UUID.randomUUID()}.db"
        try {
            // Synthetic AI settings and a root card with a card sharing its limit, as schema 31 stores them.
            helper.createDatabase(name, 31).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO ai_settings(id,model,default_time_minutes) VALUES (1,'synthetic-model',540)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Synthetic bank','',1,1)")
                execSQL("""INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms,name,note,
                    currency_locked,created_at_ms) VALUES (5,1,'CNY',-12000,1,0,'Synthetic root','',1,0),(6,1,'CNY',0,1,0,'Synthetic shared','',1,0)""")
                execSQL("""INSERT INTO credit_account_profiles(account_id,credit_limit_minor,statement_day,due_rule_type,
                    due_rule_value,limit_source_account_id,statement_day_included) VALUES (5,500000,12,'AFTER_STATEMENT_DAYS',20,NULL,0),
                    (6,NULL,12,'AFTER_STATEMENT_DAYS',20,5,1)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 32, true, MIGRATION_31_32).apply {
                query("SELECT model,default_time_minutes,default_time_now FROM ai_settings").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("synthetic-model", it.getString(0))
                    assertEquals(listOf(540L, 0L), listOf(it.getLong(1), it.getLong(2)))
                }
                query("""SELECT account_id,credit_limit_minor,limit_source_account_id,statement_day_included,limit_ratio_e8
                    FROM credit_account_profiles ORDER BY account_id""").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(listOf(5L, 500000L, 0L), listOf(it.getLong(0), it.getLong(1), it.getLong(3)))
                    assertTrue(it.isNull(2)); assertTrue(it.isNull(4))
                    assertTrue(it.moveToNext())
                    assertEquals(listOf(6L, 5L, 1L), listOf(it.getLong(0), it.getLong(2), it.getLong(3)))
                    assertTrue(it.isNull(1)); assertTrue(it.isNull(4))
                    assertFalse(it.moveToNext())
                }
                // A row written with only its id takes the fixed time.
                execSQL("DELETE FROM ai_settings")
                execSQL("INSERT INTO ai_settings(id) VALUES (1)")
                query("SELECT default_time_minutes,default_time_now FROM ai_settings").use {
                    assertTrue(it.moveToFirst()); assertEquals(listOf(720L, 0L), listOf(it.getLong(0), it.getLong(1)))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                assertFalse(dev.valnook.data.ai.RoomAiService(db, dev.valnook.data.ai.MemoryAiKeyStore(),
                    dev.valnook.data.ai.MemoryAiCheckStore(), java.time.Clock.systemUTC(), { true }).observeSettings().first().defaultTimeNow)
                val cards = dev.valnook.data.repository.RoomOverview(db).snapshot().cash.associateBy { it.id }
                assertEquals(listOf(null, null), listOf(cards.getValue(5).creditProfile?.limitRatioE8, cards.getValue(6).creditProfile?.limitRatioE8))
                assertEquals(5L, cards.getValue(6).creditProfile?.limitSourceAccountId)
                assertEquals(false, cards.getValue(5).creditProfile?.statementDayIncluded)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v32_to_v33_adds_offshore_yuan_and_leaves_yuan_accounts_as_they_were(): Unit = runBlocking {
        val name = "migration-cnh-${UUID.randomUUID()}.db"
        val before = dev.valnook.domain.model.Currency.supported.filter { it.code != "CNH" }
        try {
            // The whole catalog a schema 32 install holds, and a synthetic yuan sub-account.
            helper.createDatabase(name, 32).apply {
                before.forEach { execSQL("INSERT INTO currencies VALUES (?,?)", arrayOf<Any>(it.code, it.fraction_digits)) }
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Synthetic bank','',1,1)")
                execSQL("""INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms,name,note,
                    currency_locked,created_at_ms) VALUES (5,1,'CNY',123456,1,0,'Synthetic yuan','',1,0)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 33, true, MIGRATION_32_33).apply {
                query("SELECT code,fraction_digits FROM currencies WHERE code IN ('CNY','CNH') ORDER BY code").use {
                    assertTrue(it.moveToFirst()); assertEquals("CNH", it.getString(0)); assertEquals(2, it.getInt(1))
                    assertTrue(it.moveToNext()); assertEquals("CNY", it.getString(0)); assertEquals(2, it.getInt(1))
                    assertFalse(it.moveToNext())
                }
                query("SELECT currency_code,balance_minor FROM cash_accounts").use {
                    assertTrue(it.moveToFirst()); assertEquals("CNY", it.getString(0)); assertEquals(123456L, it.getLong(1))
                    assertFalse(it.moveToNext())
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                // A migrated install offers the same currencies as a new one.
                val codes = db.openHelper.readableDatabase.query("SELECT code FROM currencies").use { cursor ->
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                assertEquals(dev.valnook.domain.model.Currency.supported.map { it.code }.toSet(), codes)
                assertEquals(CurrencyEntity("CNH", 2), db.accounts().currency("CNH"))
                assertEquals("CNY", dev.valnook.data.repository.RoomOverview(db).snapshot().cash.single().currency.code)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v33_to_v34_marks_stored_prices_manual_and_adds_empty_quote_tables(): Unit = runBlocking {
        val name = "migration-quotes-${UUID.randomUUID()}.db"
        try {
            // One synthetic instrument with two prices typed before sources were recorded.
            helper.createDatabase(name, 33).apply {
                execSQL("INSERT INTO currencies VALUES ('USD',2)")
                execSQL("INSERT INTO asset_types(id,name,normalized_name,created_at_ms,updated_at_ms) VALUES (1,'ETF','etf',1,1)")
                execSQL("""INSERT INTO instruments(id,asset_type_id,name,symbol,currency_code,current_price_e5,currency_locked,revision,
                    symbol_locked,price_updated_at_ms,created_at_ms,updated_at_ms) VALUES (7,1,'Synthetic index fund','SPY','USD',
                    64843000,0,1,0,2,1,2)""")
                execSQL("""INSERT INTO instrument_price_history(id,instrument_id,price_e5,currency_code,effective_at_ms,created_at_ms,
                    updated_at_ms,revision,is_deleted) VALUES (1,7,60000000,'USD',1,1,1,1,0),(2,7,64843000,'USD',2,2,2,1,0)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 34, true, MIGRATION_33_34).apply {
                query("SELECT id,price_e5,source FROM instrument_price_history ORDER BY id").use {
                    assertTrue(it.moveToFirst()); assertEquals(60000000L, it.getLong(1)); assertEquals("MANUAL", it.getString(2))
                    assertTrue(it.moveToNext()); assertEquals(64843000L, it.getLong(1)); assertEquals("MANUAL", it.getString(2))
                    assertFalse(it.moveToNext())
                }
                listOf("instrument_quote_links", "quote_local_state", "instrument_quote_state", "quote_gaps").forEach { table ->
                    query("SELECT COUNT(*) FROM $table").use { assertTrue(it.moveToFirst()); assertEquals(table, 0, it.getInt(0)) }
                }
                // A price written without a source, as older code still does, reads as MANUAL.
                execSQL("""INSERT INTO instrument_price_history(instrument_id,price_e5,currency_code,effective_at_ms,created_at_ms,
                    updated_at_ms,revision,is_deleted) VALUES (7,65000000,'USD',3,3,3,1,0)""")
                query("SELECT source FROM instrument_price_history WHERE effective_at_ms=3").use {
                    assertTrue(it.moveToFirst()); assertEquals("MANUAL", it.getString(0))
                }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
            // Opened by Room as the app does: the entity sees the migrated rows.
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                assertEquals(listOf("MANUAL", "MANUAL", "MANUAL"),
                    db.statistics().pricesNewestFirst(7).first().map { it.source })
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v34_to_v35_gives_closes_their_trading_day_and_keeps_one_a_day(): Unit = runBlocking {
        val name = "migration-close-days-${UUID.randomUUID()}.db"
        fun ms(text: String) = java.time.Instant.parse(text).toEpochMilli()
        fun day(text: String) = java.time.LocalDate.parse(text).toEpochDay()
        try {
            helper.createDatabase(name, 34).apply {
                execSQL("INSERT INTO currencies VALUES ('USD',2)")
                execSQL("INSERT INTO asset_types(id,name,normalized_name,created_at_ms,updated_at_ms) VALUES (1,'ETF','etf',1,1)")
                listOf(7 to "SPY", 8 to "VOO").forEach { (id, symbol) ->
                    execSQL("""INSERT INTO instruments(id,asset_type_id,name,symbol,currency_code,current_price_e5,currency_locked,revision,
                        symbol_locked,price_updated_at_ms,created_at_ms,updated_at_ms) VALUES ($id,1,'Synthetic fund $id','$symbol','USD',
                        64843000,0,1,0,2,1,2)""")
                }
                execSQL("INSERT INTO instrument_quote_links(instrument_id,eodhd_symbol,finnhub_symbol,auto_update,revision,updated_at_ms) VALUES (7,'SPY.US','SPY',1,1,1)")
                execSQL("INSERT INTO quote_local_state(id,auto_enabled,notice_dismissed,eodhd_key_verified,finnhub_key_verified) VALUES (1,1,1,0,1)")
                listOf(
                    // 2026-12-08 as stored in Shanghai, then again after a flight to New York.
                    listOf(1, 7, 101, ms("2026-12-07T16:00:00Z"), "FINNHUB"),
                    listOf(2, 7, 102, ms("2026-12-08T05:00:00Z"), "EODHD"),
                    // The same day of another instrument, and the furthest zones either way.
                    listOf(3, 8, 103, ms("2026-12-08T10:00:00Z"), "EODHD"),
                    listOf(4, 8, 104, ms("2026-12-08T11:00:00Z"), "EODHD"),
                    // Before 1970, east and west.
                    listOf(5, 7, 105, ms("1969-12-30T16:00:00Z"), "EODHD"),
                    listOf(6, 7, 106, ms("1969-12-30T05:00:00Z"), "EODHD"),
                    // A price typed on a day that has a close stays a price of its own.
                    listOf(7, 7, 107, ms("2026-12-08T06:00:00Z"), "MANUAL"),
                ).forEach { (id, instrument, price, time, source) ->
                    execSQL("""INSERT INTO instrument_price_history(id,instrument_id,price_e5,currency_code,effective_at_ms,created_at_ms,
                        updated_at_ms,revision,is_deleted,source) VALUES ($id,$instrument,$price,'USD',$time,1,1,1,0,'$source')""")
                }
                close()
            }
            helper.runMigrationsAndValidate(name, 35, true, MIGRATION_34_35).apply {
                val days = query("SELECT id,close_day FROM instrument_price_history ORDER BY id").use { cursor ->
                    buildMap { while (cursor.moveToNext()) put(cursor.getInt(0), if (cursor.isNull(1)) null else cursor.getLong(1)) } }
                assertEquals(mapOf(2 to day("2026-12-08"), 3 to day("2026-12-08"), 4 to day("2026-12-09"),
                    5 to day("1969-12-31"), 6 to day("1969-12-30"), 7 to null), days)
                query("SELECT eodhd_currency FROM instrument_quote_links").use { assertTrue(it.moveToFirst()); assertTrue(it.isNull(0)) }
                query("SELECT closes_zone,finnhub_key_verified FROM quote_local_state").use {
                    assertTrue(it.moveToFirst()); assertTrue(it.isNull(0)); assertEquals(1, it.getInt(1)) }
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addMigrations(MIGRATION_35_36, MIGRATION_36_37).build()
            try {
                // Started for the first time after the update: every close is dated where the device is now.
                dev.valnook.data.quote.CloseDates.align(db, java.time.ZoneId.of("Asia/Shanghai"), ms("2026-12-10T00:00:00Z"))
                val times = db.openHelper.readableDatabase.query("SELECT effective_at_ms FROM instrument_price_history ORDER BY id")
                    .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
                assertEquals(listOf("2026-12-07T16:00:00Z", "2026-12-07T16:00:00Z", "2026-12-08T16:00:00Z",
                    "1969-12-30T16:00:00Z", "1969-12-29T16:00:00Z", "2026-12-08T06:00:00Z").map(::ms), times)
            } finally { db.close() }
        } finally { ApplicationProvider.getApplicationContext<android.content.Context>().deleteDatabase(name) }
    }

    @Test fun v35_to_v36_adds_empty_bill_tags_and_keeps_bills_and_ai_settings(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-bill-tags-${UUID.randomUUID()}.db"
        try {
            // A synthetic bill and AI settings as schema 35 stores them.
            helper.createDatabase(name, 35).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO operations(operation_id,kind,request_fingerprint,result_kind,result_id,created_at_ms) VALUES ('a','B','x','BILL',1,1)")
                execSQL("""INSERT INTO bill_entries(id,operation_id,type,occurred_at_ms,amount_minor,currency_code,discount_minor,
                    cash_account_id,account_currency_code,account_amount_minor,rate,rate_source,transfer_kind,to_cash_account_id,
                    to_currency_code,to_amount_minor,fee_minor,counterparty,category_id,sub_category_id,count_in_stats,reimbursable,
                    reimburse_state,parent_id,batch_id,note,revision,is_deleted,created_at_ms,updated_at_ms,account_deleted)
                    VALUES (1,'a','EXPENSE',1,100,'CNY',0,NULL,'CNY',100,'1','SAME',NULL,NULL,NULL,NULL,0,'',NULL,NULL,1,0,'NONE',NULL,NULL,
                    'Synthetic',3,0,1,1,0)""")
                execSQL("INSERT INTO ai_settings(id,model,send_habits) VALUES (1,'synthetic-model',1)")
                close()
            }
            helper.runMigrationsAndValidate(name, 36, true, MIGRATION_35_36).apply {
                query("SELECT note,revision FROM bill_entries WHERE id=1").use {
                    assertTrue(it.moveToFirst()); assertEquals("Synthetic", it.getString(0)); assertEquals(3L, it.getLong(1)) }
                query("SELECT model,send_habits,auto_tag FROM ai_settings").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("synthetic-model", it.getString(0))
                    assertEquals(listOf(1L, 0L), listOf(it.getLong(1), it.getLong(2)))
                }
                query("SELECT (SELECT COUNT(*) FROM bill_tags)+(SELECT COUNT(*) FROM bill_tag_links)").use {
                    assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
                // A tag can now sit on the bill, and names that differ only in case clash once normalized.
                execSQL("""INSERT INTO bill_tags(id,name,normalized_name,color_key,sort_order,hidden,revision,created_at_ms,updated_at_ms)
                    VALUES (1,'Trip','trip','blue',0,0,1,1,1)""")
                execSQL("INSERT INTO bill_tag_links(bill_id,tag_id) VALUES (1,1)")
                assertTrue(runCatching { execSQL("""INSERT INTO bill_tags(name,normalized_name,color_key,sort_order,hidden,revision,
                    created_at_ms,updated_at_ms) VALUES ('TRIP','trip','red',1,0,1,1,1)""") }.isFailure)
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    /** v0.0.15 (schema 17) and v0.0.16 (schema 18) installs reach the current schema with their manual rates unchanged. */
    @Test fun released_installs_reach_the_current_schema_with_manual_rates_unchanged(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val chains = mapOf(
            17 to arrayOf(MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40),
            18 to arrayOf(MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40))
        chains.forEach { (version, migrations) ->
            val name = "migration-fx-v$version-${UUID.randomUUID()}.db"
            try {
                helper.createDatabase(name, version).apply { insertFxSample(); close() }
                helper.runMigrationsAndValidate(name, DATABASE_SCHEMA_VERSION, true, *migrations).apply { assertFxUpgrade(); close() }
                val db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).build()
                try {
                    assertEquals(FxLocalStateEntity(), db.fx().localState())
                    assertTrue(db.fx().history("CNY").isEmpty())
                    assertEquals(4, db.overview().rates().size)
                    assertEquals(listOf(1000L, 5000L), dev.valnook.data.repository.RoomOverview(db).snapshot().cash.map { it.balance_minor }.sorted())
                } finally { db.close() }
            } finally { context.deleteDatabase(name) }
        }
    }

    @Test fun v36_to_v37_adds_empty_ledger_time_zone_column(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-ledger-zone-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 36).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO app_settings(id,base_currency,revision,language,gain_loss_scheme," +
                    "navigation_order,navigation_visible) VALUES (1,'CNY',2,'ZH_HANS','GREEN_GAIN'," +
                    "'BILLS,ACCOUNTS,SETTINGS','BILLS,ACCOUNTS,SETTINGS')")
                close()
            }
            helper.runMigrationsAndValidate(name, 37, true, MIGRATION_36_37).apply {
                query("SELECT base_currency,revision,ledger_time_zone FROM app_settings WHERE id=1").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("CNY", it.getString(0))
                    assertEquals(2L, it.getLong(1))
                    assertEquals("", it.getString(2))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v37_to_v38_adds_recurring_bills_and_bill_source_columns(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-recurring-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 37).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO operations VALUES ('op-bill-1','BILL_SAVE','fp',NULL,NULL,1)")
                execSQL("""INSERT INTO bill_entries(id,operation_id,type,occurred_at_ms,amount_minor,currency_code,
                    discount_minor,cash_account_id,account_currency_code,account_amount_minor,rate,rate_source,
                    transfer_kind,to_cash_account_id,to_currency_code,to_amount_minor,fee_minor,counterparty,
                    category_id,sub_category_id,count_in_stats,reimbursable,reimburse_state,parent_id,batch_id,note,
                    revision,is_deleted,created_at_ms,updated_at_ms,account_deleted)
                    VALUES (1,'op-bill-1','EXPENSE',1000,500,'CNY',0,NULL,'CNY',500,'1','SAME',NULL,NULL,NULL,NULL,
                    0,'',NULL,NULL,1,0,'NONE',NULL,NULL,'Existing',1,0,1,1,0)""")
                close()
            }
            helper.runMigrationsAndValidate(name, 38, true, MIGRATION_37_38).apply {
                execSQL("PRAGMA foreign_keys=ON")
                query("SELECT recurring_id, recurring_index FROM bill_entries WHERE id=1").use {
                    assertTrue(it.moveToFirst())
                    assertTrue(it.isNull(0))
                    assertTrue(it.isNull(1))
                }
                execSQL("""INSERT INTO recurring_bills(id,uid,name,type,amount_minor,currency_code,cash_account_id,
                    to_cash_account_id,transfer_kind,counterparty,category_id,sub_category_id,note,count_in_stats,
                    reimbursable,repeat_unit,repeat_every,anchor_epoch_day,month_end,time_minutes,end_epoch_day,
                    end_count,next_index,next_due_epoch_day,state,pause_reason,last_error,revision,created_at_ms,
                    updated_at_ms) VALUES (10,'uid-1','Sub','EXPENSE',500,'CNY',NULL,NULL,NULL,'',NULL,NULL,'',1,0,
                    'MONTH',1,20000,0,0,NULL,NULL,1,20031,'ACTIVE',NULL,NULL,1,1,1)""")
                execSQL("UPDATE bill_entries SET recurring_id=10, recurring_index=0 WHERE id=1")
                assertTrue(runCatching { execSQL("DELETE FROM recurring_bills WHERE id=10") }.isFailure)
                query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v38_to_v39_adds_nullable_temp_limit_columns(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-temp-limit-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 38).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Bank','',1,1)")
                execSQL("INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms) VALUES (1,1,'CNY',0,1,1)")
                execSQL("INSERT INTO credit_account_profiles(account_id,credit_limit_minor,statement_day,due_rule_type,due_rule_value,limit_source_account_id) VALUES (1,500000,12,'AFTER_STATEMENT_DAYS',20,NULL)")
                close()
            }
            helper.runMigrationsAndValidate(name, 39, true, MIGRATION_38_39).apply {
                query("SELECT credit_limit_minor, temp_limit_delta_minor, temp_limit_end_epoch_day FROM credit_account_profiles WHERE account_id=1").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(500000L, it.getLong(0))
                    assertTrue(it.isNull(1))
                    assertTrue(it.isNull(2))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v39_to_v40_adds_nullable_wallet_bound_account_id(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-wallet-parent-${UUID.randomUUID()}.db"
        try {
            helper.createDatabase(name, 39).apply {
                execSQL("INSERT INTO currencies VALUES ('CNY',2)")
                execSQL("INSERT INTO savings_accounts(id,name,note,created_at_ms,updated_at_ms) VALUES (1,'Bank','',1,1)")
                execSQL("INSERT INTO cash_accounts(id,savings_account_id,currency_code,balance_minor,revision,updated_at_ms) VALUES (1,1,'CNY',0,1,1)")
                execSQL("INSERT INTO wallet_cards(id,name,image_key,bound_cash_account_id,display_order,created_at_ms,updated_at_ms,revision,binding_lost) VALUES (1,'Card',NULL,1,0,1,1,1,0)")
                close()
            }
            helper.runMigrationsAndValidate(name, 40, true, MIGRATION_39_40).apply {
                query("SELECT bound_cash_account_id, bound_account_id, binding_lost FROM wallet_cards WHERE id=1").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1L, it.getLong(0))
                    assertTrue(it.isNull(1))
                    assertEquals(0, it.getInt(2))
                }
                close()
            }
        } finally { context.deleteDatabase(name) }
    }
}
