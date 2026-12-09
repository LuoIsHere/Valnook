package dev.valnook.data.encryption

import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.Passphrase
import dev.valnook.crypto.RecoveryKey
import dev.valnook.crypto.RootKey
import dev.valnook.crypto.WalletKeyPair
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveCryptoTest {
    @get:Rule val folder = TemporaryFolder()

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Runs [block] with a fresh key and its key file, made with the cheapest Argon2 parameters allowed. */
    private fun withKey(block: (ArchiveKey) -> Unit) {
        val kdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(KdfParams.SALT_SIZE) { 1 })
        RootKey.generate().use { root ->
            RecoveryKey.generate().use { recovery ->
                WalletKeyPair.generate().use { wallet ->
                    val file = Passphrase.derive("synthetic passphrase".toCharArray(), kdf).use {
                        KeyFile.create(root, KeyId.generate(), kdf, it, recovery, wallet)
                    }
                    block(ArchiveKey(root, file))
                }
            }
        }
    }

    @Test fun a_checked_archive_reports_the_sha256_of_the_whole_file_written() {
        // Three stream segments of 1 MiB, the last one short.
        val plain = folder.newFile("plain.zip").apply { writeBytes(ByteArray(2_500_001) { (it * 31 + 7).toByte() }) }
        val target = File(folder.root, "encrypted.val_backup")
        withKey { key ->
            val reported = ArchiveCrypto.encryptChecked(plain, sha256(plain.readBytes()), target, key, "synthetic-backup",
                Instant.parse("2026-01-01T00:00:00Z"))
            assertEquals(sha256(target.readBytes()), reported)
        }
    }

    @Test fun an_archive_that_does_not_give_back_the_plain_file_is_refused() {
        val plain = folder.newFile("plain.zip").apply { writeBytes(ByteArray(1_000) { it.toByte() }) }
        val target = File(folder.root, "encrypted.val_backup")
        withKey { key ->
            try {
                ArchiveCrypto.encryptChecked(plain, sha256(byteArrayOf(1)), target, key, "synthetic-backup",
                    Instant.parse("2026-01-01T00:00:00Z"))
                fail("not refused")
            } catch (error: PortabilityException) {
                assertEquals(PortabilityErrorCode.HASH_MISMATCH, error.errorCode)
            }
        }
    }
}
