package dev.valnook.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.data.encryption.BackupKeyStore
import dev.valnook.data.encryption.CachedKeyFile
import dev.valnook.data.encryption.KeyOperation
import dev.valnook.data.encryption.KeyProgress
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupKeyStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "backup-key-test-${UUID.randomUUID()}"
    private val store = BackupKeyStore.create(context, name, name)

    private val root = RootKey.generate()
    private val keyId = KeyId.generate()
    private val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16))
    private val file: KeyFile = Passphrase.derive("Synthetic test pass, 1".toCharArray(), kdf).use {
        KeyFile.create(root, keyId, kdf, it, RecoveryKey.generate(), WalletKeyPair.generate())
    }

    @After fun clean() {
        store.clear()
        File(context.noBackupFilesDir, name).deleteRecursively()
        context.deleteSharedPreferences(name)
    }

    @Test fun round_trips_every_part() {
        assertFalse(store.enabled)
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), "etag-1", uploaded = false), 1234L)
        assertTrue(store.enabled)
        assertEquals(keyId, store.keyId)
        assertEquals(1234L, store.enabledAtMs)
        assertArrayEquals(root.copyBytes(), store.root()!!.copyBytes())
        val cache = store.cache()!!
        assertEquals("etag-1", cache.eTag)
        assertFalse(cache.uploaded)
        assertTrue(cache.parsed()!!.sameAs(file))

        store.saveProgress(KeyProgress(KeyOperation.CHANGE, file.encode(), "etag-1", keyId.hex, null))
        val progress = store.progress()!!
        assertEquals(KeyOperation.CHANGE, progress.operation)
        assertArrayEquals(file.encode(), progress.file)
        assertEquals("etag-1", progress.baseETag)
        assertNull(progress.restoreMarker)
        assertEquals(KeyOperation.CHANGE, store.summary.value.operation)

        val next = RootKey.generate()
        store.saveRoot(next, BackupKeyStore.NEXT_ROOT)
        assertArrayEquals(next.copyBytes(), store.root(BackupKeyStore.NEXT_ROOT)!!.copyBytes())

        val local = store.localState()
        assertTrue(local.enabled)
        assertEquals(keyId, local.keyId)
        assertTrue(local.cached!!.sameAs(file))
        assertArrayEquals(root.copyBytes(), local.root!!.copyBytes())
    }

    @Test fun a_lost_keystore_key_reads_as_unavailable_not_off() {
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), null, uploaded = true), 1L)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
        // Read again from disk, as after a restart.
        val reopened = BackupKeyStore.create(context, name, name)
        assertTrue(reopened.enabled)
        assertNull(reopened.root())
        val local = reopened.localState()
        assertTrue(local.enabled)
        assertNull(local.root)
        assertTrue(reopened.rootLost())
        // Entering the passphrase later saves the key again under a new keystore key.
        reopened.resetRoot(root)
        assertArrayEquals(root.copyBytes(), reopened.root()!!.copyBytes())
        assertFalse(reopened.rootLost())
    }

    @Test fun a_key_saves_into_any_slot_after_the_keystore_key_was_lost() {
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), null, uploaded = true), 1L)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
        val reopened = BackupKeyStore.create(context, name, name)
        // A restore that brings a key stages it in the next slot: the unreadable records go first.
        val restored = RootKey.generate()
        reopened.saveRoot(restored, BackupKeyStore.NEXT_ROOT)
        assertArrayEquals(restored.copyBytes(), reopened.root(BackupKeyStore.NEXT_ROOT)!!.copyBytes())
        assertFalse(reopened.hasRoot())
        assertFalse(reopened.rootLost(BackupKeyStore.NEXT_ROOT))
        // Encryption is on with nothing left in the root slot: that key is lost, and the passphrase can put it back.
        assertTrue(reopened.rootLost())
        reopened.deleteRoot(BackupKeyStore.NEXT_ROOT)
        assertFalse(reopened.rootLost(BackupKeyStore.NEXT_ROOT))
        // With encryption off an empty slot is just empty.
        reopened.clear()
        assertFalse(reopened.rootLost())
    }

    @Test fun cleared_and_turned_on_again() {
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), "e", uploaded = true), 1L)
        store.saveProgress(KeyProgress(KeyOperation.DISABLE, file.encode()))
        store.clear()
        assertFalse(store.enabled)
        assertNull(store.root())
        assertNull(store.cache())
        assertNull(store.progress())
        assertFalse(store.localState().enabled)
        val other = RootKey.generate()
        store.turnOn(other, KeyId.generate(), CachedKeyFile(file.encode(), null, uploaded = false), 2L)
        assertArrayEquals(other.copyBytes(), store.root()!!.copyBytes())
    }

    @Test fun a_damaged_key_record_counts_as_lost() {
        store.turnOn(root, keyId, CachedKeyFile(file.encode(), null, uploaded = true), 1L)
        val record = File(File(context.noBackupFilesDir, name), "${BackupKeyStore.ROOT}.bin")
        val tampered = record.readBytes().also { it[20] = (it[20] + 1).toByte() }
        for (damage in listOf(ByteArray(10), ByteArray(64) { 2 }, tampered)) {
            record.writeBytes(damage)
            assertNull(store.root())
            assertTrue(store.rootLost())
        }
    }
}
