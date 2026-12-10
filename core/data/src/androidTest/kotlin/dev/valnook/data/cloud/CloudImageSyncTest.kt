package dev.valnook.data.cloud

import dev.valnook.data.testBuild
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.image.BillImageStore
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.cloud.*
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillType
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.DeleteBill
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Bill pictures go to OneDrive's picture folder after the data, come back on demand, and go when nothing holds them. */
@RunWith(AndroidJUnit4::class)
class CloudImageSyncTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val start = Instant.parse("2026-10-03T06:00:00Z")
    private val clock = Clock.fixed(start, ZoneOffset.UTC)
    private lateinit var database: ValnookDatabase
    private lateinit var dir: File
    private lateinit var store: BillImageStore
    private lateinit var commands: RoomFinancialCommands
    private lateinit var drive: PictureDrive
    private lateinit var coordinator: CloudBackupCoordinator
    private val time = object : NetworkUtcClock { var now = start.toEpochMilli(); override suspend fun nowUtcMs(): Long = now }
    private var cash = 0L

    @Before fun prepare() = runBlocking {
        context.getSharedPreferences("valnook_cloud_images", 0).edit().clear().commit()
        database = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()
        dir = File(context.cacheDir, "cloud-pictures-${UUID.randomUUID()}")
        store = BillImageStore(dir, database, clock)
        commands = RoomFinancialCommands(database, clock, store)
        drive = PictureDrive { time.now }
        val portability = RoomPortabilityEngine(context, database, clock,
            testBuild())
        coordinator = CloudBackupCoordinator(context, database, portability,
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive,
            object : BackupScheduler {
                override suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
                    connectionGeneration: Long, scheduleGeneration: Long) = Unit
                override suspend fun cancel() = Unit
            }, time, object : NetworkAvailability { override fun connected() = true }, store)
        val bank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Bank", "",
            listOf(CashBalanceChange("CNY", 100_000, null, name = "A")))).id
        cash = RoomOverview(database).snapshot().cash.single { it.account_id == bank }.id
        coordinator.connect(CloudAuthorizationGrant("synthetic-access-token"))
        coordinator.acknowledgeImageNotice()
    }

    @After fun close() { database.close(); dir.deleteRecursively() }

    private fun picture(shade: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.WHITE); drawRect(10f, 10f, 190f, 40f + shade, Paint().apply { color = Color.rgb(shade, 70, 140) }) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it); bitmap.recycle() }.toByteArray()
    }
    private suspend fun stored(vararg shades: Int): List<BillImage> = shades.map { store.put(picture(it)) }.also { list -> store.unpin(list.map { it.key }) }
    private suspend fun bill(images: List<BillImage>): Long {
        val food = database.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'")
            .use { it.moveToFirst(); it.getLong(0) }
        return commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE, clock.millis(), 1_000,
            "CNY", 0, cash, 1_000, categoryId = food, note = "Synthetic", images = images))).id
    }
    private suspend fun status() = coordinator.observeImages().first()
    private suspend fun lastBackupId() = drive.files.filter { !it.trashed }.maxBy { it.id.removePrefix("new-").toIntOrNull() ?: 0 }
        .properties.getValue("backupId")

    @Test fun the_first_backup_makes_the_folder_lists_the_pictures_and_uploads_them_after_the_data() = runBlocking {
        val pictures = stored(10, 80)
        bill(pictures)
        coordinator.manualBackup()
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertTrue(drive.noticeWritten)
        assertEquals(pictures.map { it.key }.toSet(), drive.plainList(lastBackupId()))
        pictures.forEach { assertArrayEquals(store.file(it.key).readBytes(), drive.pictures.getValue(ImagePool.Plain.pictureName(it.key)).first) }
        // The data went up before any picture.
        assertEquals("snapshot", drive.order.first())
        assertEquals(CloudImageStatus(onDevice = 2), status())
        assertTrue(database.bills().imageFiles().all { it.cloud_size != null && it.cloud_quick_xor != null })
    }

    @Test fun pictures_go_up_while_automatic_backups_are_on() = runBlocking {
        // A finished backup moves the automatic schedule on before its pictures go up; that must not stop them.
        coordinator.setAutomatic(true)
        val pictures = stored(10, 80)
        bill(pictures)
        coordinator.manualBackup()
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        pictures.forEach { assertTrue(drive.pictures.containsKey(ImagePool.Plain.pictureName(it.key))) }
        assertEquals(CloudImageStatus(onDevice = 2), status())
    }

    @Test fun a_run_says_it_still_checks_pictures_after_its_data_shows_as_backed_up() = runBlocking {
        bill(stored(10))
        val seen = mutableListOf<Pair<BackupAttemptState, CloudImageStatus>>()
        drive.beforePictureUpload = { _, _ ->
            seen += runBlocking { coordinator.observeState().first().attemptState to status() }
        }
        coordinator.manualBackup()
        // The data already shows as backed up while its pictures go up; the run is not over until they are done.
        assertEquals(BackupAttemptState.SUCCEEDED, seen.single().first)
        assertTrue(seen.single().second.checking)
        assertFalse(status().checking)
    }

    @Test fun pictures_wait_until_the_onedrive_notice_is_read_while_the_data_backs_up() = runBlocking {
        context.getSharedPreferences("valnook_cloud_images", 0).edit().clear().commit()
        val unread = CloudBackupCoordinator(context, database, RoomPortabilityEngine(context, database, clock,
            testBuild()),
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive,
            object : BackupScheduler {
                override suspend fun replace(nextDueAtUtcMs: Long, referenceUtcMs: Long, cycleId: String, dataGeneration: Long,
                    connectionGeneration: Long, scheduleGeneration: Long) = Unit
                override suspend fun cancel() = Unit
            }, time, object : NetworkAvailability { override fun connected() = true }, store)
        bill(stored(10))
        assertTrue(unread.observeImages().first().noticeNeeded)
        unread.manualBackup()
        assertEquals(BackupAttemptState.SUCCEEDED, unread.observeState().first().attemptState)
        assertTrue(drive.pictures.isEmpty() && !drive.noticeWritten)
        unread.acknowledgeImageNotice()
        assertFalse(unread.observeImages().first().noticeNeeded)
        unread.manualBackup()
        assertEquals(1, drive.pictures.size)
    }

    @Test fun later_backups_send_only_new_pictures_and_carry_on_after_a_stop() = runBlocking {
        bill(stored(10))
        coordinator.manualBackup()
        assertEquals(1, drive.pictureUploads)
        bill(stored(40, 70))
        drive.failUploadNumber = 3
        coordinator.manualBackup()
        // The data is backed up all the same; one picture made it, one waits.
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertEquals(CloudImageProblem.INCOMPLETE, status().problem)
        assertEquals(1, status().notUploaded)
        drive.failUploadNumber = null
        coordinator.manualBackup()
        assertEquals(4, drive.pictureUploads)
        assertEquals(CloudImageStatus(onDevice = 3), status())
    }

    @Test fun a_bill_images_folder_that_is_not_valnooks_is_left_alone_while_the_data_backs_up() = runBlocking {
        bill(stored(20))
        drive.foreignFolder = true
        coordinator.manualBackup()
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertEquals(CloudImageProblem.FOLDER_CONFLICT, status().problem)
        assertTrue(drive.pictures.isEmpty() && drive.pool(ImagePool.Plain).lists.isEmpty() && !drive.noticeWritten)
        assertEquals(1, status().notUploaded)
    }

    @Test fun a_picture_that_arrives_damaged_is_removed_from_onedrive_and_sent_again_next_time() = runBlocking {
        bill(stored(30))
        drive.wrongHash = true
        coordinator.manualBackup()
        assertEquals(CloudImageProblem.INCOMPLETE, status().problem)
        assertTrue(drive.pictures.isEmpty())
        drive.wrongHash = false
        coordinator.manualBackup()
        assertEquals(1, drive.pictures.size)
        assertNull(status().problem)
    }

    @Test fun pictures_nothing_holds_go_three_days_after_they_went_up_unless_a_kept_backup_lacks_its_list() = runBlocking {
        val kept = stored(50)
        bill(kept)
        drive.seedPicture("a".repeat(64), "2026-09-01T00:00:00Z")
        drive.seedPicture("b".repeat(64), "2026-10-03T05:00:00Z")
        // An old backup kept by rotation without a list: nothing may go.
        drive.seedVerified(UUID.randomUUID().toString(), withList = false)
        coordinator.manualBackup()
        assertTrue(drive.pictures.keys.containsAll(listOf("a".repeat(64) + ".webp", "b".repeat(64) + ".webp")))
        // Once every kept backup has its list, the picture none holds and that went up long ago goes; the recent one stays.
        drive.files.filter { it.properties["verificationState"] == "verified" && drive.plainList(it.properties["backupId"]!!) == null }
            .forEach { drive.seedPlainList(it.properties.getValue("backupId"), emptySet(), "2026-09-01T00:00:00Z") }
        coordinator.manualBackup()
        assertFalse(drive.pictures.containsKey("a".repeat(64) + ".webp"))
        assertTrue(drive.pictures.containsKey("b".repeat(64) + ".webp"))
        assertTrue(drive.pictures.containsKey(ImagePool.Plain.pictureName(kept.single().key)))
        // Three days on, the recent one goes too.
        time.now = Instant.parse("2026-10-07T00:00:00Z").toEpochMilli()
        coordinator.manualBackup()
        assertFalse(drive.pictures.containsKey("b".repeat(64) + ".webp"))
        assertTrue(drive.pictures.containsKey(ImagePool.Plain.pictureName(kept.single().key)))
    }

    @Test fun pictures_asked_to_go_leave_onedrive_at_the_next_backup_unless_a_bill_holds_them_again() = runBlocking {
        val (gone, held) = stored(60, 90)
        val bill = bill(listOf(gone))
        bill(listOf(held))
        coordinator.manualBackup()
        commands.execute(DeleteBill(UUID.randomUUID().toString(), bill, database.bills().bill(bill)!!.revision))
        listOf(gone, held).forEach { image ->
            database.bills().putImageFile(database.bills().imageFile(image.key)!!.copy(cloud_delete_requested_at_ms = time.now))
        }
        coordinator.manualBackup()
        assertFalse(drive.pictures.containsKey(ImagePool.Plain.pictureName(gone.key)))
        assertTrue(drive.pictures.containsKey(ImagePool.Plain.pictureName(held.key)))
        assertTrue(database.bills().imageFiles().none { it.cloud_delete_requested_at_ms != null })
    }

    @Test fun pictures_come_back_from_onedrive_checked_and_one_that_is_gone_counts_as_missing() = runBlocking {
        val (one, two, three) = stored(15, 45, 75)
        bill(listOf(one, two, three))
        coordinator.manualBackup()
        // Cleared from this device; one damaged in OneDrive, one gone from it.
        listOf(one, two, three).forEach { store.dropCorrupt(it.key) }
        assertEquals(3, status().onlyInCloud)
        drive.pictures[ImagePool.Plain.pictureName(two.key)] = picture(200) to "2026-10-03T06:00:00Z"
        drive.pictures.remove(ImagePool.Plain.pictureName(three.key))
        assertEquals(1, coordinator.fetchImages(listOf(one.key, two.key, three.key)))
        assertTrue(store.has(one.key) && !store.has(two.key) && !store.has(three.key))
        // The one that is gone is no longer "in OneDrive"; the damaged one still is and can be tried again.
        assertNull(database.bills().imageFile(three.key))
        assertEquals(1, status().onlyInCloud)
    }

    @Test fun after_a_restore_missing_pictures_come_back_newest_first_by_when_they_were_put_on_a_bill() = runBlocking {
        val old = stored(25)
        bill(old)
        database.openHelper.writableDatabase.execSQL("UPDATE bill_attachments SET created_at_ms=0")
        val recent = stored(85)
        bill(recent)
        coordinator.manualBackup()
        (old + recent).forEach { store.dropCorrupt(it.key) }
        database.bills().forgetCloudCopies(); database.bills().dropEmptyImageRecords()
        assertEquals(1, coordinator.fetchMissingImages(attachedSinceMs = clock.millis() - 1_000))
        assertTrue(store.has(recent.single().key) && !store.has(old.single().key))
        assertEquals(1, status().onlyInCloud)
        assertEquals(1, coordinator.fetchMissingImages(null))
        assertTrue(store.has(old.single().key))
    }

    @Test fun the_automatic_clean_up_lets_old_pictures_leave_this_device_once_onedrive_has_them() = runBlocking {
        val preferences = dev.valnook.data.image.BillImagePreferences.of(context)
        try {
            val (old, recent) = stored(12, 34)
            bill(listOf(old, recent))
            // The old one was saved here two months ago.
            database.bills().putImageFile(database.bills().imageFile(old.key)!!.copy(
                local_saved_at_ms = clock.millis() - 60L * 24 * 3600 * 1000))
            preferences.setAutoCleanMonths(1)
            coordinator.manualBackup()
            assertFalse(store.has(old.key))
            assertTrue(store.has(recent.key))
            assertEquals(1, status().onlyInCloud)
            // Fetched back, it starts its month again and stays through the next backup.
            assertEquals(1, coordinator.fetchImages(listOf(old.key)))
            coordinator.manualBackup()
            assertTrue(store.has(old.key))
        } finally {
            preferences.setAutoCleanMonths(null)
        }
    }

    @Test fun disconnecting_forgets_what_onedrive_holds() = runBlocking {
        bill(stored(35))
        coordinator.manualBackup()
        coordinator.disconnect()
        assertTrue(database.bills().imageFiles().all { it.cloud_size == null && it.cloud_quick_xor == null })
        assertEquals(1, status().notUploaded)
    }
}
