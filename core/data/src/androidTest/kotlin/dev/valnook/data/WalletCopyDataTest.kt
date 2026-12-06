package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.CachedKeyFile
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.data.repository.RoomWallet
import dev.valnook.data.repository.WalletCopySections
import dev.valnook.domain.repository.WalletPrivateContent
import java.io.File
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Passphrase copies of card backs: written with the public key alone, kept current, and gone with encryption. */
@RunWith(AndroidJUnit4::class)
class WalletCopyDataTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "wallet-copy-test-${UUID.randomUUID()}"
    private val copiesName = "$name-copies"
    private val legacyName = "$name-legacy"
    private val keysName = "$name-keys"
    private val keys = BackupKeyStore.create(context, keysName, keysName)
    private lateinit var db: ValnookDatabase
    private lateinit var wallet: RoomWallet
    private lateinit var vault: LocalWalletPrivateRepository

    private val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16))
    private val fixture = WalletPrivateContent("TEST-ONLY-4000 1234 5678 9010", "TEST-EXP", "123", "4567",
        0xff1234abL, 0xffa1b2c3L, showNumberSpacing = false, holder = "TEST HOLDER")

    /** A root key with its key file, locked by [passphrase]. */
    private class Key(val root: RootKey, val id: KeyId, val file: KeyFile, val passphrase: String)

    private fun key(passphrase: String): Key {
        val root = RootKey.generate()
        val id = KeyId.generate()
        val file = WalletKeyPair.generate().use { pair ->
            Passphrase.derive(passphrase.toCharArray(), kdf).use {
                KeyFile.create(root, id, kdf, it, RecoveryKey.generate(), pair)
            }
        }
        return Key(root, id, file, passphrase)
    }

    private val first = key("Synthetic test pass, 1")
    private val second = key("Synthetic test pass, 2")

    @Before fun prepare() {
        db = Room.inMemoryDatabaseBuilder(context, ValnookDatabase::class.java)
            .addCallback(ValnookDatabase.seed).build()
        wallet = RoomWallet(db, Clock.systemUTC())
        vault = repository()
    }

    @After fun close() {
        db.close()
        keys.clear()
        for (directory in listOf(name, legacyName, copiesName, keysName)) {
            File(context.noBackupFilesDir, directory).deleteRecursively()
        }
        context.deleteSharedPreferences(name)
        context.deleteSharedPreferences(keysName)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("${context.packageName}.$name")
            deleteEntry("${context.packageName}.$legacyName")
        }
        first.root.close()
        second.root.close()
    }

    /**
     * Its own files, keys and preferences, so no test sees another's; a key not bound to the user. A new one has not
     * checked the copies yet.
     */
    private fun repository(copyKeys: BackupKeyStore? = keys) = LocalWalletPrivateRepository(context, db,
        directoryName = name, preferencesName = name, copyKeys = copyKeys, copiesDirectoryName = copiesName,
        legacyDirectoryName = legacyName, userAuthentication = false)

    private fun turnOn(key: Key) = keys.turnOn(key.root, key.id, CachedKeyFile(key.file.encode(), null, false), 1L)

    /** A key change: the new key file in the cache, then the new key in use. */
    private fun change(key: Key) {
        keys.saveCache(CachedKeyFile(key.file.encode(), null, false))
        keys.switchKey(key.id, 2L)
    }

    private suspend fun card() = wallet.save(null, null, "Copy fixture", null, null)

    private suspend fun copyFile(cardId: Long) =
        File(context.noBackupFilesDir, "$copiesName/${db.walletPrivateIdentity().token(cardId)}.bin")

    private suspend fun copy(cardId: Long) =
        copyFile(cardId).takeIf { it.exists() }?.let { WalletCopy.parse(it.readBytes()) }

    /** What [copy] holds, opened with [key]'s passphrase and the key file this device has for it. */
    private fun open(copy: WalletCopy, key: Key): WalletPrivateContent {
        val file = checkNotNull(keys.walletKeyFile(copy.keyId)) { "No key file for the copy" }
        return Passphrase.derive(key.passphrase.toCharArray(), kdf).use { secret ->
            WalletKeyPair.open(file, secret).use { pair ->
                WalletCopySections.content(copy.open(pair, WalletCopy.Section.DETAILS)!!,
                    copy.open(pair, WalletCopy.Section.CVV), copy.revision)
            }
        }
    }

    @Test fun saving_seals_a_copy_that_opens_only_with_the_passphrase() = runBlocking {
        val id = card()
        // Off: no copy, and nothing to seal it to.
        vault.save(id, fixture)
        assertNull(copy(id))
        turnOn(first)
        val saved = vault.save(id, fixture.copy(revision = 1))
        val copy = copy(id)!!
        assertEquals(first.id, copy.keyId)
        assertEquals(id, copy.cardId)
        assertEquals(saved.revision, copy.revision)
        assertTrue(copy.hasCvv)
        assertFalse(copyFile(id).readBytes().toString(Charsets.ISO_8859_1).contains("TEST-ONLY"))
        assertEquals(saved, open(copy, first))
        // The other key file's passphrase does not open it.
        assertTrue(runCatching { open(copy, second) }.isFailure)
    }

    @Test fun a_missing_older_or_damaged_copy_is_written_again_after_a_read_or_save() = runBlocking {
        val one = card()
        val two = card()
        val older = vault.save(one, fixture)
        assertNull(copy(one))
        turnOn(first)
        // The save writes its own copy, and the refresh after it the one for the card saved while off.
        val saved = vault.save(two, fixture)
        assertEquals(older, open(copy(one)!!, first))
        assertEquals(saved, open(copy(two)!!, first))
        // Saved by a repository that keeps no copies: that copy is left behind; the other one is lost.
        val newer = repository(copyKeys = null).save(two, saved)
        assertEquals(saved.revision, copy(two)!!.revision)
        copyFile(one).delete()
        // A read in a new process brings both up to their primaries.
        assertEquals(newer, repository().read(two))
        assertEquals(newer, open(copy(two)!!, first))
        assertEquals(older, open(copy(one)!!, first))
        // A damaged copy is written again too.
        copyFile(one).writeBytes(byteArrayOf(9, 9, 9))
        repository().read(two)
        assertEquals(older, open(copy(one)!!, first))
    }

    @Test fun a_save_with_no_key_to_seal_its_copy_to_is_caught_up_once_there_is_one_again() = runBlocking {
        turnOn(first)
        val id = card()
        vault.save(id, fixture)
        // Another key's file arrived and is not in use here yet: nothing to seal to just now.
        keys.saveCache(CachedKeyFile(second.file.encode(), null, false))
        val newer = vault.save(id, fixture.copy(revision = 1))
        assertEquals(1L, copy(id)!!.revision)
        // The key in use is back: the next read brings the copy up to that save.
        keys.saveCache(CachedKeyFile(first.file.encode(), null, false))
        assertEquals(newer, vault.read(id))
        assertEquals(newer, open(copy(id)!!, first))
    }

    @Test fun after_a_key_change_old_copies_open_with_the_old_passphrase_until_a_read_seals_them_again() = runBlocking {
        turnOn(first)
        val id = card()
        val saved = vault.save(id, fixture)
        change(second)
        // The old key file stays here while a copy is sealed to it, also across a cleanup at the next start.
        repository().cleanup()
        assertEquals(first.id, copy(id)!!.keyId)
        assertEquals(saved, open(copy(id)!!, first))
        // A read seals it to the new key, and the old key file goes.
        vault.read(id)
        assertEquals(second.id, copy(id)!!.keyId)
        assertEquals(saved, open(copy(id)!!, second))
        assertNull(keys.walletKeyFile(first.id))
    }

    @Test fun cleanup_drops_copies_of_deleted_cards_and_every_copy_once_encryption_is_off() = runBlocking {
        turnOn(first)
        val gone = card()
        val kept = card()
        vault.save(gone, fixture)
        vault.save(kept, fixture)
        val goneFile = copyFile(gone)
        wallet.delete(gone, 1)
        vault.cleanup()
        assertFalse(goneFile.exists())
        assertNotNull(copy(kept))
        // A key change leaves the old key file for the copy; turning encryption off takes both.
        change(second)
        assertNotNull(keys.walletKeyFile(first.id))
        keys.clear()
        vault.cleanup()
        assertNull(copy(kept))
        assertTrue(File(context.noBackupFilesDir, copiesName).listFiles().orEmpty().isEmpty())
        assertNull(keys.walletKeyFile(first.id))
        // Off, saving writes none.
        vault.save(kept, vault.read(kept))
        assertNull(copy(kept))
    }
}
