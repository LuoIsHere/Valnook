package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.FxRateHistoryEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.recurring.RecurringBillRunner
import dev.valnook.data.repository.RoomBills
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.repository.RoomRecurringBills
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.RecurringBillDraft
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.CommandSource
import dev.valnook.domain.repository.DeleteBalanceAccount
import dev.valnook.domain.repository.DeleteBill
import dev.valnook.domain.repository.DeleteBillCategory
import dev.valnook.domain.repository.DeleteBillTag
import dev.valnook.domain.repository.DeleteRecurringBill
import dev.valnook.domain.repository.DeletionConfirmation
import dev.valnook.domain.repository.MergeBillTag
import dev.valnook.domain.repository.RecurringStateAction
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import dev.valnook.domain.repository.SaveBillCategory
import dev.valnook.domain.repository.SaveBillTag
import dev.valnook.domain.repository.SaveRecurringBill
import dev.valnook.domain.repository.SetRecurringBillState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecurringBillDataTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val todayDate = LocalDate.of(2026, 12, 20)
    private val today = todayDate.toEpochDay()
    private val clock = Clock.fixed(todayDate.atTime(10, 0).atZone(zone).toInstant(), zone)
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val name = "recurring-test-${UUID.randomUUID()}.db"
    private fun id() = UUID.randomUUID().toString()

    @Before fun prepare() {
        db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addCallback(ValnookDatabase.seed).build()
        commands = RoomFinancialCommands(db, clock)
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private val bills get() = RoomBills(db)
    private val recurring get() = RoomRecurringBills(db)
    private fun runner(c: Clock = clock) = RecurringBillRunner(db, c) { cmd, src -> commands.execute(cmd, src) }

    private fun category(key: String) = db.openHelper.readableDatabase
        .query("SELECT id FROM bill_categories WHERE builtin_key=?", arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }

    private suspend fun newCash(currency: String = "CNY", balance: Long = 100_000): Pair<Long, Long> {
        val bank = commands.execute(
            SaveAccount(id(), null, null, "Bank $currency", "", listOf(CashBalanceChange(currency, balance, null, name = "Main"))),
        ).id
        val cashId = RoomOverview(db).snapshot().cash.single { it.account_id == bank }.id
        return bank to cashId
    }

    private suspend fun expect(code: ErrorCode, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $code")
        } catch (e: DomainException) {
            assertEquals(code, e.code)
        }
    }

    @Test fun runner_is_idempotent_respects_batch_cap_and_preserves_source_on_edit() = runBlocking {
        val (_, cashId) = newCash()
        val food = category("food")
        val recId = commands.execute(
            SaveRecurringBill(
                id(), null, null,
                RecurringBillDraft(
                    name = "Daily",
                    type = BillType.EXPENSE,
                    amountMinor = 100,
                    currencyCode = "CNY",
                    cashAccountId = cashId,
                    categoryId = food,
                    rule = RepeatRule(RepeatUnit.DAY, 1, today - 2),
                    backfill = true,
                ),
                todayEpochDay = today,
            ),
        ).id

        val firstRun = runner().runDue(maxBatch = 2)
        assertEquals(2, firstRun.recordedCount)
        assertTrue(firstRun.hasMore)

        val secondRun = runner().runDue()
        assertEquals(1, secondRun.recordedCount)

        // Running again records nothing.
        assertEquals(0, runner().runDue().recordedCount)

        val generated = recurring.observeBills(recId, 10).first()
        assertEquals(3, generated.size)
        val one = generated.first()
        assertEquals(recId, one.recurringId)
        assertEquals("Daily", one.recurringName)

        // Editing a generated bill keeps recurring_id and recurring_index intact.
        commands.execute(SaveBill(id(), one.id, one.revision, one.toDraft().copy(note = "Edited")))
        val edited = bills.observeBill(one.id).first()!!
        assertEquals(recId, edited.recurringId)
        assertEquals(one.recurringIndex, edited.recurringIndex)

        // Deleting a generated bill does not cause re-recording.
        commands.execute(DeleteBill(id(), edited.id, edited.revision))
        assertEquals(0, runner().runDue().recordedCount)

        // Deleting the recurring bill clears source markers on ALL bills (including deleted ones).
        val current = recurring.observe(recId).first()!!
        commands.execute(DeleteRecurringBill(id(), recId, current.revision))
        val remaining = db.bills().bill(one.id)!!
        assertNull(remaining.recurring_id)
        assertNull(remaining.recurring_index)
    }

    @Test fun missing_fx_rate_waits_and_retries_once_available() = runBlocking {
        val (_, cashId) = newCash("CNY")
        val food = category("food")
        db.overview().updateSettings(db.overview().settings()!!.copy(base_currency = "CNY"))
        val recId = commands.execute(
            SaveRecurringBill(
                id(), null, null,
                RecurringBillDraft(
                    name = "USD Sub",
                    type = BillType.EXPENSE,
                    amountMinor = 1000,
                    currencyCode = "USD",
                    cashAccountId = cashId,
                    categoryId = food,
                    rule = RepeatRule(RepeatUnit.MONTH, 1, today),
                ),
                todayEpochDay = today,
            ),
        ).id

        val blocked = runner().runDue()
        assertEquals(0, blocked.recordedCount)
        assertEquals(1, blocked.waitingForRateCount)
        assertEquals(RecurringState.ACTIVE, recurring.observe(recId).first()!!.state)

        // Enable auto FX and insert rate for today (1 CNY = 0.14 USD -> 1 USD ~= 7.14 CNY).
        db.fx().saveLocalState(db.fx().localState()?.copy(auto_enabled = true) ?: dev.valnook.data.database.FxLocalStateEntity(auto_enabled = true))
        db.fx().insertHistory(
            listOf(
                FxRateHistoryEntity(
                    base_currency = "CNY",
                    quote_currency = "USD",
                    local_day = today,
                    rate = "0.14",
                    source_date = today,
                    fetched_at_ms = clock.millis(),
                ),
            ),
        )
        val retried = runner().runDue()
        assertEquals(1, retried.recordedCount)
        assertEquals(0, retried.waitingForRateCount)
    }

    @Test fun account_category_and_tag_deletions_update_recurring_bills_safely() = runBlocking {
        val (bankId, cashId) = newCash("CNY")
        val customCat = commands.execute(SaveBillCategory(id(), null, null, dev.valnook.domain.model.BillCategoryKind.EXPENSE, null, "Custom", "tag", "blue")).id
        val tagA = commands.execute(SaveBillTag(id(), null, null, "A", "blue")).id
        val tagB = commands.execute(SaveBillTag(id(), null, null, "B", "red")).id

        val activeId = commands.execute(
            SaveRecurringBill(
                id(), null, null,
                RecurringBillDraft(
                    name = "Active",
                    type = BillType.EXPENSE,
                    amountMinor = 500,
                    currencyCode = "CNY",
                    cashAccountId = cashId,
                    categoryId = customCat,
                    tagIds = listOf(tagA),
                    rule = RepeatRule(RepeatUnit.MONTH, 1, today + 5),
                ),
                todayEpochDay = today,
            ),
        ).id

        // Merge tagA into tagB.
        val tagARow = bills.observeTags().first().single { it.id == tagA }
        commands.execute(MergeBillTag(id(), tagA, tagARow.revision, tagB))
        assertEquals(listOf(tagB), recurring.observe(activeId).first()!!.tagIds)
        val tagBRow = bills.observeTags().first().single { it.id == tagB }
        commands.execute(DeleteBillTag(id(), tagB, tagBRow.revision))
        assertTrue(recurring.observe(activeId).first()!!.tagIds.isEmpty())

        // Delete category with 0 normal bills but 1 recurring bill (deleteBills = true -> fallback & pause).
        val catRev = bills.observeCategories().first().single { it.id == customCat }.revision
        commands.execute(DeleteBillCategory(id(), customCat, catRev, moveToCategoryId = null, deleteBills = true, billTitle = "Custom"))
        val pausedByCat = recurring.observe(activeId).first()!!
        assertEquals(RecurringState.PAUSED, pausedByCat.state)
        assertEquals(RecurringPauseReason.CATEGORY_DELETED, pausedByCat.pauseReason)

        // Delete account: preview counts non-ENDED recurring bills and lists names, deletion pauses & unlinks, resume requires re-edit.
        val preview = commands.previewAccountDeletion(bankId, cashId)
        assertEquals(1, preview.recurringCount)
        assertEquals(listOf("Active"), preview.recurringNames)
        commands.execute(
            DeleteBalanceAccount(id(), bankId, cashId, preview.revision, DeletionConfirmation(preview.ticket, preview.code)),
        )
        val pausedByAcc = recurring.observe(activeId).first()!!
        assertNull(pausedByAcc.cashAccountId)
        assertEquals(RecurringPauseReason.ACCOUNT_DELETED, pausedByAcc.pauseReason)
        expect(ErrorCode.WRONG_CASH_ACCOUNT) {
            commands.execute(SetRecurringBillState(id(), activeId, pausedByAcc.revision, RecurringStateAction.RESUME, today))
        }

        // Edit with resumeAfterSave = true reassigns account/category and resumes ACTIVE in one transaction.
        val (_, newCashId) = newCash("CNY")
        val food = category("food")
        commands.execute(
            SaveRecurringBill(
                id(),
                activeId,
                pausedByAcc.revision,
                RecurringBillDraft(
                    name = "Active",
                    type = BillType.EXPENSE,
                    amountMinor = 500,
                    currencyCode = "CNY",
                    cashAccountId = newCashId,
                    categoryId = food,
                    rule = RepeatRule(RepeatUnit.MONTH, 1, today + 5),
                ),
                todayEpochDay = today,
                resumeAfterSave = true,
            ),
        )
        val resumed = recurring.observe(activeId).first()!!
        assertEquals(RecurringState.ACTIVE, resumed.state)
        assertNull(resumed.pauseReason)
        assertEquals(newCashId, resumed.cashAccountId)
        assertEquals(food, resumed.categoryId)

        // Category referenced ONLY by an ENDED recurring bill deletes without moveToCategoryId and silently reassigns to fallback.
        val endedCat = commands.execute(
            SaveBillCategory(id(), null, null, dev.valnook.domain.model.BillCategoryKind.EXPENSE, null, "EndedOnly", "tag", "green"),
        ).id
        val endedId = commands.execute(
            SaveRecurringBill(
                id(),
                null,
                null,
                RecurringBillDraft(
                    name = "EndedRule",
                    type = BillType.EXPENSE,
                    amountMinor = 300,
                    currencyCode = "CNY",
                    cashAccountId = newCashId,
                    categoryId = endedCat,
                    rule = RepeatRule(RepeatUnit.DAY, 1, today - 10, endEpochDay = today - 5),
                ),
                todayEpochDay = today,
            ),
        ).id
        assertEquals(RecurringState.ENDED, recurring.observe(endedId).first()!!.state)
        assertEquals(0, recurring.activeCategoryUsage(endedCat))
        assertEquals(1, recurring.categoryUsage(endedCat))
        val endedCatRev = bills.observeCategories().first().single { it.id == endedCat }.revision
        commands.execute(
            DeleteBillCategory(id(), endedCat, endedCatRev, moveToCategoryId = null, deleteBills = false, billTitle = "EndedOnly"),
        )
        val reassigned = recurring.observe(endedId).first()!!
        assertEquals(RecurringState.ENDED, reassigned.state)
        assertNull(reassigned.pauseReason)
    }

    @Test fun start_from_bill_links_occurrence_zero_and_starts_next_at_one() = runBlocking {
        val (_, cashId) = newCash("CNY")
        val food = category("food")
        val billId = commands.execute(
            SaveBill(
                id(), null, null,
                BillDraft(BillType.EXPENSE, clock.millis(), 2500, "CNY", 0, cashId, 2500, categoryId = food, note = "Video"),
            ),
        ).id
        val recId = commands.execute(
            SaveRecurringBill(
                id(), null, null,
                RecurringBillDraft(
                    name = "Video",
                    type = BillType.EXPENSE,
                    amountMinor = 2500,
                    currencyCode = "CNY",
                    cashAccountId = cashId,
                    categoryId = food,
                    note = "Video",
                    rule = RepeatRule(RepeatUnit.MONTH, 1, today),
                    startFromBillId = billId,
                ),
                todayEpochDay = today,
            ),
        ).id
        val bill = bills.observeBill(billId).first()!!
        assertEquals(recId, bill.recurringId)
        assertEquals(0, bill.recurringIndex)
        assertEquals(1, recurring.observe(recId).first()!!.nextIndex)
        assertEquals(0, runner().runDue().recordedCount)
    }
}
