package dev.valnook.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.valnook.data.database.*
import dev.valnook.data.portability.*
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.transaction.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import dev.valnook.domain.portability.PortabilityException
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AccountIconDatabaseTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databases = mutableListOf<ValnookDatabase>()
    private val clock = Clock.fixed(Instant.parse("2026-10-08T04:00:00Z"), ZoneOffset.UTC)
    @After fun close() { databases.forEach { it.close() } }
    private fun db() = ValnookDatabase.inMemory(context).also { databases += it }
    private fun operation() = UUID.randomUUID().toString()
    private fun image(color: Int = Color.BLUE): ByteArray {
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, it); bitmap.recycle() }.toByteArray()
    }
    private fun count(db: ValnookDatabase) = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM account_icon_images")
        .use { it.moveToFirst(); it.getInt(0) }
    private fun engine(db: ValnookDatabase) = RoomPortabilityEngine(context, db, clock,
        testBuild())

    @Test fun old_save_requests_preserve_image_and_retries_deduplicate() = runBlocking {
        val db = db(); val commands = RoomFinancialCommands(db, clock)
        val bytes = image(); val key = AccountIconImages.digest(bytes)
        val create = SaveAccount(operation(), null, null, "Bank", "", emptyList(),
            AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes))
        val id = commands.execute(create).id
        assertEquals(id, commands.execute(create).id)
        assertEquals(1, count(db))
        commands.execute(SaveAccount(operation(), id, 1, "Renamed via old client", "", emptyList()))
        val account = RoomOverview(db).snapshot().accounts.single()
        assertEquals(key, account.icon.imageKey)
        assertArrayEquals(bytes, RoomOverview(db).accountIconImage(key))
        try {
            commands.execute(create.copy(iconChange = AccountIconChange(AccountIcon(value = "wallet"))))
            fail("A reused operation ID with a different icon must conflict")
        } catch (error: DomainException) { assertEquals(ErrorCode.OPERATION_CONFLICT, error.code) }
        commands.execute(SaveAccount(operation(), id, account.revision, account.name, "", emptyList(),
            AccountIconChange(AccountIcon())))
        assertEquals(AccountIcon(), RoomOverview(db).snapshot().accounts.single().icon)
        // The photo no account shows any more is gone, so backups stop carrying it.
        assertEquals(0, count(db))
    }

    @Test fun a_replaced_photo_stays_while_another_account_shows_it() = runBlocking {
        val db = db(); val commands = RoomFinancialCommands(db, clock)
        val bytes = image(); val key = AccountIconImages.digest(bytes)
        val photo = AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes)
        val first = commands.execute(SaveAccount(operation(), null, null, "Bank", "", emptyList(), photo)).id
        val second = commands.execute(SaveAccount(operation(), null, null, "Broker", "", emptyList(), photo)).id
        assertEquals(1, count(db))
        fun revision(id: Long) = kotlinx.coroutines.runBlocking { db.accounts().account(id)!!.revision }
        commands.execute(SaveAccount(operation(), first, revision(first), "Bank", "", emptyList(), AccountIconChange(AccountIcon(value = "wallet"))))
        assertEquals(1, count(db))
        commands.execute(SaveAccount(operation(), second, revision(second), "Broker", "", emptyList(), AccountIconChange(AccountIcon(value = "wallet"))))
        assertEquals(0, count(db))
    }

    @Test fun a_deleted_account_takes_its_photo_once_no_other_account_shows_it() = runBlocking {
        val db = db(); val commands = RoomFinancialCommands(db, clock)
        val bytes = image(); val key = AccountIconImages.digest(bytes)
        val photo = AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes)
        val first = commands.execute(SaveAccount(operation(), null, null, "Bank", "", emptyList(), photo)).id
        val second = commands.execute(SaveAccount(operation(), null, null, "Broker", "", emptyList(), photo)).id
        suspend fun delete(id: Long) {
            val preview = commands.previewAccountDeletion(id)
            commands.execute(DeleteAccount(operation(), id, preview.revision, DeletionConfirmation(preview.ticket, preview.code)))
        }
        delete(first)
        assertEquals(1, count(db))
        delete(second)
        assertEquals(0, count(db))
    }

    @Test fun image_and_account_roll_back_together_and_invalid_image_is_rejected() = runBlocking {
        val db = db(); val bytes = image()
        val command = SaveAccount(operation(), null, null, "Bank", "", emptyList(),
            AccountIconChange(AccountIcon(AccountIconType.IMAGE, AccountIconImages.digest(bytes)), bytes))
        val failing = RoomFinancialCommands(db, clock) { if (it == TransactionPoint.AFTER_BUSINESS) error("Injected failure") }
        try { failing.execute(command); fail("Expected rollback") } catch (_: IllegalStateException) { }
        assertEquals(0, count(db)); assertTrue(RoomOverview(db).snapshot().accounts.isEmpty())
        try {
            RoomFinancialCommands(db, clock).execute(command.copy(operation_id = operation(),
                iconChange = AccountIconChange(AccountIcon(AccountIconType.IMAGE, "bad"), bytes)))
            fail("Invalid image must be rejected")
        } catch (error: DomainException) { assertEquals(ErrorCode.FORMAT, error.code) }
        assertEquals(0, count(db)); assertTrue(RoomOverview(db).snapshot().accounts.isEmpty())
    }

    @Test fun backup_restores_images_and_symbols_and_deduplicates_shared_images() = runBlocking {
        val source = db(); val commands = RoomFinancialCommands(source, clock)
        val bytes = image(); val key = AccountIconImages.digest(bytes)
        for (name in listOf("Bank A", "Bank B")) commands.execute(SaveAccount(operation(), null, null, name, "", emptyList(),
            AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes)))
        commands.execute(SaveAccount(operation(), null, null, "Savings", "", emptyList(), AccountIconChange(AccountIcon(value = "savings"))))
        assertEquals(1, count(source))
        val archive = ByteArrayOutputStream(); engine(source).createBackup(operation(), archive) {}
        val target = db(); val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(archive.toByteArray()), "icons.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        assertEquals(RoomOverview(source).snapshot().accounts, RoomOverview(target).snapshot().accounts)
        assertArrayEquals(bytes, RoomOverview(target).accountIconImage(key)); assertEquals(1, count(target))
        assertNull(RoomOverview(db()).accountIconImage(key))
        // Exercise the existing user-requested reset only on this synthetic in-memory ledger.
        dev.valnook.data.repository.RoomDataMaintenance(target, java.time.Clock.systemUTC()).clearBusinessData()
        assertEquals(0, count(target))
    }

    /** Backups made before schema 24 may carry a photo left behind by an icon change; a restore leaves it out. */
    @Test fun a_restore_leaves_out_photos_no_account_shows() = runBlocking {
        val source = db(); val shown = image(); val shownKey = AccountIconImages.digest(shown)
        RoomFinancialCommands(source, clock).execute(SaveAccount(operation(), null, null, "Bank", "", emptyList(),
            AccountIconChange(AccountIcon(AccountIconType.IMAGE, shownKey), shown)))
        val orphan = image(Color.RED); val orphanKey = AccountIconImages.digest(orphan)
        source.openHelper.writableDatabase.execSQL("INSERT INTO account_icon_images(id,data) VALUES (?,?)", arrayOf<Any>(orphanKey, orphan))
        assertEquals(2, count(source))
        val archive = ByteArrayOutputStream(); engine(source).createBackup(operation(), archive) {}
        val target = db(); val targetEngine = engine(target)
        val staged = targetEngine.prepareRestore(ByteArrayInputStream(archive.toByteArray()), "orphan.val_backup") {}
        try { targetEngine.commitRestore(staged) {} } finally { targetEngine.close(staged) }
        assertEquals(1, count(target))
        assertArrayEquals(shown, RoomOverview(target).accountIconImage(shownKey))
        assertNull(RoomOverview(target).accountIconImage(orphanKey))
    }

    @Test fun restore_preflight_rejects_missing_and_corrupt_image_assets() = runBlocking {
        for (corrupt in listOf(false, true)) {
            val source = db(); val bytes = image(); val key = AccountIconImages.digest(bytes)
            RoomFinancialCommands(source, clock).execute(SaveAccount(operation(), null, null, "Bank", "", emptyList(),
                AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes)))
            val archive = ByteArrayOutputStream(); engine(source).createBackup(operation(), archive) {}
            val path = if (corrupt) "data/account_icon_images.jsonl" else "data/accounts.jsonl"
            val altered = rewriteArchive(archive.toByteArray()) { files, _ ->
                files.rewriteJsonl(path) { row ->
                    if (corrupt) row.put("data", "AQID") else row.put("icon_value", "a".repeat(64))
                }
            }
            val targetEngine = engine(db())
            try {
                val staged = targetEngine.prepareRestore(ByteArrayInputStream(altered), "bad-icons.val_backup") {}
                targetEngine.close(staged); fail("Invalid icon assets must fail before restore commit")
            } catch (error: PortabilityException) {
                assertEquals(dev.valnook.domain.portability.PortabilityErrorCode.INVALID_DATA, error.errorCode)
            }
        }
    }
}
