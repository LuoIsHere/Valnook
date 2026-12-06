package dev.valnook.data.repository

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.AtomicFile
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import java.io.File
import java.nio.ByteBuffer
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where card backs are kept: encrypted records, one per card token, that also carry the revision of what they hold
 * outside the encryption, so passphrase copies that are behind are found without the key.
 */
internal interface CardBackRecords {
    /** Null when there is none. */
    fun read(name: String): ByteArray?

    /**
     * The revision [name] was written with, read without the key; null when there is none.
     *
     * @throws RecordLostException when the record is damaged.
     */
    fun revision(name: String): Long?

    /** Writes [bytes], then overwrites them. */
    fun write(name: String, bytes: ByteArray, revision: Long)

    fun names(): Set<String>
    fun delete(name: String)
    fun destroyKey()

    /** True when records exist but the key that wrote them is gone or can never be used again. */
    fun keyLost(): Boolean
}

internal class MemoryCardBackRecords : CardBackRecords {
    private val values = mutableMapOf<String, Pair<ByteArray, Long>>()
    override fun read(name: String) = values[name]?.first?.copyOf()
    override fun revision(name: String) = values[name]?.second
    override fun write(name: String, bytes: ByteArray, revision: Long) {
        values.put(name, bytes.copyOf() to revision)?.first?.fill(0)
        bytes.fill(0)
    }
    override fun names() = values.keys.toSet()
    override fun delete(name: String) { values.remove(name)?.first?.fill(0) }
    override fun destroyKey() = Unit
    override fun keyLost() = false
}

/**
 * Card backs in [directory] under the keystore key [alias] (AES-256-GCM, a fresh IV per write, never exported).
 *
 * With [userAuthentication], the key works only within [AUTHENTICATION_SECONDS] of the user confirming it is them,
 * by a strong biometric or the screen lock, so an unlocked phone left alone does not show card backs. The keystore
 * makes such a key only while a secure lock screen is set ([WalletPrivateProblem.NO_SCREEN_LOCK] otherwise), and
 * removing the lock deletes it. A use outside the window throws [WalletPrivateException] with
 * [WalletPrivateProblem.AUTHENTICATION_REQUIRED] at once: nothing here waits for the user.
 *
 * A file is: format (2) | revision (8 bytes, big endian) | IV (12) | ciphertext and tag. The associated data is the
 * record name in UTF-8, the format byte and the revision, so neither can be changed or moved to another card.
 */
internal class EncryptedCardBackRecords(
    private val directory: File,
    private val alias: String,
    private val userAuthentication: Boolean,
) : CardBackRecords {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** The key, made when there is none and the store is empty: records left by a lost key must not look current. */
    private fun key(): SecretKey {
        (store().getKey(alias, null) as? SecretKey)?.let { return it }
        check(directory.listFiles().orEmpty().none { it.name.contains(".bin") }) { "Card key unavailable" }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (userAuthentication) {
            spec.setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(AUTHENTICATION_SECONDS,
                    KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                // A key usable for a while after any confirmation; a fingerprint enrolled later must not end it.
                .setInvalidatedByBiometricEnrollment(false)
        }
        return try {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec.build()) }.generateKey()
        } catch (error: InvalidAlgorithmParameterException) {
            if (!userAuthentication) throw error
            throw WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK, error)
        }
    }

    /** The key for reading: one the keystore holds as something else is lost; a failure to hand it out may pass. */
    private fun readKey(): SecretKey {
        val key = store().getKey(alias, null)
        if (key is SecretKey) return key
        if (key != null) throw RecordLostException()
        error("Card key unavailable")
    }

    private fun cipher(mode: Int, key: SecretKey, iv: ByteArray? = null): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            try {
                if (iv == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, iv))
            } catch (error: KeyPermanentlyInvalidatedException) {
                throw RecordLostException(error)
            } catch (error: UserNotAuthenticatedException) {
                throw WalletPrivateException(WalletPrivateProblem.AUTHENTICATION_REQUIRED, error)
            }
        }

    private fun file(name: String): AtomicFile {
        require(isToken(name))
        return AtomicFile(File(directory, "$name.bin"))
    }

    private class Packed(val revision: Long, val iv: ByteArray, val sealed: ByteArray)

    private fun packed(name: String): Packed? {
        val file = file(name)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        val bytes = file.openRead().use { it.readNBytes(MAX_SIZE + 1) }
        if (bytes.size !in HEADER_SIZE + IV_SIZE + TAG_SIZE..MAX_SIZE || bytes[0] != FORMAT) throw RecordLostException()
        val buffer = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
        val revision = buffer.long
        val iv = ByteArray(IV_SIZE).also { buffer.get(it) }
        return Packed(revision, iv, ByteArray(buffer.remaining()).also { buffer.get(it) })
    }

    private fun associated(name: String, revision: Long): ByteArray =
        name.toByteArray(Charsets.UTF_8) + ByteBuffer.allocate(HEADER_SIZE).put(FORMAT).putLong(revision).array()

    override fun read(name: String): ByteArray? {
        val packed = packed(name) ?: return null
        // A failed check propagates: never return unauthenticated or substituted plaintext.
        return cipher(Cipher.DECRYPT_MODE, readKey(), packed.iv)
            .apply { updateAAD(associated(name, packed.revision)) }.doFinal(packed.sealed)
    }

    override fun revision(name: String): Long? = packed(name)?.revision

    override fun write(name: String, bytes: ByteArray, revision: Long) {
        try {
            check(directory.isDirectory || directory.mkdirs())
            val cipher = cipher(Cipher.ENCRYPT_MODE, key()).apply { updateAAD(associated(name, revision)) }
            val sealed = cipher.doFinal(bytes)
            val file = file(name)
            val stream = file.startWrite()
            try {
                stream.write(ByteBuffer.allocate(HEADER_SIZE).put(FORMAT).putLong(revision).array())
                stream.write(cipher.iv)
                stream.write(sealed)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } finally {
            bytes.fill(0)
        }
    }

    override fun names(): Set<String> = directory.listFiles().orEmpty().mapNotNull { file ->
        file.name.removeSuffix(".bak").removeSuffix(".new").takeIf { it.endsWith(".bin") }?.removeSuffix(".bin")
    }.filter(::isToken).toSet()

    override fun delete(name: String) { file(name).delete() }

    override fun destroyKey() { store().deleteEntry(alias) }

    override fun keyLost(): Boolean {
        if (names().isEmpty()) return false
        val key = store().getKey(alias, null) as? SecretKey ?: return true
        // Starting an operation tells a key invalidated for good from one only waiting for the user. The operation
        // is finished at once, so it does not hold one of the keystore's few operation slots.
        return try {
            Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }.doFinal(ByteArray(0))
            false
        } catch (error: KeyPermanentlyInvalidatedException) {
            true
        } catch (error: UserNotAuthenticatedException) {
            false
        }
    }

    companion object {
        /** How long after the user confirms it is them the key can be used. */
        const val AUTHENTICATION_SECONDS = 60

        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT: Byte = 2
        private const val HEADER_SIZE = 9
        private const val IV_SIZE = 12
        private const val TAG_SIZE = 16
        private const val MAX_SIZE = 8192 + HEADER_SIZE
    }
}

private fun isToken(name: String): Boolean =
    runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
