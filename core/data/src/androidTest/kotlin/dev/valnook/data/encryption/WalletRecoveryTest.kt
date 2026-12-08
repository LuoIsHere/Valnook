package dev.valnook.data.encryption

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Card backs brought back from their passphrase copies after this device lost the key to their primaries. */
@RunWith(AndroidJUnit4::class)
internal class WalletRecoveryTest : EncryptionTestBase() {
    private val walletNames = mutableListOf<String>()
    private val fixture = WalletPrivateContent("TEST-ONLY-4000 1234 5678 9010", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")

    @After fun cleanWallets() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        walletNames.forEach { name ->
            File(context.noBackupFilesDir, name).deleteRecursively()
            File(context.noBackupFilesDir, "$name-copies").deleteRecursively()
            File(context.noBackupFilesDir, "$name-legacy").deleteRecursively()
            context.deleteSharedPreferences(name)
            store.deleteEntry("${context.packageName}.$name")
            store.deleteEntry("${context.packageName}.$name-legacy")
        }
    }

    /** [device]'s card backs, in files, a key and preferences of their own; the key is not bound to the user. */
    private inner class Backs(val device: Device) {
        val name = "wallet-recovery-test-${UUID.randomUUID()}".also { walletNames += it }
        val directory = File(context.noBackupFilesDir, name)
        val repository = LocalWalletPrivateRepository(context, device.db, directoryName = name,
            preferencesName = name, copyKeys = device.keys, copiesDirectoryName = "$name-copies",
            legacyDirectoryName = "$name-legacy", userAuthentication = false)
        val recovery = WalletRecovery(device.keys, device.cloud, repository)
        private val cards = RoomWallet(device.db, clock)

        suspend fun card() = cards.save(null, null, "Recovery fixture", null, null)

        /** As when the keystore loses the key, which removing the screen lock does on some devices. */
        fun loseKey() = KeyStore.getInstance("AndroidKeyStore")
            .apply { load(null); deleteEntry("${context.packageName}.$name") }

        suspend fun primary(cardId: Long) = File(directory, "${device.db.walletPrivateIdentity().token(cardId)}.bin")

        /** Every file of the primaries and the copies, to show nothing changed. */
        fun files(): Map<String, List<Byte>> = listOf(directory, File(context.noBackupFilesDir, "$name-copies"))
            .flatMap { it.listFiles().orEmpty().toList() }.associate { it.path to it.readBytes().toList() }
    }

    private suspend fun expectInvalidated(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertEquals(WalletPrivateProblem.KEY_INVALIDATED, (failure as? WalletPrivateException)?.problem)
    }

    private suspend fun enabled(): Pair<Device, Backs> {
        val device = Device()
        device.connect()
        device.service.enable(first.toCharArray())
        return device to Backs(device)
    }

    @Test fun a_lost_device_key_brings_every_back_again_with_the_passphrase_and_a_wrong_one_changes_nothing() =
        runBlocking {
            val (_, backs) = enabled()
            val one = backs.card()
            val two = backs.card()
            val saved = listOf(one, two).associateWith { backs.repository.save(it, fixture) }
            backs.loseKey()
            assertEquals(setOf(one, two), backs.repository.lostBacks().map { it.cardId }.toSet())
            val before = backs.files()
            expect(EncryptionError.WRONG_SECRET) { backs.recovery.open(pass(third)) }
            val opened = backs.recovery.open(pass(first))
            assertEquals(2, opened.count)
            assertEquals(0, opened.remaining)
            // Opening writes nothing; only restore does.
            assertEquals(before, backs.files())
            assertEquals(2, opened.restore())
            saved.forEach { (id, content) -> assertEquals(content, backs.repository.read(id)) }
            assertTrue(backs.repository.lostBacks().isEmpty())
            // Once more writes nothing: both read again. They save as before.
            assertEquals(0, opened.restore())
            assertEquals(2L, backs.repository.save(one, saved.getValue(one)).revision)
        }

    @Test fun backs_that_can_never_be_read_say_so_and_clearing_them_keeps_the_cards_with_empty_backs() = runBlocking {
        val (device, backs) = enabled()
        val one = backs.card()
        val two = backs.card()
        val bare = backs.card()
        val saved = listOf(one, two).associateWith { backs.repository.save(it, fixture) }
        assertEquals(CardBackStatus(CardBackState.PROTECTED), backs.recovery.status())
        // One damaged record: only that card reads as invalidated.
        val kept = backs.primary(one).readBytes()
        backs.primary(one).writeBytes(byteArrayOf(2, 0, 0))
        expectInvalidated { backs.repository.read(one) }
        assertEquals(saved.getValue(two), backs.repository.read(two))
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), backs.recovery.status())
        backs.primary(one).writeBytes(kept)

        // The key lost: no back reads or saves, not even a first one, since no new key is made over old records.
        backs.loseKey()
        expectInvalidated { backs.repository.read(one) }
        expectInvalidated { backs.repository.save(two, saved.getValue(two)) }
        expectInvalidated { backs.repository.save(bare, fixture) }
        assertEquals(WalletPrivateContent(), backs.repository.read(bare))
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 2, recoverable = 2), backs.recovery.status())

        // Cleared: the cards stay with empty backs, the copies are gone, and backs save again under a new key.
        assertEquals(2, backs.recovery.clearLost())
        assertEquals(CardBackStatus(CardBackState.PROTECTED), backs.recovery.status())
        listOf(one, two).forEach { id ->
            assertNotNull(device.db.wallet().card(id))
            assertEquals(WalletPrivateContent(), backs.repository.read(id))
        }
        assertTrue(File(context.noBackupFilesDir, "${backs.name}-copies").listFiles().orEmpty().isEmpty())
        assertEquals(1L, backs.repository.save(one, fixture).revision)
        assertEquals(1L, backs.repository.save(bare, fixture).revision)
        assertEquals(0, backs.recovery.clearLost())
    }

    @Test fun the_recovery_key_alone_brings_them_back() = runBlocking {
        val device = Device()
        device.connect()
        val key = device.service.enable(first.toCharArray())
        val backs = Backs(device)
        val id = backs.card()
        val saved = backs.repository.save(id, fixture)
        backs.loseKey()
        expect(EncryptionError.INVALID_RECOVERY_KEY) {
            backs.recovery.open(BackupUnlock.RecoveryKey("not a recovery key".toCharArray()))
        }
        assertEquals(1, backs.recovery.open(recovery(key)).restore())
        assertEquals(saved, backs.repository.read(id))
    }

    @Test fun a_passphrase_changed_on_another_device_opens_them_with_the_key_file_in_onedrive() = runBlocking {
        val (device, backs) = enabled()
        val id = backs.card()
        val saved = backs.repository.save(id, fixture)
        val other = Device()
        other.connect()
        other.cloud.manualBackup()
        other.service.unlock(pass(first))
        other.service.changePassphrase(first.toCharArray(), second.toCharArray())
        // This device has not seen the change yet.
        assertTrue(device.keys.cache()!!.parsed()!!.revision < remote().revision)
        backs.loseKey()
        // Offline, the new passphrase may still be right: OneDrive could not be asked.
        network.connected = false
        expect(EncryptionError.NETWORK) { backs.recovery.open(pass(second)) }
        network.connected = true
        assertEquals(1, backs.recovery.open(pass(second)).restore())
        assertEquals(saved, backs.repository.read(id))
    }

    @Test fun a_back_whose_contents_fail_their_check_is_lost_once_opened_and_comes_back_or_is_cleared() = runBlocking {
        val (_, backs) = enabled()
        val one = backs.card()
        val two = backs.card()
        val saved = listOf(one, two).associateWith { backs.repository.save(it, fixture) }
        // The header still reads; only opening the record shows the change.
        suspend fun damage() {
            val file = backs.primary(one)
            file.writeBytes(file.readBytes().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        }
        damage()
        assertEquals(CardBackStatus(CardBackState.PROTECTED), backs.recovery.status())
        expectInvalidated { backs.repository.read(one) }
        expectInvalidated { backs.repository.save(one, saved.getValue(one)) }
        assertEquals(saved.getValue(two), backs.repository.read(two))
        assertEquals(CardBackStatus(CardBackState.LOST, lost = 1, recoverable = 1), backs.recovery.status())

        // Its copy was left as it was, and brings it back.
        assertEquals(1, backs.recovery.open(pass(first)).restore())
        assertEquals(saved.getValue(one), backs.repository.read(one))
        assertEquals(CardBackStatus(CardBackState.PROTECTED), backs.recovery.status())

        // Damaged again and cleared: the card keeps an empty back, which saves as a new one.
        damage()
        expectInvalidated { backs.repository.read(one) }
        assertEquals(1, backs.recovery.clearLost())
        assertEquals(WalletPrivateContent(), backs.repository.read(one))
        assertEquals(1L, backs.repository.save(one, fixture).revision)
        assertEquals(saved.getValue(two), backs.repository.read(two))
    }

    @Test fun a_restore_cut_short_runs_again_and_leaves_backs_that_read_alone() = runBlocking {
        val (_, backs) = enabled()
        val one = backs.card()
        val two = backs.card()
        val saved = listOf(one, two).associateWith { backs.repository.save(it, fixture) }
        backs.loseKey()
        // As if the process ended after the unreadable records went and before any was written back.
        backs.directory.listFiles()!!.forEach { it.delete() }
        assertEquals(2, backs.repository.lostBacks().size)
        assertEquals(2, backs.recovery.open(pass(first)).restore())
        // One damaged later: only that one is written back; the other's file stays as it was.
        val kept = backs.primary(two).readBytes()
        backs.primary(one).writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(listOf(one), backs.repository.lostBacks().map { it.cardId })
        assertEquals(1, backs.recovery.open(pass(first)).restore())
        assertArrayEquals(kept, backs.primary(two).readBytes())
        saved.forEach { (id, content) -> assertEquals(content, backs.repository.read(id)) }
    }

    @Test fun a_back_without_a_copy_remains_lost_and_nothing_opens_while_encryption_is_off() = runBlocking {
        val device = Device()
        device.connect()
        val backs = Backs(device)
        val bare = backs.card()
        backs.repository.save(bare, fixture)
        // Nothing lost while encryption is off: nothing to open, and no secret checked.
        assertEquals(0, backs.recovery.open(pass(first)).count)
        device.service.enable(first.toCharArray())
        val copied = backs.card()
        val saved = backs.repository.save(copied, fixture)
        // The refresh after that save wrote a copy for the first card too; take it away.
        File(context.noBackupFilesDir, "${backs.name}-copies/${device.db.walletPrivateIdentity().token(bare)}.bin")
            .delete()
        backs.loseKey()
        val opened = backs.recovery.open(pass(first))
        assertEquals(1, opened.count)
        assertEquals(1, opened.remaining)
        assertEquals(1, opened.restore())
        assertEquals(saved, backs.repository.read(copied))
        assertEquals(listOf(bare), backs.repository.lostBacks().map { it.cardId })
    }
}
