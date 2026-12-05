package dev.valnook.data.encryption

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.cloud.RemoteKeyFileBlob
import dev.valnook.data.portability.StagedRestore
import java.security.KeyStore
import dev.valnook.data.cloud.CloudBackupCoordinator
import dev.valnook.data.cloud.FakeDrive
import dev.valnook.data.cloud.FakeScheduler
import dev.valnook.data.cloud.MutableNetwork
import dev.valnook.data.cloud.MutableNetworkClock
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.data.portability.RoomPortabilityEngine
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.BackupPauseReason
import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import dev.valnook.domain.cloud.CloudAuthorizationGrant
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.EncryptionProblem
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Backup encryption from turning on to rotating the key, on a fake OneDrive shared by simulated devices, including a
 * kill after every saved step. Made-up passphrases and cheap key derivation only.
 */
@RunWith(AndroidJUnit4::class)
class BackupEncryptionServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var drive = FakeDrive()
    private val scheduler = FakeScheduler()
    private val network = MutableNetwork(true)
    private val networkClock = MutableNetworkClock(Instant.parse("2026-10-03T06:00:00Z").toEpochMilli())
    private val clock = Clock.fixed(Instant.parse("2026-10-03T06:00:00Z"), ZoneOffset.UTC)
    private val build = AppBuildInfo("valnook", "0.0.20", 20, "20261204.1", "encryption-test", 10)
    private val databases = mutableListOf<ValnookDatabase>()
    private val keyNames = mutableListOf<String>()

    private val first = "Synthetic pass one 1"
    private val second = "Synthetic pass two 2"
    private val third = "Synthetic pass three 3"

    @After fun clean() {
        databases.forEach { it.close() }
        keyNames.forEach { name ->
            BackupKeyStore.create(context, name, name).clear()
            File(context.noBackupFilesDir, name).deleteRecursively()
            context.deleteSharedPreferences(name)
        }
    }

    /** One device: its database, key store, cloud backups and encryption service. [restarted] is the same storage. */
    private inner class Device(
        val db: ValnookDatabase = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build().also { databases += it },
        val keyName: String = "service-key-test-${UUID.randomUUID()}".also { keyNames += it },
    ) {
        val keys = BackupKeyStore.create(context, keyName, keyName)
        val engine = RoomPortabilityEngine(context, db, clock, build, keys = keys)
        val cloud = CloudBackupCoordinator(context, db, engine,
            CloudAccessProvider { CloudAccessResult.Granted("synthetic-access-token") }, drive, scheduler,
            networkClock, network, keys = keys)
        val service = RoomBackupEncryptionService(keys, cloud, Clock.systemUTC()) {
            KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        }

        fun restarted() = Device(db, keyName)
        suspend fun connect() = cloud.connect(CloudAuthorizationGrant("synthetic-access-token"))
        suspend fun state() = service.observeState().first()
        suspend fun pause() = cloud.observeState().first().pauseReason

        /** Backs up and returns the new backup's id. */
        suspend fun backUp(): String {
            cloud.manualBackup()
            assertEquals(BackupAttemptState.SUCCEEDED, cloud.observeState().first().attemptState)
            return drive.files.last().id
        }
    }

    private fun pass(text: String) = BackupUnlock.Passphrase(text.toCharArray())
    private fun recovery(key: NewRecoveryKey) = BackupUnlock.RecoveryKey(key.text.toCharArray())
    private fun remote() = KeyFile.parse(drive.keyFile!!.bytes)

    /** Whether a device that holds no key opens backup [fileId] from OneDrive with [unlock]. */
    private suspend fun opens(fileId: String, unlock: BackupUnlock): Boolean {
        val reader = Device()
        reader.connect()
        val download = reader.cloud.stageForRestore(fileId)
        try {
            val staged = reader.cloud.openStagedRestore(download.localId).use {
                reader.engine.prepareRestore(it, download.fileName, unlock, download.keyFile) {}
            }
            reader.engine.close(staged)
            return true
        } catch (error: PortabilityException) {
            if (error.errorCode == PortabilityErrorCode.WRONG_SECRET) return false
            throw error
        } finally {
            reader.cloud.releaseStagedRestore(download.localId)
        }
    }

    private suspend fun expect(error: EncryptionError, block: suspend () -> Unit) {
        try {
            block()
            fail("no $error")
        } catch (thrown: EncryptionException) {
            assertEquals(error, thrown.error)
        }
    }

    private class Killed : RuntimeException("synthetic kill")

    /** Runs [block] with the process "killed" right after step [point] is saved. */
    private suspend fun killedAfter(device: Device, point: String, block: suspend () -> Unit) {
        device.service.afterStep = { if (it == point) throw Killed() }
        try {
            block()
        } catch (_: Killed) {
        }
        device.service.afterStep = {}
    }

    @Test fun turn_on_change_every_secret_turn_off_and_on_again() = runBlocking {
        val device = Device()
        device.connect()
        assertEquals(EncryptionSetupMode.NEW, device.service.setupMode())
        expect(EncryptionError.WEAK_PASSPHRASE) { device.service.enable("short".toCharArray()) }
        val firstRecovery = device.service.enable(first.toCharArray())
        assertTrue(device.state() is BackupEncryptionState.On)
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
        val keyId = device.keys.keyId
        val old = device.backUp()

        expect(EncryptionError.WRONG_SECRET) { device.service.changePassphrase(third.toCharArray(), second.toCharArray()) }
        device.service.changePassphrase(first.toCharArray(), second.toCharArray())
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
        // An older backup opens with the current passphrase (through the folder's key file) and with its recovery key.
        assertTrue(opens(old, pass(second)))
        assertTrue(opens(old, recovery(firstRecovery)))

        device.service.resetPassphrase(firstRecovery.text.toCharArray(), third.toCharArray())
        val secondRecovery = device.service.regenerateRecoveryKey(third.toCharArray())
        val newer = device.backUp()
        assertTrue(opens(newer, recovery(secondRecovery)))
        assertFalse(opens(newer, recovery(firstRecovery)))

        device.service.disable(third.toCharArray())
        assertEquals(BackupEncryptionState.Off, device.state())
        assertEquals(KeyFileStatus.DISABLED, remote().status)
        device.backUp()
        assertEquals("1", drive.files.last().properties["formatVersion"])

        assertEquals(EncryptionSetupMode.REENABLE, device.service.setupMode())
        device.service.reenable(pass(third))
        assertEquals(KeyFileStatus.ACTIVE, remote().status)
        assertEquals(keyId, device.keys.keyId)
        assertTrue(device.state() is BackupEncryptionState.On)
        device.backUp()
        assertEquals("2", drive.files.last().properties["formatVersion"])
    }

    @Test fun a_kill_after_any_step_settles_on_the_next_start() = runBlocking {
        for (point in listOf("enable-local", "change-local", "change-written", "disable-local", "disable-written")) {
            drive = FakeDrive()
            val device = Device()
            device.connect()
            val killDuringEnable = point == "enable-local"
            if (killDuringEnable) killedAfter(device, point) { device.service.enable(first.toCharArray()) }
            else device.service.enable(first.toCharArray())
            val backup = device.backUp()
            when {
                point.startsWith("change") ->
                    killedAfter(device, point) { device.service.changePassphrase(first.toCharArray(), second.toCharArray()) }
                point.startsWith("disable") -> killedAfter(device, point) { device.service.disable(first.toCharArray()) }
            }
            // Whatever the step, OneDrive holds a key file and a backup that open with a passphrase given.
            assertTrue(point, opens(backup, pass(first)))

            val again = device.restarted()
            again.service.resumePending()
            assertNull(point, again.keys.progress())
            if (point.startsWith("disable")) {
                assertFalse(point, again.keys.enabled)
                assertEquals(point, KeyFileStatus.DISABLED, remote().status)
            } else {
                assertArrayEquals(point, again.keys.cache()!!.bytes, drive.keyFile!!.bytes)
                assertTrue(point, again.state() is BackupEncryptionState.On)
                if (point.startsWith("change")) assertTrue(point, opens(again.backUp(), pass(second)))
            }
        }
    }

    @Test fun a_change_cut_off_from_onedrive_is_synced_later() = runBlocking {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        drive.keyFileOffline = true
        device.service.changePassphrase(first.toCharArray(), second.toCharArray())
        assertEquals(BackupEncryptionState.Syncing, device.state())
        expect(EncryptionError.SYNCING) { device.service.regenerateRecoveryKey(second.toCharArray()) }

        drive.keyFileOffline = false
        device.service.resumePending()
        assertTrue(device.state() is BackupEncryptionState.On)
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
    }

    @Test fun two_devices_changing_the_passphrase_at_once() = runBlocking {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        val other = Device()
        other.connect()
        // The second device finds the folder encrypted and joins it with the passphrase.
        other.cloud.manualBackup()
        assertEquals(BackupEncryptionState.NeedsAction(EncryptionProblem.KEY_REQUIRED), other.state())
        other.service.unlock(pass(first))
        assertEquals(one.keys.keyId, other.keys.keyId)
        other.backUp()

        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        // The later writer is told nothing changed and to try again; the folder is not paused.
        expect(EncryptionError.CHANGED_ELSEWHERE) {
            other.service.changePassphrase(first.toCharArray(), third.toCharArray())
        }
        assertNull(other.keys.progress())
        other.backUp()
        assertEquals(BackupPauseReason.NONE, other.pause())
        assertTrue(other.keys.cache()!!.parsed()!!.sameAs(remote()))
    }

    @Test fun replacing_the_key_deletes_old_backups_and_asks_other_devices() = runBlocking {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        val other = Device()
        other.connect()
        other.service.unlock(pass(first))
        val old = one.backUp()
        val oldKey = one.keys.keyId

        val newRecovery = one.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        assertNotEquals(oldKey, one.keys.keyId)
        assertEquals(one.keys.keyId, remote().keyId)
        assertNull(one.keys.progress())
        assertTrue(drive.files.single { it.id == old }.trashed)
        val newer = drive.files.last { !it.trashed }
        assertEquals(one.keys.keyId!!.hex, newer.properties["keyId"])
        assertTrue(opens(newer.id, recovery(newRecovery)))

        other.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, other.pause())
        other.service.unlock(pass(second))
        assertEquals(one.keys.keyId, other.keys.keyId)
        other.backUp()
        assertEquals(BackupPauseReason.NONE, other.pause())
    }

    @Test fun old_backups_stay_until_this_device_checked_a_backup_with_the_new_key() = runBlocking {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val old = device.backUp()
        val enabledAt = device.keys.enabledAtMs
        // The backup the new key asks for goes to background work, which has not run yet.
        scheduler.takesManual = true
        device.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        assertEquals(KeyOperation.ROTATE_BACKUP, device.keys.progress()?.operation)
        // Encryption stays on since it was first turned on.
        assertEquals(enabledAt, device.keys.enabledAtMs)

        // A backup only labelled as checked with the new key, which this device never uploaded.
        val newId = device.keys.keyId!!.hex
        drive.files += drive.files.single { it.id == old }.let { real ->
            real.copy(id = "forged", properties = real.properties + mapOf("keyId" to newId,
                "attemptId" to UUID.randomUUID().toString()))
        }
        device.service.resumePending()
        assertEquals(KeyOperation.ROTATE_BACKUP, device.keys.progress()?.operation)
        assertFalse(drive.files.single { it.id == old }.trashed)

        device.cloud.runManual(scheduler.manual.last())
        assertNull(device.keys.progress())
        assertTrue(drive.files.single { it.id == old }.trashed)
    }

    @Test fun replacing_the_key_settles_after_a_kill_at_any_step() = runBlocking {
        for (point in listOf("rotate-local", "rotate-written", "rotate-switched", "rotate-backed-up", "rotate-deleted")) {
            drive = FakeDrive()
            val device = Device()
            device.connect()
            device.service.enable(first.toCharArray())
            val old = device.backUp()
            val oldKey = device.keys.keyId!!.hex
            killedAfter(device, point) { device.service.rotateRootKey(first.toCharArray(), second.toCharArray()) }
            // Until a backup with the new key is checked, the old one stays.
            if (drive.files.none { it.properties["verificationState"] == "verified" && it.properties["keyId"] != oldKey }) {
                assertFalse(point, drive.files.single { it.id == old }.trashed)
            }

            val again = device.restarted()
            again.service.resumePending()
            assertNull(point, again.keys.progress())
            assertEquals(point, again.keys.keyId, remote().keyId)
            assertTrue(point, drive.files.single { it.id == old }.trashed)
            val newer = drive.files.last { !it.trashed }
            assertTrue(point, opens(newer.id, pass(second)))
        }
    }

    @Test fun a_turned_off_key_file_is_followed_only_once_checked() = runBlocking {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        one.service.disable(first.toCharArray())
        val turnedOff = drive.keyFile!!.bytes

        // A device that never encrypted cannot tell this file from a forged one: it uploads nothing until asked.
        val plain = Device()
        plain.connect()
        plain.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_UNCONFIRMED, plain.pause())
        assertEquals(BackupEncryptionState.NeedsAction(EncryptionProblem.DISABLED_UNCONFIRMED), plain.state())
        assertTrue(drive.files.isEmpty())
        expect(EncryptionError.WRONG_SECRET) { plain.service.confirmDisabled(pass(second)) }
        plain.service.confirmDisabled(pass(first))
        val plainBackup = plain.backUp()
        assertEquals("1", drive.files.single { it.id == plainBackup }.properties["formatVersion"])

        // Turned on again: the accepted file no longer describes the folder. Putting it back later is not followed
        // silently; it has to be confirmed again.
        one.service.reenable(pass(first))
        plain.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, plain.pause())
        assertNull(plain.keys.acknowledgedDisabled())
        drive.keyFile = RemoteKeyFileBlob(turnedOff, "replayed")
        val before = drive.files.size
        plain.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_UNCONFIRMED, plain.pause())
        assertEquals(before, drive.files.size)

        // A "turned off" file made with a key of someone else's: the folder's passphrase does not confirm it, and
        // only an explicit choice backs up without checking.
        drive.keyFile = RemoteKeyFileBlob(forgedDisabledFile(), "forged")
        val fresh = Device()
        fresh.connect()
        fresh.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_UNCONFIRMED, fresh.pause())
        expect(EncryptionError.WRONG_SECRET) { fresh.service.confirmDisabled(pass(first)) }
        fresh.service.acceptDisabledUnchecked()
        val freshBackup = fresh.backUp()
        assertEquals("1", drive.files.single { it.id == freshBackup }.properties["formatVersion"])
    }

    /** Previews backup [fileId] from OneDrive on [device] with [unlock]; the caller commits or closes it. */
    private suspend fun preview(device: Device, fileId: String, unlock: BackupUnlock): StagedRestore {
        val download = device.cloud.stageForRestore(fileId)
        try {
            return device.cloud.openStagedRestore(download.localId).use {
                device.engine.prepareRestore(it, download.fileName, unlock, download.keyFile) {}
            }
        } finally {
            device.cloud.releaseStagedRestore(download.localId)
        }
    }

    private suspend fun expectRestore(error: PortabilityErrorCode, block: suspend () -> Unit) {
        try {
            block()
            fail("no $error")
        } catch (thrown: PortabilityException) {
            assertEquals(error, thrown.errorCode)
        }
    }

    @Test fun a_cloud_restore_brings_back_a_key_this_device_lost() = runBlocking {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val keyId = device.keys.keyId
        val backup = device.backUp()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.${device.keyName}") }

        val again = device.restarted()
        assertTrue(again.keys.rootLost())
        val staged = preview(again, backup, pass(first))
        try {
            again.engine.commitRestore(staged) {}
        } finally {
            again.engine.close(staged)
        }
        assertEquals(keyId, again.keys.keyId)
        assertTrue(again.state() is BackupEncryptionState.On)
        val after = again.backUp()
        assertEquals(keyId!!.hex, drive.files.single { it.id == after }.properties["keyId"])
    }

    @Test fun a_restore_that_brings_a_key_waits_for_this_devices_own_changes() = runBlocking {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        val backup = one.backUp()

        // Encryption off here at the preview: the key would simply be taken. Turned on with another key before the
        // commit, the replacement was never confirmed.
        val other = Device()
        other.connect()
        val unasked = preview(other, backup, pass(first))
        try {
            other.keys.turnOn(RootKey.generate(), KeyId.generate(), other.keys.cache() ?: CachedKeyFile(
                drive.keyFile!!.bytes, null, uploaded = false), 1L)
            expectRestore(PortabilityErrorCode.STALE_PREVIEW) { other.engine.commitRestore(unasked) {} }
        } finally {
            other.engine.close(unasked)
        }
        // A change of this device's key still on its way: neither the preview nor the commit takes the key over.
        other.keys.saveProgress(KeyProgress(KeyOperation.CHANGE, other.keys.cache()!!.bytes))
        expectRestore(PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING) { preview(other, backup, pass(first)) }
        other.keys.saveProgress(null)
        val staged = preview(other, backup, pass(first))
        try {
            other.keys.saveProgress(KeyProgress(KeyOperation.CHANGE, other.keys.cache()!!.bytes))
            expectRestore(PortabilityErrorCode.ENCRYPTION_CHANGE_PENDING) { other.engine.commitRestore(staged) {} }
        } finally {
            other.engine.close(staged)
        }
        assertEquals(KeyOperation.CHANGE, other.keys.progress()!!.operation)
    }

    private fun forgedDisabledFile(): ByteArray {
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16).also(SecureRandom()::nextBytes))
        RootKey.generate().use { root ->
            RecoveryKey.generate().use { recovery ->
                WalletKeyPair.generate().use { wallet ->
                    val file = Passphrase.derive(third.toCharArray(), kdf).use {
                        KeyFile.create(root, KeyId.generate(), kdf, it, recovery, wallet)
                    }
                    return file.withStatus(KeyFileStatus.DISABLED, root).encode()
                }
            }
        }
    }
}
