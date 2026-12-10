package dev.valnook.data.encryption

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.data.cloud.RemoteKeyFileBlob
import dev.valnook.domain.cloud.BackupAttemptState
import dev.valnook.domain.cloud.BackupPauseReason
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionSetupMode
import java.security.ProviderException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Backup encryption when things go wrong part way: devices changing the key file at once, interrupted uploads and key
 * steps, a keystore that fails, switching OneDrive folders, and turning encryption on before connecting.
 */
@RunWith(AndroidJUnit4::class)
internal class EncryptionEdgeCaseTest : EncryptionTestBase() {

    private suspend fun joined(): Pair<Device, Device> {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        val other = Device()
        other.connect()
        other.service.unlock(pass(first))
        return one to other
    }

    private fun trashed(id: String) = drive.files.single { it.id == id }.trashed

    private suspend fun expectCloud(error: CloudBackupError, block: suspend () -> Unit) {
        try {
            block()
            fail("no $error")
        } catch (thrown: CloudBackupException) {
            assertEquals(error, thrown.error)
        }
    }

    // --- Several devices changing the key file ---

    @Test fun a_change_made_without_onedrive_goes_up_on_reconnect() = runBlocking<Unit> {
        val (one, other) = joined()
        one.cloud.disconnect()
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        one.connect()
        one.backUp()
        assertTrue(one.keys.cache()!!.parsed()!!.sameAs(remote()))
        other.backUp()
        assertTrue(other.keys.cache()!!.parsed()!!.sameAs(remote()))
    }

    @Test fun a_change_made_without_onedrive_never_overwrites_a_newer_key_file() = runBlocking<Unit> {
        val (one, other) = joined()
        one.cloud.disconnect()
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        other.service.changePassphrase(first.toCharArray(), third.toCharArray())
        other.service.regenerateRecoveryKey(third.toCharArray())
        val newer = drive.keyFile!!.bytes
        one.connect()
        one.cloud.manualBackup()
        assertArrayEquals(newer, drive.keyFile!!.bytes)
        assertTrue(one.keys.cache()!!.parsed()!!.sameAs(remote()))
        // The passphrase change made here did not take effect; the user is told.
        assertTrue(one.service.observeChangeDropped().first())
        assertFalse(other.service.observeChangeDropped().first())
        other.backUp()
        assertEquals(BackupPauseReason.NONE, other.pause())
    }

    @Test fun a_change_dropped_in_the_background_is_reported_until_read() = runBlocking<Unit> {
        val (one, other) = joined()
        drive.keyFileOffline = true
        one.service.regenerateRecoveryKey(first.toCharArray())
        assertEquals(KeyOperation.CHANGE, one.keys.progress()?.operation)
        drive.keyFileOffline = false
        other.service.changePassphrase(first.toCharArray(), second.toCharArray())
        assertFalse(one.service.observeChangeDropped().first())
        one.backUp()
        assertNull(one.keys.progress())
        assertTrue(one.keys.cache()!!.parsed()!!.sameAs(remote()))
        assertTrue(one.service.observeChangeDropped().first())
        assertTrue(one.restarted().service.observeChangeDropped().first())
        one.service.dismissChangeDropped()
        assertFalse(one.service.observeChangeDropped().first())
        // A change refused while the user is there is told at once, with no notice left behind.
        one.service.afterStep = {
            if (it == "change-local") runBlocking { other.service.regenerateRecoveryKey(second.toCharArray()) }
        }
        expect(EncryptionError.CHANGED_ELSEWHERE) {
            one.service.changePassphrase(second.toCharArray(), third.toCharArray())
        }
        one.service.afterStep = {}
        assertFalse(one.service.observeChangeDropped().first())
    }

    @Test fun a_change_onedrive_could_not_take_is_finished_by_background_work() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        drive.keyFileOffline = true
        device.service.changePassphrase(first.toCharArray(), second.toCharArray())
        assertEquals(KeyOperation.CHANGE, device.keys.progress()?.operation)
        assertTrue(scheduler.keySyncs > 0)
        // Still offline: the work asks to be tried again.
        assertTrue(device.cloud.runKeySync())
        drive.keyFileOffline = false
        assertFalse(device.cloud.runKeySync())
        assertNull(device.keys.progress())
        assertTrue(device.keys.cache()!!.parsed()!!.sameAs(remote()))
        // With no network at all nothing is tried now, and the work is asked for all the same.
        val asked = scheduler.keySyncs
        network.connected = false
        device.service.changePassphrase(second.toCharArray(), third.toCharArray())
        assertTrue(scheduler.keySyncs > asked)
        assertTrue(device.cloud.runKeySync())
        network.connected = true
        assertFalse(device.cloud.runKeySync())
        assertTrue(device.keys.cache()!!.parsed()!!.sameAs(remote()))
        // Nothing waits once the folder is gone.
        drive.keyFileOffline = true
        device.service.changePassphrase(third.toCharArray(), first.toCharArray())
        device.cloud.disconnect()
        assertFalse(device.cloud.runKeySync())
    }

    @Test fun a_key_file_onedrive_was_reached_for_but_did_not_take_leaves_no_background_work() = runBlocking<Unit> {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        // Turned on with no folder connected, then connected to a folder holding another key's file.
        val other = Device()
        other.service.enable(second.toCharArray())
        other.connect()
        assertFalse(other.keys.cache()!!.uploaded)
        // The next backup run settles that file; trying again in the background would change nothing.
        assertFalse(other.cloud.runKeySync())
        assertFalse(other.keys.cache()!!.uploaded)
    }

    @Test fun a_key_made_with_no_folder_meets_another_keys_turned_off_file() = runBlocking<Unit> {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        one.service.disable(first.toCharArray())
        val turnedOff = remote()
        // Two devices turned encryption on with no folder connected, then connected to that folder.
        val off = Device()
        off.service.enable(second.toCharArray())
        off.connect()
        off.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_ELSEWHERE, off.pause())
        val keeping = Device()
        keeping.service.enable(third.toCharArray())
        keeping.connect()
        keeping.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_ELSEWHERE, keeping.pause())
        // Turning off here accepts the folder's turned-off file: plain backups go on.
        off.service.disableHere(second.toCharArray())
        assertFalse(off.keys.enabled)
        off.backUp()
        assertEquals(BackupPauseReason.NONE, off.pause())
        // Keeping encrypting writes this device's own key file over it, at a higher revision.
        keeping.service.keepEncrypting(third.toCharArray())
        assertEquals(keeping.keys.keyId, remote().keyId)
        assertEquals(KeyFileStatus.ACTIVE, remote().status)
        assertTrue(remote().revision > turnedOff.revision)
        keeping.backUp()
        assertEquals(BackupPauseReason.NONE, keeping.pause())
        // The others now find a folder encrypted with a key they lack.
        off.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, off.pause())
    }

    @Test fun a_change_starts_from_another_devices_new_recovery_key() = runBlocking<Unit> {
        val (one, other) = joined()
        val recovery = one.service.regenerateRecoveryKey(first.toCharArray()).groups.joinToString("-")
        // The other device has not backed up since, so only the folder's file knows the new recovery key.
        other.service.resetPassphrase(recovery.toCharArray(), second.toCharArray())
        assertTrue(other.keys.cache()!!.parsed()!!.sameAs(remote()))
        // The first device has not backed up since either: its next change starts from the new passphrase too.
        one.service.disable(second.toCharArray())
        assertEquals(KeyFileStatus.DISABLED, remote().status)
    }

    @Test fun a_secret_the_copy_here_cannot_be_checked_against_is_refused_while_offline() = runBlocking<Unit> {
        val (one, other) = joined()
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        drive.keyFileOffline = true
        // The new passphrase may be right: this device cannot tell until it reads the folder's file.
        expect(EncryptionError.NETWORK) { other.service.changePassphrase(second.toCharArray(), third.toCharArray()) }
        assertNull(other.keys.progress())
        drive.keyFileOffline = false
        other.service.changePassphrase(second.toCharArray(), third.toCharArray())
        assertTrue(other.keys.cache()!!.parsed()!!.sameAs(remote()))
        // With no folder connected, the copy here is the only one, and a secret it does not take is just wrong.
        other.cloud.disconnect()
        expect(EncryptionError.WRONG_SECRET) {
            other.service.changePassphrase(first.toCharArray(), second.toCharArray())
        }
    }

    @Test fun several_changes_made_without_onedrive_lose_to_one_made_meanwhile() = runBlocking<Unit> {
        val (one, other) = joined()
        one.cloud.disconnect()
        // Two changes here go two revisions past the folder's file; the other device's one goes one past it.
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        one.service.changePassphrase(second.toCharArray(), third.toCharArray())
        other.service.changePassphrase(first.toCharArray(), third.toCharArray())
        val theirs = drive.keyFile!!.bytes
        one.connect()
        one.backUp()
        assertArrayEquals(theirs, drive.keyFile!!.bytes)
        assertTrue(one.keys.cache()!!.parsed()!!.sameAs(remote()))
        assertTrue(one.service.observeChangeDropped().first())
    }

    @Test fun a_change_made_without_onedrive_loses_to_encryption_turned_off_meanwhile() = runBlocking<Unit> {
        val (one, other) = joined()
        one.cloud.disconnect()
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        other.service.disable(first.toCharArray())
        one.connect()
        one.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_DISABLED_ELSEWHERE, one.pause())
        assertTrue(one.service.observeChangeDropped().first())
        // The choice the pause offers still works: the passphrase is the one the folder's file holds.
        one.service.keepEncrypting(first.toCharArray())
        assertEquals(KeyFileStatus.ACTIVE, remote().status)
        assertTrue(opens(one.backUp(), pass(first)))
    }

    @Test fun a_change_made_without_onedrive_loses_to_one_of_the_same_revision() = runBlocking<Unit> {
        val (one, other) = joined()
        one.cloud.disconnect()
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        other.service.changePassphrase(first.toCharArray(), third.toCharArray())
        assertEquals(one.keys.cache()!!.parsed()!!.revision, remote().revision)
        val others = drive.keyFile!!.bytes
        one.connect()
        one.backUp()
        assertArrayEquals(others, drive.keyFile!!.bytes)
        assertTrue(one.service.observeChangeDropped().first())
        assertTrue(opens(one.backUp(), pass(third)))
    }

    @Test fun a_pending_change_never_overwrites_another_devices_change() = runBlocking<Unit> {
        val (one, other) = joined()
        drive.keyFileOffline = true
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        drive.keyFileOffline = false
        other.service.changePassphrase(first.toCharArray(), third.toCharArray())
        val others = drive.keyFile!!.bytes
        // The run's own key step cannot read the file; the run itself reads it right after.
        drive.failKeyReads = 1
        // The run leaves the change to its step instead of taking the other file over it, and asks to be tried again.
        expectCloud(CloudBackupError.NO_NETWORK) { one.cloud.manualBackup() }
        assertEquals(KeyOperation.CHANGE, one.keys.progress()?.operation)
        assertArrayEquals(others, drive.keyFile!!.bytes)
        one.backUp()
        assertArrayEquals(others, drive.keyFile!!.bytes)
        assertNull(one.keys.progress())
        assertTrue(one.service.observeChangeDropped().first())
        other.backUp()
        assertEquals(BackupPauseReason.NONE, other.pause())
    }

    @Test fun a_rotation_cleanup_never_deletes_backups_of_a_newer_key() = runBlocking<Unit> {
        val a = Device()
        a.connect()
        a.service.enable(first.toCharArray())
        a.backUp()
        drive.failTrash = true
        a.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        assertEquals(KeyOperation.ROTATE_DELETE, a.keys.progress()?.operation)
        drive.failTrash = false

        // Meanwhile another device joins the new key and replaces it again.
        val b = Device()
        b.connect()
        b.service.unlock(pass(second))
        b.service.rotateRootKey(second.toCharArray(), third.toCharArray())
        val newest = drive.files.filter { !it.trashed && it.properties["keyId"] == b.keys.keyId!!.hex }.map { it.id }
        assertTrue(newest.isNotEmpty())

        a.restarted().service.resumePending()
        assertTrue(newest.none(::trashed))
        assertNull(a.keys.progress())
    }

    @Test fun an_old_backup_that_cannot_be_deleted_does_not_hold_up_key_changes() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val stuck = device.backUp()
        val other = device.backUp()
        drive.trashDenied += stuck
        device.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        assertNull(device.keys.progress())
        assertTrue(trashed(other))
        assertFalse(trashed(stuck))
        device.service.changePassphrase(second.toCharArray(), third.toCharArray())
        assertNull(device.keys.progress())
    }

    // --- Interrupted steps and a failing keystore ---

    @Test fun a_failed_switch_to_another_key_never_leaves_this_device_without_one() = runBlocking<Unit> {
        val (one, other) = joined()
        other.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        one.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, one.pause())
        one.records.failWrites = ProviderException("synthetic keystore failure")
        try {
            one.service.unlock(pass(second))
            fail("unlocked")
        } catch (_: ProviderException) {
        }
        val again = one.restarted()
        again.service.unlock(pass(second))
        assertEquals(remote().keyId, again.keys.keyId)
        again.backUp()
    }

    @Test fun a_key_switch_cut_short_is_finished_at_the_next_start() = runBlocking<Unit> {
        val (one, other) = joined()
        other.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        one.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, one.pause())
        val oldKey = one.keys.keyId
        // The new key is saved aside, then putting it in place fails.
        one.records.failWrites = ProviderException("synthetic keystore failure")
        one.records.failWritesOnly = BackupKeyStore.ROOT
        try {
            one.service.unlock(pass(second))
            fail("unlocked")
        } catch (_: ProviderException) {
        }
        // Still on, with the key it had: exports never go out in the clear meanwhile.
        assertTrue(one.keys.enabled)
        assertEquals(oldKey, one.keys.keyId)
        assertEquals(KeyOperation.SWITCH, one.keys.progress()?.operation)
        one.records.failWrites = null
        val again = one.restarted()
        again.cloud.initialize()
        assertEquals(remote().keyId, again.keys.keyId)
        assertNull(again.keys.progress())
        assertTrue(opens(again.backUp(), pass(second)))
    }

    @Test fun turning_on_cut_short_never_lets_a_plain_backup_out() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.records.failWrites = ProviderException("synthetic keystore failure")
        device.records.failWritesOnly = BackupKeyStore.ROOT
        try {
            device.service.enable(first.toCharArray())
            fail("turned on")
        } catch (_: ProviderException) {
        }
        device.records.failWrites = null
        // The key waiting to be put in place cannot be read just now: the run waits instead of going plain.
        device.records.failReads = ProviderException("synthetic busy keystore")
        device.records.failOnly = BackupKeyStore.NEXT_ROOT
        expectCloud(CloudBackupError.LOCAL_PREPARATION_FAILED) { device.cloud.manualBackup() }
        assertTrue(drive.files.isEmpty())
        device.records.failReads = null
        val backup = device.backUp()
        assertTrue(device.keys.enabled)
        assertEquals("v1", drive.files.single { it.id == backup }.properties["encryption"])
        assertTrue(opens(backup, pass(first)))
    }

    @Test fun a_restored_key_waiting_to_be_taken_is_not_lost_to_a_later_change() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        // A committed cloud restore brought the folder's newer key, and taking it over here failed.
        val (root, file) = newKey(first)
        drive.keyFile = RemoteKeyFileBlob(file.encode(), "restored")
        root.use {
            RestoredKeys.stage(device.keys, RestoredKey.checked(it, file.encode(), replaces = true)!!, "before")
        }
        device.service.changePassphrase(first.toCharArray(), second.toCharArray())
        assertEquals(file.keyId, device.keys.keyId)
        assertTrue(device.keys.cache()!!.parsed()!!.sameAs(remote()))
    }

    /** Takes a newer file of this device's own key, as if from the folder: the revision taken here goes up by one. */
    private fun Device.takeNewerOwnFile() {
        val cached = keys.cache()!!.parsed()!!
        val newer = keys.root()!!.use { cached.withStatus(KeyFileStatus.ACTIVE, it) }
        keys.saveCache(CachedKeyFile(newer.encode(), "newer", uploaded = true))
    }

    @Test fun a_restored_key_whose_key_file_is_older_than_the_one_taken_here_is_not_taken_over() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        device.takeNewerOwnFile()
        val keyId = device.keys.keyId
        // Validly signed, but at revision 1, below the 2 taken here: an old file put back in the folder.
        val (root, file) = newKey(first)
        root.use { RestoredKey.checked(it, file.encode(), replaces = true)!! }.use {
            RestoredKeys.stage(device.keys, it, "before")
        }
        assertNull(device.keys.progress())
        assertFalse(device.keys.hasRoot(BackupKeyStore.NEXT_ROOT))
        RestoredKeys.settle(device.keys, "after", 0, dropUncommitted = true)
        assertEquals(keyId, device.keys.keyId)
        assertEquals(2L, device.keys.lastTaken())
    }

    @Test fun a_waiting_restored_key_is_dropped_once_a_newer_key_file_was_taken_here() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val keyId = device.keys.keyId
        val (root, file) = newKey(first)
        root.use { RestoredKey.checked(it, file.encode(), replaces = true)!! }.use {
            RestoredKeys.stage(device.keys, it, "before")
        }
        assertEquals(KeyOperation.ADOPT, device.keys.progress()?.operation)
        // The restore committed, but before its key is taken this device took a newer file than the restored one.
        device.takeNewerOwnFile()
        RestoredKeys.settle(device.keys, "after", 0, dropUncommitted = false)
        assertNull(device.keys.progress())
        assertFalse(device.keys.hasRoot(BackupKeyStore.NEXT_ROOT))
        assertEquals(keyId, device.keys.keyId)
        assertEquals(2L, device.keys.lastTaken())
    }

    @Test fun app_start_survives_a_restored_key_that_cannot_be_taken_yet() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val (root, file) = newKey(first)
        root.use {
            RestoredKeys.stage(device.keys, RestoredKey.checked(it, file.encode(), replaces = true)!!, "before")
        }
        device.records.failWrites = ProviderException("synthetic keystore failure")
        device.cloud.initialize()
        device.records.failWrites = null
        val again = device.restarted()
        again.cloud.initialize()
        assertEquals(file.keyId, again.keys.keyId)
        assertNotNull(again.keys.root())
    }

    @Test fun a_key_that_cannot_be_read_for_a_moment_does_not_pause_backups() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        device.backUp()
        device.cloud.setAutomatic(true)
        val cancels = scheduler.cancelCalls
        device.records.failReads = ProviderException("synthetic busy keystore")
        expectCloud(CloudBackupError.LOCAL_PREPARATION_FAILED) { device.cloud.manualBackup() }
        assertEquals(BackupPauseReason.NONE, device.pause())
        assertEquals(cancels, scheduler.cancelCalls)
        assertNotNull(scheduler.latest)
        device.records.failReads = null
        device.backUp()
    }

    @Test fun a_scheduled_run_that_waits_for_its_own_key_step_is_tried_again() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        device.backUp()
        killedAfter(device, "rotate-written") {
            device.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        }
        device.cloud.setAutomatic(true)
        val scheduled = scheduler.latest!!
        // The new key cannot be read just now, so the rotation step cannot finish in this run.
        device.records.failReads = ProviderException("synthetic busy keystore")
        device.records.failOnly = BackupKeyStore.NEXT_ROOT
        val retry = device.cloud.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection,
            scheduled.schedule)
        // The scheduled work is kept and tried again, as after a network failure.
        assertTrue(retry)
        assertEquals(BackupAttemptState.WAITING_NETWORK, device.cloud.observeState().first().attemptState)
        device.records.failReads = null
        device.cloud.executeScheduled(scheduled.cycleId, scheduled.data, scheduled.connection, scheduled.schedule)
        assertEquals(remote().keyId, device.keys.keyId)
    }

    // --- Switching OneDrive folders ---

    @Test fun a_key_pause_does_not_follow_the_device_to_another_folder() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        device.backUp()
        drive.keyFile = RemoteKeyFileBlob("not a key file".toByteArray(), "broken")
        device.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_TAMPERED, device.pause())
        device.cloud.disconnect()
        drive.switchFolder("another-account-folder")
        device.connect()
        assertEquals(BackupPauseReason.NONE, device.pause())
        // The new folder is empty: this device's key file goes up with the first backup.
        device.backUp()
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
    }

    @Test fun another_folder_with_an_older_key_file_asks_for_its_key() = runBlocking<Unit> {
        val one = Device()
        one.connect()
        one.service.enable(first.toCharArray())
        one.service.changePassphrase(first.toCharArray(), second.toCharArray())
        one.service.regenerateRecoveryKey(second.toCharArray())
        one.cloud.disconnect()
        drive.switchFolder("another-account-folder")
        val two = Device()
        two.connect()
        two.service.enable(third.toCharArray())
        one.connect()
        one.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, one.pause())
        one.service.unlock(pass(third))
        assertEquals(two.keys.keyId, one.keys.keyId)
        one.backUp()
    }

    // --- Turning on before connecting, interrupted uploads ---

    @Test fun encryption_turned_on_before_connecting_reaches_onedrive_with_the_first_backup() = runBlocking<Unit> {
        val device = Device()
        device.service.enable(first.toCharArray())
        assertNull(drive.keyFile)
        device.connect()
        val backup = device.backUp()
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
        assertEquals("2", drive.files.single { it.id == backup }.properties["formatVersion"])
        assertTrue(opens(backup, pass(first)))
        val other = Device()
        other.connect()
        other.service.unlock(pass(first))
        assertEquals(device.keys.keyId, other.keys.keyId)
    }

    @Test fun turning_on_offline_with_a_folder_connected_is_refused() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        device.service.disable(first.toCharArray())
        // The folder holds a turned-off key file this device cannot read now.
        network.connected = false
        // Told before the setup starts, and again if the network went while the passphrase was typed.
        expect(EncryptionError.OFFLINE) { device.service.setupMode() }
        expect(EncryptionError.OFFLINE) { device.service.enable(second.toCharArray(), replaceDisabled = true) }
        assertFalse(device.keys.enabled)
        network.connected = true
        assertEquals(EncryptionSetupMode.REENABLE, device.service.setupMode())
        device.service.enable(second.toCharArray(), replaceDisabled = true)
        assertTrue(device.keys.cache()!!.parsed()!!.sameAs(remote()))
        device.backUp()
        assertEquals(BackupPauseReason.NONE, device.pause())
    }

    @Test fun encryption_turned_on_before_connecting_to_a_folder_another_key_encrypts() = runBlocking<Unit> {
        val other = Device()
        other.connect()
        other.service.enable(second.toCharArray())
        other.backUp()
        val folderKey = drive.keyFile!!.bytes
        val uploads = drive.files.size

        val device = Device()
        device.service.enable(first.toCharArray())
        device.connect()
        device.cloud.manualBackup()
        assertEquals(BackupPauseReason.KEY_REQUIRED, device.pause())
        assertArrayEquals(folderKey, drive.keyFile!!.bytes)
        assertEquals(uploads, drive.files.size)
        // Nothing made here was lost to another device: the folder only asks for its own key.
        assertFalse(device.service.observeChangeDropped().first())
        device.service.unlock(pass(second))
        val backup = device.backUp()
        assertEquals(other.keys.keyId!!.hex, drive.files.single { it.id == backup }.properties["keyId"])
    }

    @Test fun a_new_key_made_without_onedrive_replaces_the_old_backups_after_reconnect() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val old = device.backUp()
        device.cloud.disconnect()
        device.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        device.connect()
        val newer = device.backUp()
        assertEquals(device.keys.keyId, remote().keyId)
        assertTrue(device.keys.cache()!!.parsed()!!.sameAs(remote()))
        // Like a rotation made while connected: the old key's backups go once one with the new key is checked.
        device.backUp()
        assertNull(device.keys.progress())
        assertTrue(trashed(old))
        assertFalse(trashed(newer))
        assertTrue(opens(newer, pass(second)))
    }

    @Test fun an_encrypted_upload_with_an_unknown_outcome_is_settled_by_the_next_run() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        drive.failAfterUploadWithUnknownOutcome = true
        runCatching { device.cloud.manualBackup() }
        assertEquals(BackupAttemptState.UNKNOWN_RESULT, device.cloud.observeState().first().attemptState)
        drive.failAfterUploadWithUnknownOutcome = false
        device.backUp()
        val kept = drive.files.filter { !it.trashed }
        assertTrue(kept.isNotEmpty())
        kept.forEach {
            assertEquals("2", it.properties["formatVersion"])
            assertTrue(opens(it.id, pass(first)))
        }
    }

    @Test fun an_interrupted_backup_with_a_new_key_keeps_the_old_backups() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        val old = device.backUp()
        drive.failUpload = dev.valnook.data.cloud.DriveRequestException(503, false)
        device.service.rotateRootKey(first.toCharArray(), second.toCharArray())
        assertEquals(KeyOperation.ROTATE_BACKUP, device.keys.progress()?.operation)
        assertFalse(trashed(old))
        drive.failUpload = null
        val newer = device.backUp()
        assertNull(device.keys.progress())
        assertTrue(trashed(old))
        assertTrue(opens(newer, pass(second)))
    }

    @Test fun key_file_writes_whose_reply_was_lost_are_settled_later() = runBlocking<Unit> {
        val device = Device()
        device.connect()
        drive.loseKeyWriteReply = true
        device.service.enable(first.toCharArray())
        drive.loseKeyWriteReply = false
        assertNotNull(drive.keyFile)
        device.backUp()
        assertTrue(device.keys.cache()!!.uploaded)

        drive.loseKeyWriteReply = true
        device.service.changePassphrase(first.toCharArray(), second.toCharArray())
        drive.loseKeyWriteReply = false
        val backup = device.backUp()
        assertNull(device.keys.progress())
        assertArrayEquals(device.keys.cache()!!.bytes, drive.keyFile!!.bytes)
        assertTrue(opens(backup, pass(second)))
    }
}
