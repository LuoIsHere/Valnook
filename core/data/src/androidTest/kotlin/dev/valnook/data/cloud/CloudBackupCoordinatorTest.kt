package dev.valnook.data.cloud

import dev.valnook.data.testBuild
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.BackupContainer
import dev.valnook.crypto.ContainerKind
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.CachedKeyFile
import dev.valnook.data.encryption.RestoredKeys
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.portability.RestoreKeyChange
import dev.valnook.data.database.DATABASE_SCHEMA_VERSION
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.domain.cloud.*
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CloudBackupCoordinatorTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var database: ValnookDatabase
    private lateinit var drive: FakeDrive
    private lateinit var scheduler: FakeScheduler
    private lateinit var network: MutableNetwork
    private lateinit var coordinator: CloudBackupCoordinator
    private val networkClock = MutableNetworkClock(Instant.parse("2026-10-03T06:00:00Z").toEpochMilli())

    @Before fun prepare() {
        database = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        drive = FakeDrive()
        scheduler = FakeScheduler()
        network = MutableNetwork(true)
        val portability = RoomPortabilityEngine(context, database,
            Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
            testBuild())
        coordinator = CloudBackupCoordinator(context, database, portability,
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive,
            scheduler, networkClock, network)
    }

    @After fun close() {
        database.close()
        otherDatabases.forEach { it.close() }
        keyNames.forEach { name ->
            BackupKeyStore.create(context, name, name).clear()
            File(context.noBackupFilesDir, name).deleteRecursively()
            context.deleteSharedPreferences(name)
        }
    }

    // Backup encryption. Cheap key derivation and made-up secrets only.
    private val keyNames = mutableListOf<String>()
    private val otherDatabases = mutableListOf<ValnookDatabase>()
    private val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16) { 3 })
    private val passphrase = "Synthetic cloud pass, 1"
    private val clock = Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC)
    private val build = testBuild()

    private class DeviceKey(val store: BackupKeyStore, val root: RootKey, val keyId: KeyId,
        val wallet: WalletKeyPair, val file: KeyFile)

    private fun keyStore(): BackupKeyStore {
        val name = "cloud-key-test-${java.util.UUID.randomUUID()}"
        keyNames += name
        return BackupKeyStore.create(context, name, name)
    }

    private fun newKeyFile(root: RootKey, keyId: KeyId, wallet: WalletKeyPair, secret: String = passphrase) =
        Passphrase.derive(secret.toCharArray(), kdf).use {
            KeyFile.create(root, keyId, kdf, it, RecoveryKey.generate(), wallet)
        }

    /** A device with encryption on; [uploaded] is whether its key file reached the cloud already. */
    private fun deviceKey(uploaded: Boolean = false, root: RootKey = RootKey.generate(),
        keyId: KeyId = KeyId.generate()): DeviceKey {
        val wallet = WalletKeyPair.generate()
        val file = newKeyFile(root, keyId, wallet)
        val store = keyStore()
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), null, uploaded), 1L)
        return DeviceKey(store, root, keyId, wallet, file)
    }

    private fun otherDatabase() = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
        .addCallback(ValnookDatabase.seed).build().also { otherDatabases += it }

    private fun engineFor(db: ValnookDatabase, keys: BackupKeyStore?) =
        RoomPortabilityEngine(context, db, clock, build, keys = keys)

    private fun coordinatorFor(keys: BackupKeyStore?, db: ValnookDatabase = database) = CloudBackupCoordinator(context,
        db, engineFor(db, keys), CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive,
        scheduler, networkClock, network, keys = keys)

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    @Test fun an_encrypted_backup_uploads_with_its_key_file_and_checks_out() = runBlocking {
        val device = deviceKey()
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()

        val state = cloud.observeState().first()
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        // The key file went up first, once, and the cache now says so.
        assertArrayEquals(device.file.encode(), drive.keyFile!!.bytes)
        assertTrue(device.store.cache()!!.uploaded)
        val uploaded = drive.files.single()
        val bytes = drive.contents.getValue(uploaded.id)
        assertEquals(ContainerKind.ENCRYPTED, BackupContainer.sniff(bytes.copyOf(8)))
        // Every hash in the metadata is of the ciphertext; nothing describes the plaintext.
        assertEquals(sha256(bytes), uploaded.properties["archiveSha256"])
        assertEquals("2", uploaded.properties["formatVersion"])
        assertEquals("v1", uploaded.properties["encryption"])
        assertEquals(device.keyId.hex, uploaded.properties["keyId"])
        // Restorable here, while the format version keeps apps that only know version 1 away from it.
        assertTrue(state.backups.single().compatible)
        assertNotEquals(dev.valnook.data.portability.BackupContract.FORMAT_VERSION, state.backups.single().formatVersion)
        assertFalse(state.plainBackupsSinceEncryption)
    }

    @Test fun rotation_counts_encrypted_and_plain_backups_together() = runBlocking {
        (1..CLOUD_BACKUP_RETENTION_COUNT).forEach { drive.seedVerified(it) }
        val cloud = coordinatorFor(deviceKey().store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        assertEquals(listOf("old-1"), drive.trashedIds)
        assertEquals(CLOUD_BACKUP_RETENTION_COUNT, drive.files.count { !it.trashed })
        // Plain backups made after encryption was turned on here: some device still uploads in the clear.
        assertTrue(cloud.observeState().first().plainBackupsSinceEncryption)
    }

    @Test fun a_key_file_that_does_not_check_out_only_pauses() = runBlocking {
        val device = deviceKey(uploaded = true)
        val stranger = RootKey.generate()
        val cases = listOf(
            // "Turned off", but signed by another key under this device's key id.
            newKeyFile(stranger, device.keyId, WalletKeyPair.generate()).withStatus(KeyFileStatus.DISABLED, stranger)
                .encode() to BackupPauseReason.KEY_TAMPERED,
            // This device's file with its status edited.
            String(device.file.encode()).replace("\"active\"", "\"disabled\"").toByteArray()
                to BackupPauseReason.KEY_TAMPERED,
            "not a key file".toByteArray() to BackupPauseReason.KEY_TAMPERED,
            // Another root key altogether.
            newKeyFile(stranger, KeyId.generate(), WalletKeyPair.generate()).encode() to BackupPauseReason.KEY_REQUIRED,
            // Gone after this device uploaded it.
            null to BackupPauseReason.KEY_MISSING,
        )
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        for ((bytes, reason) in cases) {
            drive.keyFile = bytes?.let { RemoteKeyFileBlob(it, "synthetic") }
            cloud.manualBackup()
            assertEquals(reason, cloud.observeState().first().pauseReason)
            assertEquals(0, drive.uploadCalls)
            assertNull(scheduler.latest)
            // Nothing about this device's key changed.
            assertTrue(device.store.enabled)
            assertArrayEquals(device.root.copyBytes(), device.store.root()!!.copyBytes())
            assertTrue(device.store.cache()!!.parsed()!!.sameAs(device.file))
        }
        // The real file back: the next run backs up again and the pause ends.
        drive.keyFile = RemoteKeyFileBlob(device.file.encode(), "synthetic")
        cloud.manualBackup()
        assertEquals(BackupPauseReason.NONE, cloud.observeState().first().pauseReason)
        assertEquals(1, drive.uploadCalls)
    }

    @Test fun a_device_without_the_key_pauses_when_another_turns_encryption_on() = runBlocking {
        val other = RootKey.generate()
        drive.keyFile = RemoteKeyFileBlob(newKeyFile(other, KeyId.generate(), WalletKeyPair.generate()).encode(), "k1")
        val cloud = coordinatorFor(keyStore())
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, cloud.observeState().first().pauseReason)
        assertEquals(0, drive.uploadCalls)
    }

    @Test fun a_plain_backup_is_withdrawn_when_another_device_turns_encryption_on_meanwhile() = runBlocking {
        val cloud = coordinatorFor(keyStore())
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        drive.afterFirstUploadGate = {
            drive.afterFirstUploadGate = null
            val other = RootKey.generate()
            drive.keyFile = RemoteKeyFileBlob(newKeyFile(other, KeyId.generate(), WalletKeyPair.generate()).encode(),
                "k1")
        }
        cloud.manualBackup()
        val state = cloud.observeState().first()
        assertEquals(1, drive.uploadCalls)
        assertTrue(drive.files.single().trashed)
        assertTrue(state.backups.isEmpty())
        assertEquals(BackupPauseReason.KEY_REQUIRED, state.pauseReason)
        assertEquals(BackupAttemptState.CANCELLED.name, database.cloudBackup().latestAttempt()!!.state)
    }

    @Test fun a_withdrawal_that_could_not_be_checked_is_done_by_the_next_run() = runBlocking {
        val cloud = coordinatorFor(keyStore())
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        drive.afterFirstUploadGate = {
            drive.afterFirstUploadGate = null
            val other = RootKey.generate()
            drive.keyFile = RemoteKeyFileBlob(newKeyFile(other, KeyId.generate(), WalletKeyPair.generate()).encode(),
                "k1")
            drive.keyFileOffline = true
        }
        cloud.manualBackup()
        assertEquals(BackupAttemptState.UNKNOWN_RESULT, cloud.observeState().first().attemptState)
        assertFalse(drive.files.single().trashed)

        drive.keyFileOffline = false
        cloud.manualBackup()
        assertTrue(drive.files.single().trashed)
        assertEquals(1, drive.uploadCalls)
        assertEquals(BackupPauseReason.KEY_REQUIRED, cloud.observeState().first().pauseReason)
    }

    @Test fun a_backup_waits_for_a_key_change_instead_of_being_dropped() = runBlocking {
        connect()
        val holding = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val change = launch(kotlinx.coroutines.Dispatchers.IO) {
            coordinator.exclusive { holding.complete(Unit); release.await() }
        }
        holding.await()
        // Runs here until it waits for the lock, so the run is known to be queued, not yet to start.
        val run = launch(kotlinx.coroutines.Dispatchers.IO, kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            coordinator.runManual("synthetic-waiting")
        }
        assertTrue(run.isActive)
        // A second tap meanwhile ends at once instead of queueing another run.
        coordinator.runManual("synthetic-second-tap")
        assertEquals(0, drive.uploadCalls)
        release.complete(Unit)
        change.join(); run.join()
        assertEquals(1, drive.uploadCalls)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
    }

    @Test fun new_locks_from_another_device_are_taken_over() = runBlocking {
        val device = deviceKey(uploaded = true)
        val changed = Passphrase.derive("Synthetic cloud pass, 2".toCharArray(), kdf).use {
            device.file.withPassphrase(it, kdf, device.root, device.wallet)
        }
        drive.keyFile = RemoteKeyFileBlob(changed.encode(), "k2")
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        assertEquals(BackupAttemptState.SUCCEEDED, cloud.observeState().first().attemptState)
        assertTrue(device.store.cache()!!.parsed()!!.sameAs(changed))
        assertEquals("k2", device.store.cache()!!.eTag)
    }

    @Test fun an_archive_moved_under_another_backup_is_caught_before_restoring() = runBlocking {
        val cloud = coordinatorFor(deviceKey().store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup(); cloud.manualBackup()
        val (first, second) = drive.files.map { it.id }
        // The second archive under the first backup's metadata, with the size and hash edited to match.
        drive.contents[first] = drive.contents.getValue(second)
        val index = drive.files.indexOfFirst { it.id == first }
        drive.files[index] = drive.files[index].copy(size = drive.contents.getValue(first).size.toLong(),
            properties = drive.files[index].properties + ("archiveSha256" to sha256(drive.contents.getValue(first))))
        try {
            cloud.stageForRestore(first)
            fail("staged")
        } catch (error: CloudBackupException) {
            assertEquals(CloudBackupError.VERIFY_FAILED, error.error)
        }
        assertNotNull(cloud.stageForRestore(second).keyFile)
    }

    @Test fun a_cloud_restore_saves_the_key_or_asks_before_replacing_another() = runBlocking {
        val device = deviceKey()
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        val backup = drive.files.single().id

        for ((other, change) in listOf(keyStore() to RestoreKeyChange.SAVE,
            deviceKey().store to RestoreKeyChange.REPLACE)) {
            val download = cloud.stageForRestore(backup)
            val target = otherDatabase()
            val engine = engineFor(target, other)
            val staged = cloud.openStagedRestore(download.localId).use {
                engine.prepareRestore(it, download.fileName, BackupUnlock.Passphrase(passphrase.toCharArray()),
                    download.keyFile) {}
            }
            cloud.releaseStagedRestore(download.localId)
            try {
                assertEquals(change, engine.preview(staged).keyChange)
                engine.commitRestore(staged) {}
            } finally {
                engine.close(staged)
            }
            assertTrue(other.enabled)
            assertEquals(device.keyId, other.keyId)
            assertArrayEquals(device.root.copyBytes(), other.root()!!.copyBytes())
            assertNull(other.progress())
        }
    }

    @Test fun a_cloud_restore_does_not_offer_a_key_whose_file_is_older_than_the_one_taken_here() = runBlocking {
        val device = deviceKey()
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        val backup = drive.files.single().id
        // The key was replaced since: this device took the new key's file, one revision up. The folder still holds
        // the old file, as if it had been put back.
        val newRoot = RootKey.generate()
        val newKeyId = KeyId.generate()
        val newFile = Passphrase.derive(passphrase.toCharArray(), kdf).use {
            KeyFile.create(newRoot, newKeyId, kdf, it, RecoveryKey.generate(), WalletKeyPair.generate(),
                after = device.file)
        }
        device.store.turnOn(newRoot, newKeyId, CachedKeyFile(newFile.encode(), null, uploaded = true), 2L)
        assertEquals(device.file.revision + 1, device.store.lastTaken())

        val download = cloud.stageForRestore(backup)
        val engine = engineFor(otherDatabase(), device.store)
        val staged = cloud.openStagedRestore(download.localId).use {
            engine.prepareRestore(it, download.fileName, BackupUnlock.Passphrase(passphrase.toCharArray()),
                download.keyFile) {}
        }
        cloud.releaseStagedRestore(download.localId)
        try {
            assertEquals(RestoreKeyChange.NONE, engine.preview(staged).keyChange)
            engine.commitRestore(staged) {}
        } finally {
            engine.close(staged)
        }
        assertEquals(newKeyId, device.store.keyId)
        assertArrayEquals(newRoot.copyBytes(), device.store.root()!!.copyBytes())
        assertNull(device.store.progress())
    }

    @Test fun a_kill_between_restore_and_taking_over_the_key_is_settled_at_start() = runBlocking {
        val device = deviceKey()
        val cloud = coordinatorFor(device.store)
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.manualBackup()
        val download = cloud.stageForRestore(drive.files.single().id)
        val target = otherDatabase()
        val keys = keyStore()
        val engine = engineFor(target, keys)
        val staged = cloud.openStagedRestore(download.localId).use {
            engine.prepareRestore(it, download.fileName, BackupUnlock.Passphrase(passphrase.toCharArray()),
                download.keyFile) {}
        }
        try {
            suspend fun lastRestore() = target.audit().maintenanceState().last_restore_attempt_id
            // Killed before the restore committed: the waiting key is dropped at the next start.
            RestoredKeys.stage(keys, staged.restoredKey!!, lastRestore())
            coordinatorFor(keys, target).initialize()
            assertFalse(keys.enabled)
            assertNull(keys.progress())

            // Killed after the restore committed but before the key was applied: applied at the next start.
            RestoredKeys.stage(keys, staged.restoredKey!!, lastRestore())
            engine.commitRestore(staged.copy(restoredKey = null)) {}
            assertFalse(keys.enabled)
            val restarted = coordinatorFor(keys, target)
            restarted.initialize()
            assertTrue(keys.enabled)
            assertEquals(device.keyId, keys.keyId)

            // Its next backup needs no passphrase.
            restarted.connect(CloudAuthorizationGrant("synthetic-access-token"))
            restarted.manualBackup()
            assertEquals(BackupAttemptState.SUCCEEDED, restarted.observeState().first().attemptState)
            assertEquals(2, drive.uploadCalls)
        } finally {
            engine.close(staged)
        }
    }


    @Test fun connecting_reads_the_account_once() = runBlocking {
        connect()

        val state = coordinator.observeState().first()
        assertTrue(state.connected)
        assertEquals("synthetic-account", state.accountReference)
        assertEquals("Test account", state.accountDisplay)
        assertEquals(1, drive.currentUserCalls)
    }

    @Test fun drive_https_time_allows_backup_when_platform_network_clock_has_no_cache() = runBlocking {
        val portability = RoomPortabilityEngine(context, database,
            Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
            testBuild())
        val fallback = CloudBackupCoordinator(context, database, portability,
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive,
            scheduler, object : NetworkUtcClock {
                override suspend fun nowUtcMs(): Long? = null
            }, network)

        fallback.connect(CloudAuthorizationGrant("synthetic-access-token"))
        fallback.manualBackup()

        assertEquals(BackupAttemptState.SUCCEEDED, fallback.observeState().first().attemptState)
        assertEquals(1, drive.uploadCalls)
        assertTrue(drive.serverUtcCalls >= 2)
    }

    @Test fun validation_then_shared_rotation_keeps_latest_five_and_only_trashes_oldest() = runBlocking {
        connect()
        repeat(5) { drive.seedVerified(it + 1) }

        coordinator.manualBackup()

        val active = drive.files.filterNot { it.trashed }
            .filter { it.properties["verificationState"] == "verified" }
        assertEquals(5, active.size)
        assertTrue(drive.trashedIds.contains("old-1"))
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertTrue(drive.uploadedBytes > 0)
    }

    @Test fun successful_backup_lists_the_folder_once_and_shows_what_rotation_left() = runBlocking {
        connect()
        repeat(5) { drive.seedVerified(it + 1) }
        val before = drive.listCalls

        coordinator.manualBackup()

        // Six managed files in pages of two: one listing is three pages.
        assertEquals(3, drive.listCalls - before)
        val backups = coordinator.observeState().first().backups.map { it.fileId }
        assertEquals(5, backups.size)
        assertFalse("old-1" in backups)
        assertTrue("new-1" in backups)
    }

    @Test fun failed_verification_preserves_all_five_existing_restore_points() = runBlocking {
        connect()
        repeat(5) { drive.seedVerified(it + 1) }
        drive.corruptUploadChecksum = true

        coordinator.manualBackup()

        assertEquals(5, drive.files.count { !it.trashed && it.properties["verificationState"] == "verified" })
        assertTrue(drive.trashedIds.isEmpty())
        assertEquals(BackupAttemptState.FAILED, coordinator.observeState().first().attemptState)
        assertEquals(CloudBackupError.VERIFY_FAILED, coordinator.observeState().first().latestError)
    }

    @Test fun list_walks_every_page_and_keeps_incompatible_backup_visible() = runBlocking {
        connect()
        repeat(7) { drive.seedVerified(it + 1, databaseSchema = if (it == 6) 999 else 10) }

        coordinator.refresh()

        val backups = coordinator.observeState().first().backups
        assertEquals(7, backups.size)
        assertFalse(backups.first { it.databaseSchemaVersion == 999 }.compatible)
        assertTrue(drive.listCalls >= 4)
    }

    @Test fun offline_due_cycle_waits_without_claiming_an_attempt() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        network.connected = false

        val shouldRetry = coordinator.executeScheduled(
            scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        assertTrue(shouldRetry)
        assertEquals(BackupAttemptState.WAITING_NETWORK, coordinator.observeState().first().attemptState)
        assertNull(database.cloudBackup().latestAttempt())
        assertEquals(0, drive.uploadCalls)
    }

    @Test fun due_cycle_that_cannot_get_access_waits_and_says_why() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        // The token refresh fails on a network blip after the schedule was set.
        val offline = CloudBackupCoordinator(context, database,
            RoomPortabilityEngine(context, database, Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
                testBuild()),
            CloudAccessProvider { CloudAccessResult.Unavailable }, drive, scheduler, networkClock, network)

        val shouldRetry = offline.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        assertTrue(shouldRetry)
        val state = offline.observeState().first()
        assertEquals(BackupAttemptState.WAITING_NETWORK, state.attemptState)
        assertEquals(CloudBackupError.AUTH_FAILED, state.latestError)
        assertEquals(0, drive.uploadCalls)
    }

    @Test fun edit_after_scheduling_still_backs_up_when_due() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        // Every recorded write advances the data generation, as AuditRecorder does.
        database.audit().advanceGeneration(networkClock.value)

        val shouldRetry = coordinator.executeScheduled(
            scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        val state = coordinator.observeState().first()
        val next = scheduler.latest
        assertEquals("due cycle uploaded (retry=$shouldRetry, state=${state.attemptState}, " +
            "next cycle=${next?.cycleId == scheduled.cycleId}/${next?.data})", 1, drive.uploadCalls)
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
    }

    @Test fun waiting_cycle_backs_up_once_network_returns_after_an_edit() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        network.connected = false
        assertTrue(coordinator.executeScheduled(
            scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule))
        database.audit().advanceGeneration(networkClock.value)
        network.connected = true

        // WorkManager retries the same request, with the generations captured when it was scheduled.
        val shouldRetry = coordinator.executeScheduled(
            scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        val state = coordinator.observeState().first()
        assertEquals("retried cycle uploaded (retry=$shouldRetry, state=${state.attemptState})",
            1, drive.uploadCalls)
        assertFalse(shouldRetry)
    }

    @Test fun edit_during_automatic_upload_still_finishes_the_backup() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        drive.afterFirstUploadGate = {
            drive.afterFirstUploadGate = null
            database.audit().advanceGeneration(networkClock.value)
        }

        coordinator.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        // The archive is a snapshot taken before the edit, so it is still a valid restore point.
        val state = coordinator.observeState().first()
        val next = scheduler.latest
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        assertEquals("verified", drive.files.single().properties["verificationState"])
        assertTrue("a new cycle is scheduled", next != null && next.cycleId != scheduled.cycleId)
    }

    @Test fun schedule_change_during_upload_cancels_without_leaving_progress_on_screen() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val scheduled = scheduler.latest!!
        drive.afterFirstUploadGate = {
            drive.afterFirstUploadGate = null
            coordinator.setIntervalHours(12)
        }

        coordinator.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)

        val state = coordinator.observeState().first()
        assertEquals(BackupAttemptState.CANCELLED, state.attemptState)
        assertEquals(BackupAttemptState.CANCELLED.name, database.cloudBackup().latestAttempt()!!.state)
        // The interval change owns the schedule now.
        val next = scheduler.latest!!
        assertNotEquals(scheduled.cycleId, next.cycleId)
        assertEquals(12 * 3_600_000L, next.due - next.reference)
    }

    @Test fun schedule_change_during_a_manual_upload_lets_it_finish() = runBlocking {
        connect()
        drive.afterFirstUploadGate = {
            drive.afterFirstUploadGate = null
            coordinator.setAutomatic(true)
        }

        coordinator.manualBackup()

        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertEquals("verified", drive.files.single().properties["verificationState"])
        assertNotNull("automatic backups stay on", scheduler.latest)
    }

    @Test fun a_key_file_that_cannot_be_read_just_now_makes_a_due_cycle_wait() = runBlocking {
        val cloud = coordinatorFor(keyStore())
        cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        cloud.setAutomatic(true)
        val scheduled = scheduler.latest!!
        drive.failKeyReads = 1

        val shouldRetry = cloud.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection,
            scheduled.schedule)

        assertTrue(shouldRetry)
        assertEquals(BackupAttemptState.WAITING_NETWORK, cloud.observeState().first().attemptState)
        assertEquals(0, drive.uploadCalls)
    }

    @Test fun restore_marker_forces_persistent_pause_and_cancels_schedule() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        database.audit().recordRestoreCommit("synthetic-restore", "0".repeat(64), networkClock.value)

        coordinator.initialize()

        val state = coordinator.observeState().first()
        assertEquals(BackupPauseReason.AFTER_RESTORE, state.pauseReason)
        assertNull(state.nextDueAtUtc)
        assertTrue(scheduler.cancelCalls > 0)
    }

    @Test fun resumed_restore_marker_does_not_pause_again_on_reinitialize() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        database.audit().recordRestoreCommit("synthetic-restore", "0".repeat(64), networkClock.value)
        coordinator.initialize()

        coordinator.resumeAfterRestore()
        val resumedDue = coordinator.observeState().first().nextDueAtUtc
        coordinator.initialize()

        val state = coordinator.observeState().first()
        assertEquals(BackupPauseReason.NONE, state.pauseReason)
        assertNotNull(resumedDue)
        assertEquals(resumedDue, state.nextDueAtUtc)
        assertNotNull(scheduler.latest)
    }

    @Test fun unknown_upload_is_reconciled_without_uploading_a_duplicate() = runBlocking {
        connect()
        drive.failAfterUploadWithUnknownOutcome = true

        coordinator.manualBackup()

        val unknown = database.cloudBackup().latestAttempt()!!
        assertEquals(BackupAttemptState.UNKNOWN_RESULT.name, unknown.state)
        // The plain archive is not kept: reconciling only checks the remote copy.
        assertFalse(File(unknown.local_archive_path!!).exists())
        assertEquals(1, drive.uploadCalls)

        drive.failAfterUploadWithUnknownOutcome = false
        coordinator.manualBackup()

        val reconciled = database.cloudBackup().latestAttempt()!!
        assertEquals(BackupAttemptState.SUCCEEDED.name, reconciled.state)
        assertEquals(1, drive.uploadCalls)
        assertEquals("verified", drive.files.single().properties["verificationState"])
        assertFalse(File(unknown.local_archive_path).exists())
    }

    @Test fun a_check_cut_short_after_the_upload_is_reconciled_not_left_unverified() = runBlocking {
        connect()
        // A plain archive left by an earlier killed cycle.
        val left = File(File(context.cacheDir, "valnook-cloud"), "attempt-left-behind").apply { mkdirs() }
        File(left, "archive.val_backup").writeText("synthetic")
        drive.failDownload = DriveRequestException(503, false)

        coordinator.manualBackup()

        assertEquals(BackupAttemptState.UNKNOWN_RESULT.name, database.cloudBackup().latestAttempt()!!.state)
        assertTrue(drive.trashedIds.isEmpty())
        assertFalse(left.exists())
        assertEquals(1, drive.uploadCalls)

        drive.failDownload = null
        coordinator.manualBackup()

        assertEquals(BackupAttemptState.SUCCEEDED.name, database.cloudBackup().latestAttempt()!!.state)
        assertEquals(1, drive.uploadCalls)
        assertEquals("verified", drive.files.single().properties["verificationState"])
    }

    @Test fun a_manual_backup_cancelled_mid_upload_does_not_stay_in_progress() = runBlocking {
        connect()
        val uploading = kotlinx.coroutines.CompletableDeferred<Unit>()
        drive.afterFirstUploadGate = { uploading.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        // Leaving the backup page cancels the job that started it.
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { coordinator.manualBackup() }
        uploading.await()
        job.cancel(); job.join()
        assertEquals(BackupAttemptState.CANCELLED, coordinator.observeState().first().attemptState)
        // The attempt is left for the next cycle to reconcile.
        assertEquals(BackupAttemptState.UPLOADING.name, database.cloudBackup().latestAttempt()!!.state)
    }

    @Test fun a_manual_backup_handed_to_background_work_runs_there_once() = runBlocking {
        connect()
        scheduler.takesManual = true
        coordinator.manualBackup()
        val cycle = scheduler.manual.single()
        assertNull("nothing ran in the caller", database.cloudBackup().latestAttempt())

        val uploading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        drive.afterFirstUploadGate = { uploading.complete(Unit); release.await() }
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { coordinator.runManual(cycle) }
        uploading.await()
        // A second tap's work while the first runs ends at once.
        coordinator.runManual("synthetic-second-tap")
        release.complete(Unit); job.join()
        assertEquals(1, drive.files.size)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
    }

    @Test fun a_manual_backup_shows_connecting_until_its_run_shows_more() = runBlocking {
        connect()
        scheduler.takesManual = true
        coordinator.manualBackup()
        // At once, before the background work starts.
        assertEquals(BackupAttemptState.CONNECTING, coordinator.observeState().first().attemptState)
        val first = scheduler.manual.single()
        coordinator.runManual(first)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)

        coordinator.manualBackup()
        assertEquals(BackupAttemptState.CONNECTING, coordinator.observeState().first().attemptState)
        // A run with nothing left to do (its cycle already ended) puts the last result back.
        coordinator.runManual(first)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
    }

    @Test fun a_manual_backup_background_work_stopped_mid_upload_finishes_when_run_again() = runBlocking {
        connect()
        scheduler.takesManual = true
        coordinator.manualBackup()
        val cycle = scheduler.manual.single()
        val uploading = kotlinx.coroutines.CompletableDeferred<Unit>()
        drive.afterFirstUploadGate = { uploading.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        // WorkManager stops the work when the network goes, and runs it again, same cycle, when it is back.
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { coordinator.runManual(cycle) }
        uploading.await()
        job.cancel(); job.join()
        drive.afterFirstUploadGate = null
        coordinator.runManual(cycle)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        assertEquals(BackupAttemptState.SUCCEEDED.name, database.cloudBackup().latestAttempt()!!.state)
        assertEquals("verified", drive.files.single().properties["verificationState"])
        // Run once more after it finished (a kill before WorkManager saw the end), it backs up nothing twice.
        val uploads = drive.uploadCalls
        coordinator.runManual(cycle)
        assertEquals(uploads, drive.uploadCalls)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
        // A plain copy withdrawn for the key file (cancelled, no error) ends no cycle: run again, it backs up.
        database.cloudBackup().saveAttempt(database.cloudBackup().latestAttempt()!!.copy(
            state = BackupAttemptState.CANCELLED.name, error = null))
        coordinator.runManual(cycle)
        assertEquals(uploads + 1, drive.uploadCalls)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
    }

    @Test fun a_backup_a_killed_process_left_in_progress_shows_cancelled_and_starts_again_on_a_tap() = runBlocking {
        connect()
        scheduler.takesManual = true
        val dao = database.cloudBackup()
        dao.saveState(dao.state().copy(attempt_state = BackupAttemptState.UPLOADING.name))
        // The next start: nothing runs in this process, so the backup is not shown going on for minutes.
        coordinator.initialize()
        assertEquals(BackupAttemptState.CANCELLED, coordinator.observeState().first().attemptState)
        // The work the killed process left still waits for the system; a tap replaces it to start now.
        coordinator.manualBackup()
        assertEquals(1, scheduler.replaced)
    }

    @Test fun offline_a_manual_backup_waits_for_the_network_without_background_work() = runBlocking {
        connect()
        scheduler.takesManual = true
        network.connected = false
        coordinator.manualBackup()
        assertTrue(scheduler.manual.isEmpty())
        assertEquals(BackupAttemptState.WAITING_NETWORK, coordinator.observeState().first().attemptState)
    }

    @Test fun disconnect_during_upload_prevents_old_cycle_from_overwriting_disconnected_state() = runBlocking {
        connect()
        drive.afterFirstUploadGate = { coordinator.disconnect() }

        coordinator.manualBackup()

        val state = coordinator.observeState().first()
        assertFalse(state.connected)
        assertFalse(state.automaticEnabled)
        assertEquals(BackupAttemptState.CANCELLED,
            database.cloudBackup().latestAttempt()?.state?.let { BackupAttemptState.valueOf(it) })
        assertNull(state.pendingBannerEventId)
    }

    @Test fun enabling_automatic_does_not_clear_restore_pause() = runBlocking {
        connect()
        database.audit().recordRestoreCommit("synthetic-restore", "0".repeat(64), networkClock.value)
        coordinator.initialize()

        coordinator.setAutomatic(true)

        val state = coordinator.observeState().first()
        assertTrue(state.automaticEnabled)
        assertEquals(BackupPauseReason.AFTER_RESTORE, state.pauseReason)
        assertNull(state.nextDueAtUtc)
        assertNull(scheduler.latest)
    }

    @Test fun manual_backup_is_allowed_while_restore_pause_remains_active() = runBlocking {
        connect()
        database.audit().recordRestoreCommit("synthetic-restore", "0".repeat(64), networkClock.value)
        coordinator.initialize()

        coordinator.manualBackup()

        val state = coordinator.observeState().first()
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        assertEquals(BackupPauseReason.AFTER_RESTORE, state.pauseReason)
        assertNull(state.nextDueAtUtc)
        assertEquals(1, drive.uploadCalls)
    }

    @Test fun interval_and_manual_success_use_authoritative_network_time() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        assertEquals(networkClock.value + 24L * 3_600_000L, scheduler.latest!!.due)
        assertEquals(networkClock.value, scheduler.latest!!.reference)

        networkClock.value += 5L * 3_600_000L
        coordinator.setIntervalHours(12)
        assertEquals(networkClock.value + 12L * 3_600_000L, scheduler.latest!!.due)
        assertEquals(networkClock.value, scheduler.latest!!.reference)

        networkClock.value += 2L * 3_600_000L
        coordinator.manualBackup()
        assertEquals(networkClock.value + 12L * 3_600_000L, scheduler.latest!!.due)
        assertEquals(networkClock.value, scheduler.latest!!.reference)
        assertEquals(networkClock.value, Instant.parse(
            coordinator.observeState().first().lastSuccessAtUtc).toEpochMilli())
    }

    @Test fun cloud_download_stages_the_original_portable_archive() = runBlocking {
        connect()
        coordinator.manualBackup()
        val uploaded = drive.files.single { it.properties["verificationState"] == "verified" }

        val staged = coordinator.stageForRestore(uploaded.id)
        val signature = coordinator.openStagedRestore(staged.localId).use { it.readNBytes(4) }

        assertArrayEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04), signature)
        coordinator.releaseStagedRestore(staged.localId)
        assertThrows(CloudBackupException::class.java) { coordinator.openStagedRestore(staged.localId) }
        Unit
    }

    @Test fun restore_downloads_a_killed_process_left_go_at_the_next_start() = runBlocking {
        connect()
        coordinator.manualBackup()
        val uploaded = drive.files.single { it.properties["verificationState"] == "verified" }
        // A preview the process never finished: a plain copy of the data left in the cache.
        val left = coordinator.stageForRestore(uploaded.id)
        // The next process makes its own coordinator first; one it then downloads is its own and stays.
        val next = coordinatorFor(null)
        val own = next.stageForRestore(uploaded.id)
        assertThrows(CloudBackupException::class.java) { next.openStagedRestore(left.localId) }
        next.openStagedRestore(own.localId).close()
        next.releaseStagedRestore(own.localId)
    }

    @Test fun failed_upload_does_not_retry_old_cycle_but_next_cycle_can_run() = runBlocking {
        connect()
        coordinator.setAutomatic(true)
        val failedCycle = scheduler.latest!!
        drive.failUpload = DriveRequestException(503, false)

        val retryFailedCycle = coordinator.executeScheduled(
            failedCycle.cycleId, failedCycle.data, failedCycle.connection, failedCycle.schedule)

        assertFalse(retryFailedCycle)
        assertEquals(BackupAttemptState.FAILED, coordinator.observeState().first().attemptState)
        assertEquals(1, drive.uploadCalls)
        val nextCycle = scheduler.latest!!
        assertNotEquals(failedCycle.cycleId, nextCycle.cycleId)

        coordinator.executeScheduled(
            failedCycle.cycleId, failedCycle.data, failedCycle.connection, failedCycle.schedule)
        assertEquals(1, drive.uploadCalls)

        drive.failUpload = null
        coordinator.executeScheduled(
            nextCycle.cycleId, nextCycle.data, nextCycle.connection, nextCycle.schedule)
        assertEquals(2, drive.uploadCalls)
        assertEquals(BackupAttemptState.SUCCEEDED, coordinator.observeState().first().attemptState)
    }

    @Test fun cleanup_failure_keeps_new_backup_successful_and_records_incomplete_cleanup() = runBlocking {
        connect()
        repeat(5) { drive.seedVerified(it + 1) }
        drive.failTrash = true

        coordinator.manualBackup()

        val state = coordinator.observeState().first()
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        assertTrue(state.cleanupIncomplete)
        // Rotation stopped part way, so the list is read again from the drive.
        assertEquals(6, state.backups.size)
        assertEquals(6, drive.files.count { !it.trashed && it.properties["verificationState"] == "verified" })
        assertTrue(drive.trashedIds.isEmpty())
    }

    @Test fun rotation_removes_copies_left_unverified_for_three_days_and_keeps_newer_ones() = runBlocking {
        connect()
        repeat(2) { drive.seedVerified(it + 1) }
        // The clock reads 2026-10-03T06:00Z: one copy is just over three days old, the other just under.
        drive.seedUnverified("stale", "2026-09-30T05:59:59Z")
        drive.seedUnverified("recent", "2026-09-30T06:00:01Z")

        coordinator.manualBackup()

        val state = coordinator.observeState().first()
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        assertFalse(state.cleanupIncomplete)
        assertEquals(listOf("stale"), drive.trashedUnverifiedIds)
        assertTrue(drive.trashedIds.isEmpty())
        val listed = state.backups.map { it.fileId }
        assertFalse("stale" in listed)
        assertTrue("recent" in listed && "old-1" in listed && "new-1" in listed)
    }

    @Test fun an_unverified_copy_that_cannot_be_removed_waits_without_marking_cleanup_incomplete() = runBlocking {
        connect()
        drive.seedUnverified("stale", "2026-09-01T00:00:00Z")
        drive.failTrashUnverified = true

        coordinator.manualBackup()

        val state = coordinator.observeState().first()
        assertEquals(BackupAttemptState.SUCCEEDED, state.attemptState)
        assertFalse(state.cleanupIncomplete)
        assertTrue("stale" in state.backups.map { it.fileId })
    }

    @Test fun when_the_time_is_lost_after_the_upload_no_unverified_copy_is_removed() = runBlocking {
        connect()
        drive.seedUnverified("stale", "2026-09-01T00:00:00Z")
        var timeAvailable = true
        val untimed = CloudBackupCoordinator(context, database, RoomPortabilityEngine(context, database,
            Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
            testBuild()),
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, object : CloudDriveApi by drive {
                override suspend fun serverUtcMs(accessToken: String): Long? = null
                override suspend fun upload(accessToken: String, folderId: String, localFile: File, fileName: String,
                    appProperties: Map<String, String>, beforeRemoteSideEffect: suspend () -> Unit): RemoteBackupFile =
                    drive.upload(accessToken, folderId, localFile, fileName, appProperties, beforeRemoteSideEffect)
                        .also { timeAvailable = false }
            }, scheduler, object : NetworkUtcClock {
                override suspend fun nowUtcMs(): Long? = if (timeAvailable) networkClock.value else null
            }, network)

        untimed.manualBackup()

        assertEquals(BackupAttemptState.SUCCEEDED, untimed.observeState().first().attemptState)
        assertTrue(drive.trashedUnverifiedIds.isEmpty())
        assertFalse(drive.files.single { it.id == "stale" }.trashed)
    }

    @Test fun two_logical_devices_share_one_retention_set() = runBlocking {
        val secondDatabase = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        try {
            val secondPortability = RoomPortabilityEngine(context, secondDatabase,
                Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
                testBuild())
            val second = CloudBackupCoordinator(context, secondDatabase, secondPortability,
                CloudAccessProvider { CloudAccessResult.Granted("second-synthetic-token") }, drive,
                FakeScheduler(), networkClock, network)
            connect()
            second.connect(CloudAuthorizationGrant("second-synthetic-token"))

            repeat(3) { coordinator.manualBackup() }
            repeat(2) { second.manualBackup() }
            coordinator.manualBackup()

            val active = drive.files.filter { !it.trashed && it.properties["verificationState"] == "verified" }
            assertEquals(5, active.size)
            assertEquals(6, drive.uploadCalls)
            assertEquals(listOf("new-1"), drive.trashedIds)
        } finally {
            secondDatabase.close()
        }
    }

    private fun coordinatorForBuild(databaseVersion: Int) = CloudBackupCoordinator(context, database,
        RoomPortabilityEngine(context, database, Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
            AppBuildInfo("valnook", "0.0.5", 5, "20261003.4", "20261003.4", databaseVersion)),
        CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive, scheduler,
        object : NetworkUtcClock { override suspend fun nowUtcMs() = Instant.parse("2026-10-03T06:00:00Z").toEpochMilli() }, network)

    @Test fun saved_list_is_there_after_a_restart_without_touching_the_network() = runBlocking {
        connect()
        coordinator.manualBackup()
        val saved = coordinator.observeState().first()
        assertEquals(1, saved.backups.size)
        assertTrue(saved.backupsRefreshedAtUtc != null)
        val lists = drive.listCalls
        val restarted = coordinatorForBuild(DATABASE_SCHEMA_VERSION)
        assertEquals(saved.backups, restarted.observeState().first().backups)
        assertEquals(saved.backupsRefreshedAtUtc, restarted.observeState().first().backupsRefreshedAtUtc)
        assertEquals(lists, drive.listCalls)
    }

    @Test fun refresh_replaces_the_saved_list_in_the_cloud_order() = runBlocking {
        connect()
        repeat(2) { coordinator.manualBackup() }
        assertEquals(2, coordinator.observeState().first().backups.size)
        val removed = drive.files.removeAt(0).id
        coordinator.refresh()
        val listed = coordinator.observeState().first().backups
        assertEquals(1, listed.size)
        assertFalse(listed.any { it.fileId == removed })
    }

    @Test fun whether_a_backup_can_be_restored_follows_the_running_version() = runBlocking {
        connect()
        coordinator.manualBackup()
        assertTrue(coordinator.observeState().first().backups.single().compatible)
        // The same saved row, read by an older build that cannot open this database version.
        assertFalse(coordinatorForBuild(1).observeState().first().backups.single().compatible)
        assertTrue(coordinatorForBuild(99).observeState().first().backups.single().compatible)
    }

    @Test fun disconnecting_or_connecting_again_clears_the_saved_list() = runBlocking {
        connect()
        coordinator.manualBackup()
        assertEquals(1, database.cloudBackup().observeIndex().first().size)
        coordinator.disconnect()
        assertTrue(database.cloudBackup().observeIndex().first().isEmpty())
        val disconnected = coordinator.observeState().first()
        assertTrue(disconnected.backups.isEmpty())
        assertEquals(null, disconnected.backupsRefreshedAtUtc)
    }

    @Test fun rows_of_another_account_are_never_shown() = runBlocking {
        connect()
        coordinator.manualBackup()
        val row = database.cloudBackup().observeIndex().first().single()
        database.cloudBackup().clearIndex()
        database.cloudBackup().insertIndex(listOf(row.copy(account_reference = "someone-else")))
        assertTrue(coordinator.observeState().first().backups.isEmpty())
    }

    @Test fun a_list_fetched_for_an_old_connection_is_not_saved() = runBlocking {
        connect()
        coordinator.manualBackup()
        val before = database.cloudBackup().observeIndex().first()
        var reconnected = false
        // The connection changes between asking for the list and saving it.
        val racing = CloudBackupCoordinator(context, database,
            RoomPortabilityEngine(context, database, Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC),
                testBuild()),
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, object : CloudDriveApi by drive {
                override suspend fun listPage(accessToken: String, folderId: String, pageToken: String?): RemoteBackupPage {
                    if (!reconnected) {
                        reconnected = true
                        database.cloudBackup().saveState(database.cloudBackup().state().let { it.copy(connection_generation = it.connection_generation + 1) })
                    }
                    return RemoteBackupPage(emptyList(), null)
                }
            }, scheduler, object : NetworkUtcClock { override suspend fun nowUtcMs() = Instant.parse("2026-10-03T06:00:00Z").toEpochMilli() }, network)
        val error = runCatching { racing.refresh() }.exceptionOrNull() as? CloudBackupException
        assertEquals(CloudBackupError.SESSION_EXPIRED, error?.error)
        assertEquals(before, database.cloudBackup().observeIndex().first())
    }

    @Test fun restoring_a_backup_removed_elsewhere_says_so_and_updates_the_list() = runBlocking {
        connect()
        repeat(2) { coordinator.manualBackup() }
        val gone = coordinator.observeState().first().backups.first().fileId
        drive.files.removeAll { it.id == gone }
        val error = runCatching { coordinator.stageForRestore(gone) }.exceptionOrNull() as? CloudBackupException
        assertEquals(CloudBackupError.BACKUP_NOT_FOUND, error?.error)
        val listed = coordinator.observeState().first().backups
        assertEquals(1, listed.size)
        assertFalse(listed.any { it.fileId == gone })
    }

    @Test fun downloading_a_backup_moved_to_the_recycle_bin_says_so_and_leaves_the_list() = runBlocking {
        connect()
        coordinator.manualBackup()
        val gone = coordinator.observeState().first().backups.single().fileId
        val index = drive.files.indexOfFirst { it.id == gone }
        drive.files[index] = drive.files[index].copy(trashed = true)
        val error = runCatching { coordinator.downloadOriginal(gone, java.io.ByteArrayOutputStream()) }.exceptionOrNull() as? CloudBackupException
        assertEquals(CloudBackupError.BACKUP_NOT_FOUND, error?.error)
        assertTrue(coordinator.observeState().first().backups.isEmpty())
    }

    private suspend fun connect() {
        coordinator.connect(CloudAuthorizationGrant("synthetic-access-token"))
    }
}
