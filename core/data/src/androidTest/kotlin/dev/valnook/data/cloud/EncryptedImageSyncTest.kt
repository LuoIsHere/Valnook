package dev.valnook.data.cloud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RootKey
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.FlakyRecords
import dev.valnook.data.encryption.KeyOperation
import dev.valnook.data.encryption.RoomBackupEncryptionService
import dev.valnook.data.image.BillImageStore
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.RecordLostException
import dev.valnook.data.repository.RoomOverview
import dev.valnook.data.testBuild
import dev.valnook.data.transaction.RoomFinancialCommands
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.BackupPauseReason
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import dev.valnook.domain.cloud.CloudAuthorizationGrant
import dev.valnook.domain.cloud.CloudImageMove
import dev.valnook.domain.cloud.CloudImageProblem
import dev.valnook.domain.cloud.CloudImageStatus
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillImageRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.DeleteBill
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Bill pictures while backups are encrypted: they go up sealed with the key file's image key under names that do not
 * show them, come back opened and checked, and are cleaned up only where this device can read. A key file made before
 * pictures were encrypted gets its image key at the next backup. Synthetic pictures and passphrases only.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedImageSyncTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val start = Instant.parse("2026-10-03T06:00:00Z")
    private val clock = Clock.fixed(start, ZoneOffset.UTC)
    private val time = MutableNetworkClock(start.toEpochMilli())
    private var drive = PictureDrive { time.value }
    private val network = MutableNetwork(true)
    private val scheduler = FakeScheduler()
    private val databases = mutableListOf<ValnookDatabase>()
    private val keyNames = mutableListOf<String>()
    private val dirs = mutableListOf<File>()
    private val first = "Synthetic pass one 1"
    private val second = "Synthetic pass two 2"

    @Before fun prepare() {
        context.getSharedPreferences("valnook_cloud_images", 0).edit().clear().commit()
    }

    @After fun clean() {
        databases.forEach { it.close() }
        dirs.forEach { it.deleteRecursively() }
        keyNames.forEach { name ->
            BackupKeyStore.create(context, name, name).clear()
            File(context.noBackupFilesDir, name).deleteRecursively()
            context.deleteSharedPreferences(name)
        }
    }

    /** One device with its own database, pictures, key store, cloud backups and encryption service. */
    private inner class Device {
        val db: ValnookDatabase = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build().also { databases += it }
        val keyName = "picture-key-test-${UUID.randomUUID()}".also { keyNames += it }
        val records = FlakyRecords(EncryptedPrivateRecords(File(context.noBackupFilesDir, keyName),
            "${context.packageName}.$keyName", { BackupKeyStore.isRecordName(it) }))
        val keys = BackupKeyStore(context, File(context.noBackupFilesDir, keyName), records, keyName)
        val store = BillImageStore(File(context.cacheDir, "encrypted-pictures-${UUID.randomUUID()}").also { dirs += it },
            db, clock)
        private val commands = RoomFinancialCommands(db, clock, store)
        val cloud = CloudBackupCoordinator(context, db, RoomPortabilityEngine(context, db, clock, testBuild(), keys = keys),
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive, scheduler, time, network,
            store, keys)
        val service = RoomBackupEncryptionService(keys, cloud, Clock.systemUTC()) {
            KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        }
        private var cash = 0L

        suspend fun setUp() = apply {
            val bank = commands.execute(SaveAccount(UUID.randomUUID().toString(), null, null, "Synthetic Bank", "",
                listOf(CashBalanceChange("CNY", 100_000, null, name = "A")))).id
            cash = RoomOverview(db).snapshot().cash.single { it.account_id == bank }.id
            cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
            cloud.acknowledgeImageNotice()
        }

        suspend fun stored(vararg shades: Int): List<BillImage> =
            shades.map { store.put(picture(it)) }.also { list -> store.unpin(list.map { it.key }) }

        suspend fun bill(images: List<BillImage>): Long {
            val food = db.openHelper.readableDatabase.query("SELECT id FROM bill_categories WHERE builtin_key='food'")
                .use { it.moveToFirst(); it.getLong(0) }
            return commands.execute(SaveBill(UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                clock.millis(), 1_000, "CNY", 0, cash, 1_000, categoryId = food, note = "Synthetic", images = images))).id
        }

        suspend fun deleteBill(id: Long) =
            commands.execute(DeleteBill(UUID.randomUUID().toString(), id, db.bills().bill(id)!!.revision))

        suspend fun backUp() {
            cloud.manualBackup()
            assertEquals(BackupAttemptState.SUCCEEDED, cloud.observeState().first().attemptState)
        }

        suspend fun status() = cloud.observeImages().first()

        /** The pool the folder's key file sends new pictures to. */
        fun pool() = ImagePool.Encrypted(KeyFile.parse(drive.keyFile!!.bytes).currentImageKeyId!!)

        /** The current image key of the folder's key file, opened with this device's root key; the caller closes it. */
        fun imageKey(): ImageKey = keys.root()!!.use { root ->
            KeyFile.parse(drive.keyFile!!.bytes).let { it.openImageKey(root, it.currentImageKeyId!!)!! }
        }
    }

    private suspend fun device() = Device().setUp()

    private fun picture(shade: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(10f, 10f, 190f, 40f + shade, Paint().apply { color = Color.rgb(shade, 70, 140) })
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it); bitmap.recycle() }
            .toByteArray()
    }

    private fun lastBackupId() = drive.files.filter { !it.trashed }.maxBy { it.id.removePrefix("new-").toIntOrNull() ?: 0 }
        .properties.getValue("backupId")

    private fun stamp() = Instant.ofEpochMilli(time.value).toString()

    // The key file fixture made before pictures were encrypted: it has no image key.
    private val assets get() = InstrumentationRegistry.getInstrumentation().context.assets
    private val fixture: ByteArray get() = assets.open("keyfile-v1/${KeyFile.FILE_NAME}").use { it.readBytes() }
    private val secrets: JSONObject
        get() = JSONObject(assets.open("keyfile-v1/fixture.json").use { it.readBytes() }.toString(Charsets.UTF_8))
    private fun fixtureRoot() = RootKey.fromBytes(secrets.getString("rootKeyHex").chunked(2).map { it.toInt(16).toByte() }
        .toByteArray())

    /** A device that joined the fixture's folder with its passphrase. */
    private suspend fun joinedFixture(): Device {
        drive.writeKeyFile(fixture)
        val device = device()
        device.service.unlock(BackupUnlock.Passphrase(secrets.getString("passphrase").toCharArray()))
        assertNull(KeyFile.parse(drive.keyFile!!.bytes).currentImageKeyId)
        return device
    }

    @Test fun encrypted_backups_send_pictures_and_lists_only_under_names_that_do_not_show_them() = runBlocking {
        val a = device()
        a.service.enable(first.toCharArray())
        val pictures = a.stored(10, 80)
        a.bill(pictures)
        a.backUp()
        // No plain pool is made, and the key file's image key seals everything.
        assertFalse(ImagePool.Plain.path in drive.pools)
        val pool = a.pool()
        val files = drive.pool(pool).pictures
        assertEquals(2, files.size)
        a.imageKey().use { key ->
            pictures.forEach { picture ->
                val name = pool.pictureName(key, picture.key)
                assertFalse(name.contains(picture.key))
                val plain = a.store.file(picture.key).readBytes()
                assertArrayEquals(plain, key.open(picture.key, files.getValue(name).first))
            }
            val list = drive.pool(pool).lists.getValue(pool.listName(lastBackupId())).first
            assertEquals(pictures.map { it.key }.toSet(), pool.decodeList(key, list, lastBackupId()))
            pictures.forEach { assertFalse(String(list, Charsets.ISO_8859_1).contains(it.key)) }
        }
        assertTrue(a.db.bills().imageFiles().all {
            it.cloud_pool == pool.keyId.hex && it.cloud_size == a.store.file(it.image_key).length() + ImageKey.SEAL_OVERHEAD
        })
        // Nothing goes again; a new picture goes alone.
        val sent = drive.pictureUploads
        a.backUp()
        assertEquals(sent, drive.pictureUploads)
        a.bill(a.stored(40))
        a.backUp()
        assertEquals(sent + 1, drive.pictureUploads)
        assertEquals(CloudImageStatus(onDevice = 3), a.status())
    }

    @Test fun a_key_file_from_before_picture_encryption_gets_its_first_image_key_at_the_next_backup() = runBlocking {
        val a = joinedFixture()
        val before = KeyFile.parse(drive.keyFile!!.bytes)
        a.bill(a.stored(10))
        a.backUp()
        val file = KeyFile.parse(drive.keyFile!!.bytes)
        val id = file.currentImageKeyId!!
        assertTrue(file.revision > before.revision)
        fixtureRoot().use { root ->
            assertTrue(file.verify(root))
            file.openImageKey(root, id)!!.close()
        }
        // The passphrase still opens it, and this device took it as its own.
        Passphrase.derive(secrets.getString("passphrase").toCharArray(), file.kdf).use { file.openRoot(it).close() }
        assertTrue(a.keys.cache()!!.parsed()!!.sameAs(file))
        assertNull(a.keys.progress())
        assertFalse(a.service.observeChangeDropped().first())
        assertEquals(1, drive.pool(ImagePool.Encrypted(id)).pictures.size)
        assertFalse(ImagePool.Plain.path in drive.pools)
    }

    @Test fun an_image_key_that_loses_to_another_devices_change_is_dropped_quietly_and_pictures_wait() = runBlocking {
        val a = joinedFixture()
        // Another device gives the file its image key first.
        val other = fixtureRoot().use { KeyFile.parse(fixture).withNewImageKey(it) }
        drive.beforeKeyWrite = { drive.writeKeyFile(other.encode()) }
        a.bill(a.stored(10))
        a.backUp()
        // The data went up; the picture waits rather than going up in the clear or under a key no one else has.
        assertTrue(drive.pools.isEmpty())
        assertEquals(CloudImageProblem.INCOMPLETE, a.status().problem)
        assertEquals(1, a.status().notUploaded)
        assertNull(a.keys.progress())
        assertFalse(a.service.observeChangeDropped().first())
        // The next backup takes the other device's file and its image key.
        a.backUp()
        assertTrue(a.keys.cache()!!.parsed()!!.sameAs(other))
        assertEquals(listOf(ImagePool.Encrypted(other.currentImageKeyId!!).path), drive.pools.keys.toList())
        assertEquals(1, drive.pool(a.pool()).pictures.size)
        assertEquals(CloudImageStatus(onDevice = 1), a.status())
    }

    @Test fun an_image_key_saved_while_onedrive_cannot_be_reached_goes_up_with_the_next_backup() = runBlocking {
        val a = joinedFixture()
        a.bill(a.stored(10))
        a.service.afterStep = { if (it == "image-key-local") drive.keyFileOffline = true }
        a.backUp()
        a.service.afterStep = {}
        val waiting = a.keys.progress()!!
        assertEquals(KeyOperation.CHANGE, waiting.operation)
        assertTrue(waiting.quiet)
        assertNull(KeyFile.parse(drive.keyFile!!.bytes).currentImageKeyId)
        assertTrue(drive.pools.isEmpty())
        drive.keyFileOffline = false
        a.backUp()
        assertNull(a.keys.progress())
        assertArrayEquals(waiting.file, drive.keyFile!!.bytes)
        assertEquals(1, drive.pool(a.pool()).pictures.size)
        assertFalse(a.service.observeChangeDropped().first())
    }

    @Test fun a_waiting_image_key_change_gives_way_to_the_users_change() = runBlocking {
        val a = joinedFixture()
        a.bill(a.stored(10))
        a.service.afterStep = { if (it == "image-key-local") drive.keyFileOffline = true }
        a.backUp()
        a.service.afterStep = {}
        assertTrue(a.keys.progress()!!.quiet)
        // Still offline: the user's change is saved to go up later instead of failing on the app's own change.
        a.service.changePassphrase(secrets.getString("passphrase").toCharArray(), second.toCharArray())
        assertEquals(false, a.keys.progress()?.quiet)
        drive.keyFileOffline = false
        a.service.resumePending()
        assertNull(a.keys.progress())
        val changed = KeyFile.parse(drive.keyFile!!.bytes)
        assertNull(changed.currentImageKeyId)
        Passphrase.derive(second.toCharArray(), changed.kdf).use { changed.openRoot(it).close() }
        assertFalse(a.service.observeChangeDropped().first())
        // The next backup adds the image key on top of the user's change.
        a.backUp()
        val file = KeyFile.parse(drive.keyFile!!.bytes)
        assertNotNull(file.currentImageKeyId)
        Passphrase.derive(second.toCharArray(), file.kdf).use { file.openRoot(it).close() }
        assertEquals(1, drive.pool(a.pool()).pictures.size)
    }

    @Test fun encrypted_pictures_come_back_opened_and_damaged_swapped_or_oversized_copies_are_refused() = runBlocking {
        val a = device()
        a.service.enable(first.toCharArray())
        val pictures = a.stored(10, 40, 70, 100)
        a.bill(pictures)
        a.backUp()
        val (good, damaged, swapped, large) = pictures.map { it.key }
        val original = a.store.file(good).readBytes()
        val pool = a.pool()
        val files = drive.pool(pool).pictures
        a.imageKey().use { key ->
            fun name(image: String) = pool.pictureName(key, image)
            val bytes = files.getValue(name(damaged))
            files[name(damaged)] = bytes.first.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } to bytes.second
            files[name(swapped)] = files.getValue(name(large))
            files[name(large)] = ByteArray(BillImageRules.MAX_BYTES + ImageKey.SEAL_OVERHEAD + 1) to bytes.second
        }
        assertEquals(4, a.store.clearDevice(null).removed)
        assertEquals(1, a.cloud.fetchImages(pictures.map { it.key }))
        assertArrayEquals(original, a.store.file(good).readBytes())
        // Refused copies are not taken for gone: OneDrive still holds something under their names.
        listOf(damaged, swapped, large).forEach {
            assertFalse(a.store.has(it))
            assertNotNull(a.db.bills().imageFile(it)!!.cloud_size)
        }
        // One no longer in OneDrive is missing.
        a.imageKey().use { files.remove(pool.pictureName(it, damaged)) }
        assertEquals(0, a.cloud.fetchImages(listOf(damaged)))
        assertNull(a.db.bills().imageFile(damaged)?.cloud_size)
        assertEquals(1, a.status().missing)
    }

    @Test fun a_plain_copy_not_moved_yet_serves_when_the_encrypted_one_is_gone_and_is_moved_later() = runBlocking {
        val a = device()
        val pictures = a.stored(10, 40)
        a.bill(pictures)
        a.backUp()
        assertEquals(2, drive.pictures.size)
        a.service.enable(first.toCharArray())
        // Sealed copies go up; the move to come has not started yet.
        a.cloud.migrationSteps = 0
        a.backUp()
        val pool = a.pool()
        assertEquals(2, drive.pool(pool).pictures.size)
        assertEquals(2, drive.pictures.size)
        assertTrue(a.db.bills().imageFiles().all { it.cloud_pool == pool.keyId.hex })
        a.imageKey().use { drive.pool(pool).pictures.remove(pool.pictureName(it, pictures[0].key)) }
        assertEquals(2, a.store.clearDevice(null).removed)
        assertEquals(2, a.cloud.fetchImages(pictures.map { it.key }))
        pictures.forEach { assertTrue(a.store.has(it.key)) }
        // The move seals the lost one again from this device's copy and empties the plain pool.
        a.cloud.migrationSteps = 200
        a.backUp()
        assertEquals(2, drive.pool(pool).pictures.size)
        assertTrue(drive.pictures.isEmpty())
    }

    @Test fun clean_up_keeps_what_a_recent_list_names_and_never_touches_pools_it_cannot_read() = runBlocking {
        val a = device()
        a.service.enable(first.toCharArray())
        val kept = a.stored(10)
        val dropped = a.stored(40)
        a.bill(kept)
        val droppedBill = a.bill(dropped)
        a.backUp()
        val pool = a.pool()
        val firstList = pool.listName(lastBackupId())
        // A pool of an image key this device does not hold, with an old file in it.
        val stranger = ImagePool.Encrypted(KeyId.generate())
        val strangerFile = "ab".repeat(32) + ".bin"
        drive.pool(stranger).pictures[strangerFile] = byteArrayOf(1) to "2026-01-01T00:00:00Z"
        a.deleteBill(droppedBill)
        drive.files.replaceAll { it.copy(trashed = true) }
        time.value += ImagePool.GRACE_MS + 60_000
        // Another device's list for a backup still on its way names the dropped picture.
        val elsewhere = UUID.randomUUID().toString()
        a.imageKey().use {
            drive.pool(pool).lists[pool.listName(elsewhere)] = pool.encodeList(it, elsewhere, setOf(dropped[0].key)) to stamp()
        }
        a.backUp()
        a.imageKey().use { key ->
            assertTrue(pool.pictureName(key, dropped[0].key) in drive.pool(pool).pictures)
        }
        assertFalse(firstList in drive.pool(pool).lists)
        assertTrue(pool.listName(elsewhere) in drive.pool(pool).lists)
        // Once that list is old and its backup never came, the picture and the list go.
        time.value += ImagePool.GRACE_MS + 60_000
        a.backUp()
        a.imageKey().use { key ->
            assertEquals(setOf(pool.pictureName(key, kept[0].key)), drive.pool(pool).pictures.keys)
        }
        assertFalse(pool.listName(elsewhere) in drive.pool(pool).lists)
        assertTrue(strangerFile in drive.pool(stranger).pictures)
    }

    /** Every picture in [images] is in the plain pool or the encrypted one, under its name there. */
    private fun Device.everywhere(images: Collection<String>, pool: ImagePool.Encrypted): Boolean =
        imageKey().use { key ->
            images.all {
                ImagePool.Plain.pictureName(it) in drive.pictures || pool.pictureName(key, it) in drive.pool(pool).pictures
            }
        }

    /** The picture id of [bytes], as the plain pool names it. */
    private fun idOf(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun turning_encryption_on_moves_plain_pictures_and_lists_into_the_encrypted_pool() = runBlocking {
        val a = device()
        val pictures = a.stored(10, 40, 70)
        a.bill(pictures)
        a.backUp()
        val plainBackup = lastBackupId()
        // An older app's backup and its picture, which never was on this device; and a plain copy that is damaged.
        val older = picture(200)
        val olderKey = idOf(older)
        drive.pictures[ImagePool.Plain.pictureName(olderKey)] = older to stamp()
        val damaged = "d".repeat(64)
        drive.pictures[ImagePool.Plain.pictureName(damaged)] = byteArrayOf(1, 2, 3) to stamp()
        val olderBackup = UUID.randomUUID().toString()
        drive.seedVerified(olderBackup, withList = false)
        drive.seedPlainList(olderBackup, setOf(olderKey, damaged), stamp())
        // Pictures cleared from this device come back from the plain pool to be moved.
        assertEquals(3, a.store.clearDevice(null).removed)
        a.service.enable(first.toCharArray())
        a.backUp()
        val pool = a.pool()
        // Only the damaged copy is left; the pool itself stays, with its notice.
        assertEquals(setOf(ImagePool.Plain.pictureName(damaged)), drive.pictures.keys)
        assertTrue(drive.pool(ImagePool.Plain).lists.isEmpty() && drive.noticeWritten)
        a.imageKey().use { key ->
            (pictures.map { it.key } + olderKey).forEach {
                assertTrue(pool.pictureName(key, it) in drive.pool(pool).pictures)
            }
            val lists = drive.pool(pool).lists
            assertEquals(pictures.map { it.key }.toSet(),
                pool.decodeList(key, lists.getValue(pool.listName(plainBackup)).first, plainBackup))
            assertEquals(setOf(olderKey, damaged),
                pool.decodeList(key, lists.getValue(pool.listName(olderBackup)).first, olderBackup))
        }
        val records = a.db.bills().imageFiles().filter { it.cloud_size != null }.associateBy { it.image_key }
        assertNull(records.getValue(damaged).cloud_pool)
        assertTrue((records - damaged).values.all { it.cloud_pool == pool.keyId.hex })
        // They open again from there.
        assertEquals(3, a.cloud.fetchImages(pictures.map { it.key }))
        // A picture an older app puts in the plain pool later moves at the next backup.
        val later = picture(230)
        val laterKey = idOf(later)
        drive.pictures[ImagePool.Plain.pictureName(laterKey)] = later to stamp()
        a.backUp()
        assertEquals(setOf(ImagePool.Plain.pictureName(damaged)), drive.pictures.keys)
        a.imageKey().use { key ->
            val sealed = drive.pool(pool).pictures.getValue(pool.pictureName(key, laterKey)).first
            assertArrayEquals(later, key.open(laterKey, sealed))
        }
    }

    @Test fun a_move_cut_short_goes_on_later_and_never_loses_or_resends_a_picture() = runBlocking {
        val a = device()
        val pictures = a.stored(10, 40, 70)
        a.bill(pictures)
        a.backUp()
        val keys = pictures.map { it.key }
        assertEquals(3, a.store.clearDevice(null).removed)
        a.service.enable(first.toCharArray())
        a.cloud.migrationUploads = 1
        // Cut short after the first sealed copy went up, before its plain copy was deleted.
        drive.beforeDelete = { pool, name ->
            if (pool == ImagePool.Plain && pool.isPicture(name)) throw DriveRequestException(503, false)
        }
        a.backUp()
        val pool = a.pool()
        assertEquals(3, drive.pictures.size)
        assertEquals(1, drive.pool(pool).pictures.size)
        assertTrue(a.everywhere(keys, pool))
        drive.beforeDelete = { _, _ -> }
        repeat(3) {
            a.backUp()
            assertTrue(a.everywhere(keys, pool))
        }
        assertTrue(drive.pictures.isEmpty())
        assertEquals(3, drive.pool(pool).pictures.size)
        // Three plain uploads, then each picture sealed once.
        assertEquals(6, drive.pictureUploads)
        assertEquals(3, a.cloud.fetchImages(keys))
    }

    @Test fun replacing_the_root_key_keeps_earlier_pictures_readable_here_and_elsewhere() = runBlocking {
        val a = device()
        a.service.enable(first.toCharArray())
        val before = a.stored(10)
        a.bill(before)
        a.backUp()
        val oldPool = a.pool()
        val sent = drive.pictureUploads
        a.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        val file = KeyFile.parse(drive.keyFile!!.bytes)
        val newPool = a.pool()
        assertEquals(listOf(oldPool.keyId, newPool.keyId), file.imageKeyIds)
        // Nothing is sent again, and the earlier picture stays in its pool.
        assertEquals(sent, drive.pictureUploads)
        val after = a.stored(40)
        a.bill(after)
        a.backUp()
        assertEquals(1, drive.pool(oldPool).pictures.size)
        assertEquals(1, drive.pool(newPool).pictures.size)
        val keys = (before + after).map { it.key }
        assertEquals(2, a.store.clearDevice(null).removed)
        assertEquals(2, a.cloud.fetchImages(keys))
        // Another device with the new passphrase reads both generations.
        val b = device()
        b.service.unlock(BackupUnlock.Passphrase(second.toCharArray()))
        assertEquals(2, b.cloud.fetchImages(keys))
    }

    @Test fun a_replacement_cut_short_at_any_step_leaves_pictures_readable() = runBlocking {
        for (point in listOf("rotate-local", "rotate-written", "rotate-switched")) {
            drive = PictureDrive { time.value }
            val a = device()
            a.service.enable(first.toCharArray())
            val before = a.stored(10)
            a.bill(before)
            a.backUp()
            val oldPool = a.pool()
            a.service.afterStep = { if (it == point) throw IllegalStateException("synthetic kill") }
            try {
                a.service.rotateRootKey(first.toCharArray(), second.toCharArray())
            } catch (_: IllegalStateException) {
            }
            a.service.afterStep = {}
            a.service.resumePending()
            a.backUp()
            assertNull(point, a.keys.progress())
            val file = KeyFile.parse(drive.keyFile!!.bytes)
            assertEquals(point, 2, file.imageKeyIds.size)
            assertEquals(point, oldPool.keyId, file.imageKeyIds.first())
            val after = a.stored(40)
            a.bill(after)
            a.backUp()
            assertEquals(point, 1, drive.pool(a.pool()).pictures.size)
            assertEquals(point, 2, a.store.clearDevice(null).removed)
            assertEquals(point, 2, a.cloud.fetchImages((before + after).map { it.key }))
        }
    }

    @Test fun a_root_key_replaced_while_no_folder_is_connected_keeps_its_image_keys() = runBlocking {
        val a = device()
        a.service.enable(first.toCharArray())
        val before = a.stored(10)
        a.bill(before)
        a.backUp()
        val oldPool = a.pool()
        a.cloud.disconnect()
        a.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        val local = a.keys.cache()!!.parsed()!!
        assertEquals(2, local.imageKeyIds.size)
        assertEquals(oldPool.keyId, local.imageKeyIds.first())
        a.cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        a.backUp()
        assertTrue(KeyFile.parse(drive.keyFile!!.bytes).sameAs(a.keys.cache()!!.parsed()!!))
        assertEquals(1, a.store.clearDevice(null).removed)
        assertEquals(1, a.cloud.fetchImages(before.map { it.key }))
    }

    /** A device with encryption on and [shades] pictures on a bill, backed up and then cleared from the device. */
    private suspend fun encryptedWithPictures(vararg shades: Int): Pair<Device, List<String>> {
        val a = device()
        a.service.enable(first.toCharArray())
        val pictures = a.stored(*shades)
        a.bill(pictures)
        a.backUp()
        assertEquals(shades.size, a.store.clearDevice(null).removed)
        return a to pictures.map { it.key }
    }

    @Test fun turning_encryption_off_moves_pictures_back_then_forgets_the_image_keys_and_the_pool() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40)
        val pool = a.pool()
        val encryptedBackup = lastBackupId()
        a.service.disable(first.toCharArray())
        assertFalse(a.keys.enabled)
        // The image keys outlive the root key until the pictures are back.
        assertEquals(setOf(pool.keyId), a.keys.retiredIds())
        assertNull(a.keys.root())
        a.backUp()
        assertEquals(keys.map { ImagePool.Plain.pictureName(it) }.toSet(), drive.pictures.keys)
        assertEquals(keys.toSet(), drive.plainList(encryptedBackup))
        assertFalse(pool.path in drive.pools)
        assertTrue(a.keys.retiredIds().isEmpty())
        assertTrue(a.db.bills().imageFiles().all { it.cloud_pool == null && it.cloud_size != null })
        assertEquals(2, a.cloud.fetchImages(keys))
        // A picture added once encryption is off goes up as it is, under its plain name; no encrypted pool comes back.
        val later = a.stored(70).single()
        a.bill(listOf(later))
        a.backUp()
        assertArrayEquals(a.store.file(later.key).readBytes(),
            drive.pictures.getValue(ImagePool.Plain.pictureName(later.key)).first)
        assertFalse(pool.path in drive.pools)
    }

    @Test fun a_move_back_spread_over_runs_keeps_the_image_keys_until_it_is_done() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40, 70)
        val pool = a.pool()
        a.service.disable(first.toCharArray())
        a.cloud.migrationUploads = 1
        // Cut short after a plain copy went up, before its encrypted one was deleted.
        drive.beforeDelete = { at, name ->
            if (at == pool && at.isPicture(name)) throw DriveRequestException(503, false)
        }
        a.backUp()
        drive.beforeDelete = { _, _ -> }
        assertEquals(1, drive.pictures.size)
        assertEquals(3, drive.pool(pool).pictures.size)
        // One more picture a run: the keys stay until the last one is back.
        repeat(2) {
            assertEquals(setOf(pool.keyId), a.keys.retiredIds())
            a.backUp()
        }
        assertEquals(3, drive.pictures.size)
        assertFalse(pool.path in drive.pools)
        assertTrue(a.keys.retiredIds().isEmpty())
        assertEquals(3, a.cloud.fetchImages(keys))
    }

    @Test fun a_device_that_follows_the_turning_off_reads_the_pictures_once_they_are_back() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40)
        val b = device()
        b.service.unlock(BackupUnlock.Passphrase(first.toCharArray()))
        a.service.disable(first.toCharArray())
        b.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_ELSEWHERE, b.cloud.observeState().first().pauseReason)
        b.service.disableHere(first.toCharArray())
        // Following keeps no image key: the device that turned it off moves the pictures.
        assertTrue(b.keys.retiredIds().isEmpty())
        assertEquals(0, b.cloud.fetchImages(keys))
        a.backUp()
        assertEquals(2, b.cloud.fetchImages(keys))
    }

    @Test fun turning_encryption_on_again_during_the_move_back_loses_no_picture() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40, 70)
        val old = a.pool()
        a.service.disable(first.toCharArray())
        a.cloud.migrationUploads = 1
        a.backUp()
        assertEquals(1, drive.pictures.size)
        a.service.reenable(BackupUnlock.Passphrase(first.toCharArray()))
        a.cloud.migrationUploads = 50
        a.backUp()
        // The old generation is the key file's again; the picture moved back goes to the new one.
        val file = KeyFile.parse(drive.keyFile!!.bytes)
        assertEquals(old.keyId, file.imageKeyIds.first())
        assertTrue(a.keys.retiredIds().isEmpty())
        assertTrue(drive.pictures.isEmpty())
        assertEquals(2, drive.pool(old).pictures.size)
        assertEquals(1, drive.pool(a.pool()).pictures.size)
        assertEquals(3, a.cloud.fetchImages(keys))
    }

    @Test fun another_device_that_keeps_encrypting_during_the_move_back_loses_no_picture() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40, 70)
        val b = device()
        b.service.unlock(BackupUnlock.Passphrase(first.toCharArray()))
        a.service.disable(first.toCharArray())
        a.cloud.migrationUploads = 1
        a.backUp()
        b.cloud.manualBackup()
        b.service.keepEncrypting(first.toCharArray())
        b.backUp()
        // That device holds no picture, so it leaves them where they are: one plain, two in the old generation,
        // which is the key file's own again.
        assertEquals(1, drive.pictures.size)
        assertEquals(3, b.cloud.fetchImages(keys))
        // This device waits for the passphrase, then moves the plain one into the new generation.
        a.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, a.cloud.observeState().first().pauseReason)
        a.service.unlock(BackupUnlock.Passphrase(first.toCharArray()))
        a.backUp()
        assertTrue(drive.pictures.isEmpty())
        assertTrue(a.keys.retiredIds().isEmpty())
        assertEquals(3, a.cloud.fetchImages(keys))
    }

    @Test fun pictures_left_to_move_are_counted_each_way_kept_over_a_restart_and_forgotten_on_disconnect() =
        runBlocking {
        val a = device()
        a.bill(a.stored(10, 40, 70))
        a.backUp()
        assertEquals(3, a.store.clearDevice(null).removed)
        assertEquals(0, a.status().toMove)
        a.service.enable(first.toCharArray())
        a.cloud.migrationUploads = 2
        a.backUp()
        a.status().let {
            assertEquals(1, it.toMove)
            assertEquals(CloudImageMove.ENCRYPT, it.move)
            assertNull(it.moving)
            // Shown only while the encryption setting still matches the way they move.
            assertEquals(1, it.toMoveFor(BackupEncryptionState.On(0)))
            assertEquals(0, it.toMoveFor(BackupEncryptionState.Off))
        }
        // Read again when the app starts.
        Device().status().let {
            assertEquals(1, it.toMove)
            assertEquals(CloudImageMove.ENCRYPT, it.move)
        }
        a.backUp()
        assertEquals(0, a.status().toMove)
        assertNull(a.status().move)
        a.service.disable(first.toCharArray())
        a.backUp()
        a.status().let {
            assertEquals(1, it.toMove)
            assertEquals(CloudImageMove.DECRYPT, it.move)
            assertEquals(1, it.toMoveFor(BackupEncryptionState.Off))
        }
        a.cloud.disconnect()
        assertEquals(0, a.status().toMove)
        assertEquals(0, Device().status().toMove)
    }

    @Test fun a_move_shows_from_its_lists_on_and_one_stopped_half_way_keeps_its_count_for_the_next_start() =
        runBlocking {
        val a = device()
        a.bill(a.stored(10, 40, 70))
        a.backUp()
        assertEquals(3, a.store.clearDevice(null).removed)
        a.service.enable(first.toCharArray())
        val seen = mutableListOf<CloudImageStatus>()
        var pictures = 0
        drive.beforeDelete = { at, name ->
            if (at == ImagePool.Plain && at.backupOf(name) != null) {
                // The lists move first, and the move already shows then, with all it has to move.
                seen += runBlocking { a.status() }
            } else if (at == ImagePool.Plain && ++pictures == 2) {
                seen += runBlocking { a.status() }
                // Stopped half way, as when the system ends the work or the app.
                throw CancellationException("stopped")
            }
        }
        assertTrue(runCatching { a.cloud.manualBackup() }.exceptionOrNull() is CancellationException)
        drive.beforeDelete = { _, _ -> }
        assertEquals(2, pictures)
        assertEquals(2, seen.size)
        seen.first().let {
            assertEquals(0 to 3, it.moving)
            assertEquals(3, it.toMove)
            assertEquals(CloudImageMove.ENCRYPT, it.move)
            assertTrue(it.checking)
        }
        // A stopped run no longer holds the backup button.
        assertFalse(a.status().checking)
        seen.last().let {
            assertEquals(1 to 3, it.moving)
            assertEquals(2, it.toMove)
        }
        // Kept as the move went, not only when a run ends: the app started again knows what is left.
        Device().status().let {
            assertEquals(2, it.toMove)
            assertEquals(CloudImageMove.ENCRYPT, it.move)
        }
        a.backUp()
        assertEquals(0, a.status().toMove)
        assertTrue(drive.pictures.isEmpty())
        assertEquals(3, drive.pool(a.pool()).pictures.size)
    }

    @Test fun turning_encryption_off_offline_moves_the_pictures_back_once_onedrive_is_reached() = runBlocking {
        val (a, keys) = encryptedWithPictures(10)
        val pool = a.pool()
        drive.keyFileOffline = true
        a.service.disable(first.toCharArray())
        assertEquals(KeyOperation.DISABLE, a.keys.progress()?.operation)
        assertTrue(a.keys.retiredIds().isEmpty())
        drive.keyFileOffline = false
        a.service.resumePending()
        assertFalse(a.keys.enabled)
        assertEquals(setOf(pool.keyId), a.keys.retiredIds())
        a.backUp()
        assertEquals(1, drive.pictures.size)
        assertTrue(a.keys.retiredIds().isEmpty())
        assertEquals(1, a.cloud.fetchImages(keys))
    }

    @Test fun turning_encryption_off_waits_while_its_image_keys_cannot_be_kept_and_loses_none() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40)
        val pool = a.pool()
        a.records.failWrites = IllegalStateException("synthetic keystore failure")
        a.records.failWritesOnly = "retired-image-keys"
        val error = runCatching { a.service.disable(first.toCharArray()) }.exceptionOrNull()
        assertEquals(EncryptionError.KEY_STORE_UNAVAILABLE, (error as EncryptionException).error)
        // Nothing went here: the root key stays, and the step is left to finish.
        assertTrue(a.keys.enabled)
        assertNotNull(a.keys.root()?.also { it.close() })
        assertEquals(KeyOperation.DISABLE, a.keys.progress()?.operation)
        a.records.failWrites = null
        a.service.resumePending()
        assertFalse(a.keys.enabled)
        assertEquals(setOf(pool.keyId), a.keys.retiredIds())
        a.backUp()
        assertEquals(2, drive.pictures.size)
        assertEquals(2, a.cloud.fetchImages(keys))
    }

    @Test fun turning_encryption_off_cut_short_after_the_settings_went_keeps_the_image_keys() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40)
        val pool = a.pool()
        // The process ends while the records go, after the settings were cleared.
        a.records.failDeletes = IllegalStateException("synthetic process end")
        a.records.failDeletesOnly = "root"
        val error = runCatching { a.service.disable(first.toCharArray()) }.exceptionOrNull()
        assertEquals(EncryptionError.KEY_STORE_UNAVAILABLE, (error as EncryptionException).error)
        a.records.failDeletes = null
        // Read again as when the app starts: off, with the image keys kept for this folder and no step left over.
        val restarted = BackupKeyStore.create(context, a.keyName, a.keyName)
        assertFalse(restarted.enabled)
        assertFalse(restarted.rootLost())
        assertNull(restarted.progress())
        assertEquals(setOf(pool.keyId), restarted.retiredIds())
        // The turned-off file was not marked as checked yet, so backups wait for one confirmation, then go on.
        a.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_UNCONFIRMED, a.cloud.observeState().first().pauseReason)
        a.service.confirmDisabled(BackupUnlock.Passphrase(first.toCharArray()))
        a.backUp()
        assertEquals(BackupPauseReason.NONE, a.cloud.observeState().first().pauseReason)
        assertEquals(2, drive.pictures.size)
        assertFalse(pool.path in drive.pools)
        assertEquals(2, a.cloud.fetchImages(keys))
    }

    @Test fun image_keys_kept_from_turning_off_are_never_cleared_away_unread() = runBlocking {
        val (a, _) = encryptedWithPictures(10)
        val pool = a.pool()
        a.service.disable(first.toCharArray())
        assertEquals(setOf(pool.keyId), a.keys.retiredIds())
        a.records.failOnly = "retired-image-keys"
        a.records.failReads = IllegalStateException("synthetic busy keystore")
        assertTrue(runCatching { a.keys.clear() }.isFailure)
        a.records.failReads = null
        assertEquals(setOf(pool.keyId), a.keys.retiredIds())
        // Keys that can never be read again are nothing to keep.
        a.records.failReads = RecordLostException()
        a.keys.clear()
        a.records.failReads = null
        assertTrue(a.keys.retiredIds().isEmpty())
    }

    @Test fun turning_encryption_on_with_a_new_passphrase_during_the_move_back_keeps_pictures_readable_everywhere() =
        runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40, 70)
        val old = a.pool()
        a.service.disable(first.toCharArray())
        a.cloud.migrationUploads = 1
        a.backUp()
        assertEquals(1, drive.pictures.size)
        // A new key file takes the turned-off one's place, and the generation kept here goes into it.
        a.service.enable(second.toCharArray(), replaceDisabled = true)
        assertEquals(old.keyId, KeyFile.parse(drive.keyFile!!.bytes).imageKeyIds.first())
        a.cloud.migrationUploads = 50
        a.backUp()
        assertTrue(a.keys.retiredIds().isEmpty())
        assertTrue(drive.pictures.isEmpty())
        assertEquals(2, drive.pool(old).pictures.size)
        assertEquals(1, drive.pool(a.pool()).pictures.size)
        // A device that joins with the new passphrase reads them all, the old generation's too.
        val b = device()
        b.service.unlock(BackupUnlock.Passphrase(second.toCharArray()))
        assertEquals(3, b.cloud.fetchImages(keys))
    }

    @Test fun a_move_back_over_several_runs_also_moves_pictures_only_another_devices_backup_names() = runBlocking {
        val (a, _) = encryptedWithPictures(10)
        val pool = a.pool()
        val b = device()
        b.service.unlock(BackupUnlock.Passphrase(first.toCharArray()))
        val theirs = b.stored(40, 70, 100)
        b.bill(theirs)
        b.backUp()
        assertEquals(4, drive.pool(pool).pictures.size)
        a.service.disable(first.toCharArray())
        a.cloud.migrationUploads = 1
        // The first run moves the lists; after it, only the moved lists tell the other device's pictures.
        repeat(4) { a.backUp() }
        assertEquals(4, drive.pictures.size)
        assertFalse(pool.path in drive.pools)
        assertTrue(a.keys.retiredIds().isEmpty())
        assertEquals(0, a.status().toMove)
        assertEquals(3, a.cloud.fetchImages(theirs.map { it.key }))
    }

    @Test fun a_connection_ended_during_a_move_leaves_no_count_behind() = runBlocking {
        val (a, _) = encryptedWithPictures(10, 40, 70)
        val pool = a.pool()
        a.service.disable(first.toCharArray())
        var once = true
        drive.beforeDelete = { at, name ->
            if (once && at == pool && at.isPicture(name)) {
                once = false
                runBlocking { a.cloud.disconnect() }
            }
        }
        a.cloud.manualBackup()
        drive.beforeDelete = { _, _ -> }
        assertFalse(once)
        assertEquals(0, a.status().toMove)
        assertNull(a.status().move)
        assertEquals(0, Device().status().toMove)
    }

    @Test fun a_picture_another_device_moved_first_does_not_stop_the_move() = runBlocking {
        val (a, keys) = encryptedWithPictures(10, 40, 70)
        val pool = a.pool()
        a.service.disable(first.toCharArray())
        drive.missingDeleteFails = true
        var once = true
        drive.beforeDelete = { at, name ->
            if (once && at == pool && at.isPicture(name)) {
                once = false
                drive.pool(pool).pictures.remove(name)
            }
        }
        a.backUp()
        assertFalse(once)
        assertEquals(3, drive.pictures.size)
        assertFalse(pool.path in drive.pools)
        assertEquals(3, a.cloud.fetchImages(keys))
    }
}
