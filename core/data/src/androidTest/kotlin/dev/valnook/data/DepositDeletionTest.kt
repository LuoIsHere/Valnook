package dev.valnook.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.CloseTermDeposit
import dev.valnook.domain.repository.DeleteTermDeposit
import dev.valnook.domain.repository.EditTermDeposit
import dev.valnook.domain.repository.OpenTermDeposit
import dev.valnook.domain.repository.SetCashBalance
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Deleting a deposit, open or settled, takes back the cash its opening and settling moved, once and atomically. */
@RunWith(AndroidJUnit4::class)
class DepositDeletionTest {
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val clock = Clock.fixed(Instant.parse("2026-09-30T12:00:00Z"), ZoneOffset.UTC)
    private fun id() = UUID.randomUUID().toString()
    private fun day(text: String) = LocalDate.parse(text).toEpochDay()

    @Before fun prepare() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        commands = RoomFinancialCommands(db, clock)
    }

    @After fun close() { db.close() }

    private suspend fun account(): Long {
        val account = commands.testAccount("Synthetic bank", "synthetic")
        commands.execute(SetCashBalance(id(), account, "CNY", 2_000_000, null))
        return account
    }
    private suspend fun balance(account: Long) = db.cash().cash_one(account, "CNY")!!.balance_minor
    private suspend fun open(account: Long, linked: Boolean = true) = commands.execute(OpenTermDeposit(id(), account, "CNY",
        1_000_000, R.parse_e8("3"), day("2026-01-01"), day("2026-04-01"), linked)).id
    private fun query(sql: String, vararg args: Any): List<List<String?>> =
        db.openHelper.readableDatabase.query(sql, args).use { cursor ->
            buildList { while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) }) }
        }
    private fun count(table: String) = query("SELECT COUNT(*) FROM $table").single().single()!!.toLong()
    private suspend fun expect(code: ErrorCode, block: suspend () -> Unit) {
        try { block(); fail("expected $code") } catch (error: DomainException) { assertEquals(code, error.code) }
    }

    /** Live entries add up to the balance, and so do the balance's own movements. */
    private suspend fun reconcile(account: Long) {
        val cash = db.cash().cash_one(account, "CNY")!!
        assertEquals(cash.balance_minor, query("SELECT COALESCE(SUM(delta_minor),0) FROM cash_entries WHERE cash_account_id=? AND is_deleted=0",
            cash.id).single().single()!!.toLong())
        assertEquals(cash.balance_minor, query("SELECT COALESCE(SUM(delta_minor),0) FROM cash_movements WHERE cash_account_id=?",
            cash.id).single().single()!!.toLong())
    }

    /** The statistics baseline lies before the deposit, so the day invalidated is the deposit's own. */
    private fun statisticsFrom(start: String) {
        db.openHelper.writableDatabase.execSQL("UPDATE statistics_state SET baseline_at_ms=?,earliest_invalidated_epoch_day=NULL WHERE id=1",
            arrayOf(LocalDate.parse(start).atStartOfDay(clock.zone).toInstant().toEpochMilli()))
    }

    @Test fun deleting_an_open_deposit_returns_its_principal_and_records_the_deletion() = runBlocking {
        val account = account()
        val deposit = open(account)
        assertEquals(1_000_000L, balance(account))
        val entry = db.cash().source_entry("TERM_OPEN", deposit)!!
        statisticsFrom("2025-01-01")
        val request = DeleteTermDeposit(id(), deposit, 1)

        assertEquals(OperationResult("TERM_DEPOSIT", deposit), commands.execute(request))

        assertNull(db.deposits().deposit(deposit))
        assertEquals(2_000_000L, balance(account))
        // The entry stays as removed and no longer points at the deposit.
        val removed = db.cash().cash_entry(entry.id)!!
        assertTrue(removed.is_deleted)
        assertNull(removed.source_id)
        assertNull(db.cash().source_entry("TERM_OPEN", deposit))
        reconcile(account)
        assertEquals(day("2026-01-01"), db.statistics().state()!!.earliest_invalidated_epoch_day)
        val event = query("SELECT event_id,action,entity_kind,entity_id,before_json,cash_effects_json FROM audit_events WHERE operation_id=?",
            request.operation_id).single()
        assertEquals(listOf("DELETE", "TERM_DEPOSIT", deposit.toString()), event.subList(1, 4))
        assertEquals("1000000", JSONObject(event[4]!!).getString("principal_minor"))
        val effect = JSONArray(event[5]!!).getJSONObject(0)
        assertEquals("TERM_DELETE", effect.getString("reason"))
        assertEquals("1000000", effect.getString("delta_minor"))
        assertEquals(listOf(listOf(account.toString())), query("SELECT account_id FROM audit_event_accounts WHERE event_id=?", event[0]!!))
    }

    @Test fun deleting_a_settled_deposit_takes_back_its_payout_and_returns_its_principal() = runBlocking {
        val account = account()
        val deposit = open(account)
        commands.execute(CloseTermDeposit(id(), deposit, true))
        val settled = db.deposits().deposit(deposit)!!
        val interest = settled.expected_interest_minor
        assertTrue(interest > 0)
        assertEquals(2_000_000L + interest, balance(account))
        val opened = db.cash().source_entry("TERM_OPEN", deposit)!!
        val paid = db.cash().source_entry("TERM_CLOSE", deposit)!!
        val request = DeleteTermDeposit(id(), deposit, settled.revision)

        commands.execute(request)

        assertNull(db.deposits().deposit(deposit))
        // The principal comes back and the principal plus interest goes out: only the interest is taken back.
        assertEquals(2_000_000L, balance(account))
        assertEquals(listOf(listOf("TERM_DELETE", (-interest).toString())),
            query("SELECT reason,delta_minor FROM cash_movements WHERE operation_id=?", request.operation_id))
        listOf(opened, paid).forEach { entry ->
            val removed = db.cash().cash_entry(entry.id)!!
            assertTrue(removed.is_deleted)
            assertNull(removed.source_id)
        }
        reconcile(account)
    }

    @Test fun deleting_an_unlinked_deposit_moves_no_cash_and_stays_in_the_account_history() = runBlocking {
        val account = account()
        val deposit = open(account, linked = false)
        val request = DeleteTermDeposit(id(), deposit, 1)

        commands.execute(request)

        assertNull(db.deposits().deposit(deposit))
        assertEquals(2_000_000L, balance(account))
        assertEquals(0L, query("SELECT COUNT(*) FROM cash_movements WHERE operation_id=?", request.operation_id).single().single()!!.toLong())
        // The deposit row is gone, so its account comes from the record kept before the deletion.
        assertEquals(listOf(listOf(account.toString())), query("""SELECT a.account_id FROM audit_event_accounts a
            JOIN audit_events e ON e.event_id=a.event_id WHERE e.operation_id=?""", request.operation_id))
        reconcile(account)
    }

    @Test fun a_repeated_operation_id_returns_the_first_result_and_moves_cash_once() = runBlocking {
        val account = account()
        val deposit = open(account)
        val request = DeleteTermDeposit(id(), deposit, 1)

        val first = commands.execute(request)
        val again = commands.execute(request)

        assertEquals(first, again)
        assertEquals(2_000_000L, balance(account))
        assertEquals(1L, query("SELECT COUNT(*) FROM cash_movements WHERE operation_id=?", request.operation_id).single().single()!!.toLong())
        assertEquals(1L, query("SELECT COUNT(*) FROM audit_events WHERE operation_id=?", request.operation_id).single().single()!!.toLong())
        // The same id with another request is a conflict, not a second deletion.
        expect(ErrorCode.OPERATION_CONFLICT) { commands.execute(request.copy(expected_revision = 2)) }
        reconcile(account)
    }

    @Test fun a_stale_revision_is_refused_and_changes_nothing() = runBlocking {
        val account = account()
        val deposit = open(account)
        commands.execute(EditTermDeposit(id(), deposit, 1, 800_000, R.parse_e8("3"), day("2026-01-01"), day("2026-04-01"),
            true, null))
        val operations = count("operations")
        val events = count("audit_events")

        expect(ErrorCode.STALE_RECORD) { commands.execute(DeleteTermDeposit(id(), deposit, 1)) }

        assertNotNull(db.deposits().deposit(deposit))
        assertEquals(1_200_000L, balance(account))
        assertEquals(operations, count("operations"))
        assertEquals(events, count("audit_events"))
        assertTrue(!db.cash().source_entry("TERM_OPEN", deposit)!!.is_deleted)
        expect(ErrorCode.NOT_FOUND) { commands.execute(DeleteTermDeposit(id(), deposit + 100, 1)) }
        reconcile(account)
    }

    @Test fun an_id_given_again_after_a_restore_opens_a_new_linked_deposit() = runBlocking {
        val account = account()
        val deposit = open(account)
        commands.execute(DeleteTermDeposit(id(), deposit, 1))
        // A restore leaves the sequence at the highest id kept, so a deleted last deposit's id comes round again.
        db.openHelper.writableDatabase.execSQL("UPDATE sqlite_sequence SET seq=? WHERE name='term_deposits'", arrayOf(deposit - 1))

        val reused = open(account)

        assertEquals(deposit, reused)
        assertTrue(!db.cash().source_entry("TERM_OPEN", reused)!!.is_deleted)
        assertEquals(1_000_000L, balance(account))
        reconcile(account)
    }
}
