package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.*
import dev.valnook.data.repository.*
import dev.valnook.data.transaction.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.time.*
import java.util.UUID

/** Bill tags: made, changed, ordered, merged and deleted; put on bills and read back with them. */
@RunWith(AndroidJUnit4::class)
class BillTagDataTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-12-18T04:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private val now = clock.millis()
    private lateinit var db: ValnookDatabase
    private lateinit var commands: RoomFinancialCommands
    private val name = "bill-tag-test-${UUID.randomUUID()}.db"
    private fun id() = UUID.randomUUID().toString()
    @Before fun prepare() {
        db = Room.databaseBuilder(context, ValnookDatabase::class.java, name).addCallback(ValnookDatabase.seed).build()
        commands = RoomFinancialCommands(db, clock)
    }
    @After fun close() { db.close(); context.deleteDatabase(name) }

    private val bills get() = RoomBills(db)
    private suspend fun tags() = bills.observeTags().first()
    private suspend fun tag(id: Long) = tags().single { it.id == id }
    private suspend fun bill(id: Long) = bills.observeBill(id).first()
    private suspend fun expect(code: ErrorCode, block: suspend () -> Unit) {
        try { block(); fail("Expected $code") } catch (e: DomainException) { assertEquals(code, e.code) }
    }
    private fun category(key: String) = db.openHelper.readableDatabase
        .query("SELECT id FROM bill_categories WHERE builtin_key=?", arrayOf(key)).use { it.moveToFirst(); it.getLong(0) }
    private suspend fun newTag(name: String, color: String = "blue") = commands.execute(SaveBillTag(id(), null, null, name, color)).id
    private suspend fun cash(): Long {
        val bank = commands.execute(SaveAccount(id(), null, null, "Synthetic Bank", "", listOf(
            CashBalanceChange("CNY", 1_000_000, null, name = "A"), CashBalanceChange("CNY", 1_000, null, name = "B")))).id
        return RoomOverview(db).snapshot().cash.single { it.account_id == bank && it.name == "A" }.id
    }
    private fun expense(cash: Long?, amount: Long, tagIds: List<Long>? = null, reimbursable: Boolean = false) =
        BillDraft(BillType.EXPENSE, now, amount, "CNY", 0, cash, amount, categoryId = category("food"),
            note = "Synthetic lunch", reimbursable = reimbursable, countInStats = !reimbursable, tagIds = tagIds)
    private suspend fun save(draft: BillDraft, billId: Long? = null) =
        commands.execute(SaveBill(id(), billId, billId?.let { bill(it)!!.revision }, draft)).id
    private fun links(): Int = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM bill_tag_links").use {
        it.moveToFirst(); it.getInt(0) }

    @Test fun tags_are_made_renamed_hidden_ordered_and_names_clash_ignoring_case_and_width() = runBlocking {
        val trip = newTag("  #Trip ")
        val home = newTag("装修", "green")
        assertEquals(listOf("Trip", "装修"), tags().map { it.name })
        assertEquals(listOf(0L, 1L), tags().map { it.sortOrder })
        // Case, full width and a leading full-width hash all name the same tag.
        expect(ErrorCode.TAG_DUPLICATE) { newTag("trip") }
        expect(ErrorCode.TAG_DUPLICATE) { newTag("ＴＲＩＰ") }
        expect(ErrorCode.TAG_DUPLICATE) { newTag("＃trip") }
        expect(ErrorCode.NAME) { newTag("#") }
        expect(ErrorCode.NAME) { newTag("a,b") }
        expect(ErrorCode.NAME) { newTag("x".repeat(BillTagRules.MAX_NAME_LENGTH + 1)) }
        expect(ErrorCode.FORMAT) { newTag("Synthetic", "gold") }
        // Twenty emoji are twenty characters.
        newTag("\uD83D\uDE00".repeat(BillTagRules.MAX_NAME_LENGTH))

        commands.execute(SaveBillTag(id(), trip, tag(trip).revision, "Trip 2026", "red"))
        assertEquals(listOf("Trip 2026", "red", 2L), tag(trip).let { listOf(it.name, it.colorKey, it.revision) })
        // Renaming to its own name in another case is no clash.
        commands.execute(SaveBillTag(id(), trip, tag(trip).revision, "TRIP 2026", "red"))
        expect(ErrorCode.TAG_DUPLICATE) { commands.execute(SaveBillTag(id(), home, tag(home).revision, "trip 2026", "red")) }
        expect(ErrorCode.STALE_RECORD) { commands.execute(SaveBillTag(id(), home, 99, "Home", "red")) }

        commands.execute(SetBillTagHidden(id(), home, tag(home).revision, true))
        assertTrue(tag(home).hidden)
        val emoji = tags().last().id
        commands.execute(ReorderBillTags(id(), listOf(emoji, home, trip)))
        assertEquals(listOf(emoji, home, trip), tags().map { it.id })
        expect(ErrorCode.STALE_RECORD) { commands.execute(ReorderBillTags(id(), listOf(home, trip))) }
        assertEquals(listOf("CREATE", "UPDATE"), db.openHelper.readableDatabase.query(
            "SELECT action FROM audit_events WHERE entity_kind='BILL_TAG' AND entity_id=? ORDER BY rowid LIMIT 2",
            arrayOf(trip.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } })
    }

    @Test fun there_are_at_most_two_hundred_tags() = runBlocking {
        repeat(BillTagRules.MAX_TAGS) { newTag("Synthetic $it") }
        expect(ErrorCode.TAG_LIMIT) { newTag("One more") }
        commands.execute(DeleteBillTag(id(), tags().first().id, tags().first().revision))
        newTag("One more")
        assertEquals(BillTagRules.MAX_TAGS, tags().size)
    }

    @Test fun bills_keep_their_tags_unless_a_save_sets_them_and_refunds_read_their_bills() = runBlocking {
        val a = cash()
        val trip = newTag("Trip")
        val work = newTag("Work")
        val lunch = save(expense(a, 2_000, listOf(work, trip), reimbursable = true))
        assertEquals(listOf(trip, work), bill(lunch)!!.tagIds)
        // A save that does not deal with tags leaves them; an empty list clears them.
        save(expense(a, 2_500, reimbursable = true), lunch)
        assertEquals(listOf(trip, work), bill(lunch)!!.tagIds)
        val refund = commands.execute(SettleBill(id(), lunch, bill(lunch)!!.revision, BillType.REFUND,
            SettlementDraft(now + 60_000, 500, a, 500, java.math.BigDecimal.ONE, BillRateSource.SAME))).id
        assertEquals(listOf(trip, work), bill(refund)!!.tagIds)
        assertEquals(listOf(trip, work), bills.observeChildren(lunch).first().single().tagIds)
        assertEquals(listOf(trip, work), bills.observeReimbursable().first().single().tagIds)
        val month = YearMonth.from(Instant.ofEpochMilli(now).atZone(clock.zone))
        assertEquals(setOf(listOf(trip, work)), bills.observeMonth(month, clock.zone).first().map { it.tagIds }.toSet())
        assertEquals(mapOf(trip to 1, work to 1), bills.observeTagUsage().first())

        // Hidden tags stay on the bill; tags that are gone, repeated or too many are refused.
        commands.execute(SetBillTagHidden(id(), work, tag(work).revision, true))
        save(expense(a, 2_500, listOf(work), reimbursable = true), lunch)
        assertEquals(listOf(work), bill(lunch)!!.tagIds)
        expect(ErrorCode.NOT_FOUND) { save(expense(a, 2_500, listOf(work, 9_999), reimbursable = true), lunch) }
        expect(ErrorCode.FORMAT) { save(expense(a, 2_500, listOf(work, work), reimbursable = true), lunch) }
        val many = (1..BillTagRules.MAX_PER_BILL + 1).map { newTag("Many $it") }
        expect(ErrorCode.FORMAT) { save(expense(a, 2_500, many, reimbursable = true), lunch) }
        save(expense(a, 2_500, emptyList(), reimbursable = true), lunch)
        assertEquals(emptyList<Long>(), bill(refund)!!.tagIds)
        assertEquals(0, links())
    }

    @Test fun a_search_finds_bills_by_a_tag_name_with_their_refunds() = runBlocking {
        val a = cash()
        val trip = newTag("Trip 50%")
        val lunch = save(expense(a, 2_000, listOf(trip)))
        save(expense(a, 900).copy(note = "Synthetic trip notes"))
        val refund = commands.execute(SettleBill(id(), lunch, bill(lunch)!!.revision, BillType.REFUND,
            SettlementDraft(now + 60_000, 500, a, 500, java.math.BigDecimal.ONE, BillRateSource.SAME))).id
        // Notes and tag names alike, case ignored; the refund goes by its bill's tags.
        assertEquals(setOf(lunch, refund), bills.observeSearch("p 50%").first().map { it.id }.toSet())
        assertEquals(3, bills.observeSearch("TRIP").first().size)
        // "%" is looked for as itself.
        assertEquals(emptyList<Bill>(), bills.observeSearch("p 5%0").first())
        commands.execute(DeleteBillTag(id(), trip, tag(trip).revision))
        assertEquals(emptyList<Bill>(), bills.observeSearch("p 50%").first())
    }

    /**
     * A tag's page reads only that tag's bills, a refund with its bill, over a period or everything. With
     * `-e queryTiming true` it reads them from a large ledger and logs how long that took.
     */
    @Test fun a_tags_bills_come_with_their_refunds_over_a_period() = runBlocking {
        val a = cash()
        val trip = newTag("Trip")
        val lunch = save(expense(a, 2_000, listOf(trip)))
        save(expense(a, 900))
        val refund = commands.execute(SettleBill(id(), lunch, bill(lunch)!!.revision, BillType.REFUND,
            SettlementDraft(now + 60_000, 500, a, 500, java.math.BigDecimal.ONE, BillRateSource.SAME))).id
        assertEquals(listOf(refund, lunch), bills.observeTagged(trip, null, null).first().map { it.id })
        assertEquals(listOf(lunch), bills.observeTagged(trip, now - 1_000, now + 1_000).first().map { it.id })
        assertEquals(listOf(trip), bills.observeTagged(trip, null, null).first().first().tagIds)

        val timing = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("queryTiming") == "true"
        val ledger = if (timing) 30_000 else 300
        val template = db.bills().bill(lunch)!!
        db.withTransaction {
            repeat(ledger) { index ->
                val operation = "ledger-$index"
                db.operations().insert_operation(OperationEntity(operation, "SAVE_BILL", "test", null, null, now))
                val billId = db.bills().insertBill(template.copy(id = 0, operation_id = operation,
                    occurred_at_ms = now - index * 3_600_000L))
                // One bill in fifty is on the trip.
                if (index % 50 == 0) db.bills().insertTagLinks(listOf(BillTagLinkEntity(billId, trip)))
            }
        }
        val started = System.nanoTime()
        val found = bills.observeTagged(trip, null, null).first()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(2 + (ledger + 49) / 50, found.size)
        if (timing) android.util.Log.i("BillTagTiming", "tagged bills of $ledger: ${found.size} in $elapsedMs ms")
    }

    @Test fun merging_leaves_one_tag_on_bills_that_had_both_and_deleting_keeps_the_bills() = runBlocking {
        val a = cash()
        val trip = newTag("Trip")
        val travel = newTag("Travel")
        val other = newTag("Other")
        val both = save(expense(a, 100, listOf(trip, travel)))
        val tripOnly = save(expense(a, 200, listOf(trip, other)))
        val travelOnly = save(expense(a, 300, listOf(travel)))
        val revisions = listOf(both, tripOnly, travelOnly).map { bill(it)!!.revision }

        expect(ErrorCode.FORMAT) { commands.execute(MergeBillTag(id(), trip, tag(trip).revision, trip)) }
        expect(ErrorCode.NOT_FOUND) { commands.execute(MergeBillTag(id(), trip, tag(trip).revision, 9_999)) }
        commands.execute(MergeBillTag(id(), trip, tag(trip).revision, travel))
        assertEquals(listOf(travel, other), tags().map { it.id })
        assertEquals(listOf(listOf(travel), listOf(travel, other), listOf(travel)),
            listOf(both, tripOnly, travelOnly).map { bill(it)!!.tagIds })
        // A bill open in the editor can still be saved: its revision did not move.
        assertEquals(revisions, listOf(both, tripOnly, travelOnly).map { bill(it)!!.revision })

        commands.execute(DeleteBillTag(id(), travel, tag(travel).revision))
        assertEquals(listOf(other), tags().map { it.id })
        assertEquals(listOf(emptyList(), listOf(other), emptyList()), listOf(both, tripOnly, travelOnly).map { bill(it)!!.tagIds })
        assertEquals(3, listOf(both, tripOnly, travelOnly).count { bill(it) != null })
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun deleted_bills_lose_their_tags_however_they_go() = runBlocking {
        val a = cash()
        val trip = newTag("Trip")
        val alone = save(expense(a, 100, listOf(trip)))
        commands.execute(DeleteBill(id(), alone, bill(alone)!!.revision))
        assertEquals(0, links())

        // Deleting a category with its bills.
        val custom = commands.execute(SaveBillCategory(id(), null, null, BillCategoryKind.EXPENSE, null, "Synthetic",
            "utensils", "orange")).id
        val filed = save(expense(a, 200, listOf(trip)).copy(categoryId = custom))
        assertEquals(1, links())
        commands.execute(DeleteBillCategory(id(), custom, db.bills().category(custom)!!.revision, null, deleteBills = true,
            billTitle = "Synthetic"))
        assertNull(bill(filed))
        assertEquals(0, links())

        // A transfer with nothing of the user's left on either side once its account is deleted.
        val bank = db.cash().cashAccount(a)!!.savings_account_id
        val out = save(BillDraft(BillType.TRANSFER, now, 300, "CNY", 0, a, 300, transferKind = TransferKind.TO_EXTERNAL,
            counterparty = "Synthetic friend", tagIds = listOf(trip)))
        assertEquals(1, links())
        val preview = commands.previewAccountDeletion(bank, a)
        commands.execute(DeleteBalanceAccount(id(), bank, a, preview.revision, DeletionConfirmation(preview.ticket, preview.code)))
        assertNull(bill(out))
        assertEquals(0, links())
        assertEquals(emptyMap<Long, Int>(), bills.observeTagUsage().first())
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun clearing_the_data_removes_tags_and_switches_ai_tagging_off() = runBlocking {
        val a = cash()
        val trip = newTag("Trip")
        save(expense(a, 100, listOf(trip)))
        db.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO ai_settings(id,auto_tag) VALUES (1,1)")
        RoomDataMaintenance(db, clock).clearBusinessData()
        assertTrue(tags().isEmpty())
        assertEquals(0, links())
        assertNull(db.ai().settings()?.takeIf { it.auto_tag })
    }
}
