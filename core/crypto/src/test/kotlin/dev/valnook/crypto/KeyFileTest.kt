package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared synthetic keys for key file tests; cheap Argon2 settings keep them fast. */
internal object KeyFixtures {
    val cheap = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, bytes(16, 0x11))
    val passphrase = "Synthetic test pass, 1".toCharArray()

    fun newFile(
        root: RootKey = RootKey.generate(),
        keyId: KeyId = KeyId.generate(),
        recovery: RecoveryKey = RecoveryKey.generate(),
        wallet: WalletKeyPair = WalletKeyPair.generate(),
        after: KeyFile? = null,
        imageKeys: List<ImageKey> = emptyList(),
    ): KeyFile = Passphrase.derive(passphrase, cheap).use {
        KeyFile.create(root, keyId, cheap, it, recovery, wallet, after = after, imageKeys = imageKeys)
    }
}

class KeyFileTest {
    private val root = RootKey.fromBytes(bytes(32, 0x41))
    private val keyId = KeyId.parse("00112233445566778899aabbccddeeff")
    private val recovery = RecoveryKey.fromBytes(bytes(32, 0x31))
    private val wallet = WalletKeyPair.generate()
    private val file = KeyFixtures.newFile(root, keyId, recovery, wallet)

    private fun text(f: KeyFile = file) = f.encode().toString(Charsets.UTF_8)

    private fun assertIncompatible(text: String) {
        try {
            KeyFile.parse(text.toByteArray())
            throw AssertionError("parsed: $text")
        } catch (_: IncompatibleFormatException) {
        }
    }

    @Test fun round_trips_and_verifies_with_its_root_key() {
        val read = KeyFile.parse(file.encode())
        assertTrue(read.verify(root))
        assertTrue(read.sameAs(file))
        assertEquals(keyId, read.keyId)
        assertEquals(KeyFileStatus.ACTIVE, read.status)
        assertEquals(KeyFixtures.cheap, read.kdf)
        assertArrayEquals(wallet.publicKey, read.walletPublicKey)
        assertFalse(read.verify(RootKey.fromBytes(bytes(32, 0x42))))
    }

    @Test fun whitespace_does_not_change_the_signed_content() {
        val spaced = text().replace(",", ",\n  ").replace(":", ": ")
        val read = KeyFile.parse(spaced.toByteArray())
        assertTrue(read.verify(root))
        assertTrue(read.sameAs(file))
    }

    @Test fun both_secrets_open_the_root_key_and_the_wallet_key() {
        Passphrase.derive(KeyFixtures.passphrase, file.kdf).use { key ->
            assertArrayEquals(root.copyBytes(), file.openRoot(key).copyBytes())
            WalletKeyPair.open(file, key).use { assertArrayEquals(wallet.publicKey, it.publicKey) }
        }
        assertArrayEquals(root.copyBytes(), file.openRoot(recovery).copyBytes())
        WalletKeyPair.open(file, recovery).use { assertArrayEquals(wallet.publicKey, it.publicKey) }
        try {
            file.openRoot(RecoveryKey.fromBytes(bytes(32, 0x32)))
            throw AssertionError("opened")
        } catch (_: WrongSecretException) {
        }
    }

    @Test fun any_changed_field_fails_the_signature() {
        val json = text()
        val other = KeyFixtures.newFile(root, keyId)
        val otherJson = text(other)
        fun field(json: String, name: String) = Regex("\"$name\":\"([^\"]*)\"").find(json)!!.groupValues[1]
        val edits = listOf(
            json.replace("\"active\"", "\"disabled\""),
            json.replace(field(json, "walletPublicKey"), field(otherJson, "walletPublicKey")),
            json.replace(field(json, "passphraseRoot"), field(otherJson, "passphraseRoot")),
            json.replace(field(json, "recoveryWallet"), field(otherJson, "recoveryWallet")),
            json.replace("\"iterations\":1", "\"iterations\":2"),
            json.replace("\"revision\":1", "\"revision\":7"),
        )
        for (edited in edits) {
            assertTrue(edited != json)
            assertFalse(edited, KeyFile.parse(edited.toByteArray()).verify(root))
        }
        // A file signed by another root key under the same id.
        val foreign = KeyFixtures.newFile(RootKey.generate(), keyId)
        assertFalse(KeyFile.parse(foreign.encode()).verify(root))
    }

    @Test fun a_file_replacing_another_keys_goes_on_from_the_higher_revision() {
        val otherRoot = RootKey.generate()
        var other = KeyFixtures.newFile(otherRoot)
        repeat(3) { other = other.withStatus(KeyFileStatus.DISABLED, otherRoot) }
        val replacing = file.replacing(other, root)
        assertEquals(other.revision + 1, replacing.revision)
        assertEquals(KeyFileStatus.ACTIVE, replacing.status)
        assertEquals(keyId, replacing.keyId)
        assertTrue(replacing.verify(root))
        Passphrase.derive(KeyFixtures.passphrase, replacing.kdf).use { key ->
            assertArrayEquals(root.copyBytes(), replacing.openRoot(key).copyBytes())
        }
        // Over an older file it still moves on from its own revision.
        assertEquals(replacing.revision + 1, replacing.replacing(KeyFixtures.newFile(otherRoot), root).revision)
        try {
            file.replacing(other, otherRoot)
            throw AssertionError("signed with another root key")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun relocking_keeps_the_root_key_and_signs_again() {
        val newKdf = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, bytes(16, 0x22))
        val newPass = "Another synthetic pass".toCharArray()
        val newRecovery = RecoveryKey.generate()
        val changed = WalletKeyPair.open(file, recovery).use { pair ->
            Passphrase.derive(newPass, newKdf).use { file.withPassphrase(it, newKdf, root, pair) }
                .withRecoveryKey(newRecovery, root, pair)
        }
        assertTrue(changed.verify(root))
        assertFalse(changed.sameAs(file))
        assertEquals(newKdf, changed.kdf)
        Passphrase.derive(newPass, changed.kdf).use { key ->
            assertArrayEquals(root.copyBytes(), changed.openRoot(key).copyBytes())
            WalletKeyPair.open(changed, key).close()
        }
        assertArrayEquals(root.copyBytes(), changed.openRoot(newRecovery).copyBytes())
        try {
            changed.openRoot(recovery)
            throw AssertionError("old recovery key opened the new file")
        } catch (_: WrongSecretException) {
        }
        val disabled = changed.withStatus(KeyFileStatus.DISABLED, root)
        assertEquals(KeyFileStatus.DISABLED, KeyFile.parse(disabled.encode()).status)
        assertTrue(disabled.verify(root))
    }

    @Test fun a_wallet_lock_of_another_pair_is_detected() {
        // Locks of another wallet key under the same id and secret open, but do not match the signed public key.
        val other = KeyFixtures.newFile(root, keyId, recovery)
        fun field(json: String, name: String) = Regex("\"$name\":\"([^\"]*)\"").find(json)!!.groupValues[1]
        val mixed = text().replace(field(text(), "recoveryWallet"), field(text(other), "recoveryWallet"))
        try {
            WalletKeyPair.open(KeyFile.parse(mixed.toByteArray()), recovery)
            throw AssertionError("opened")
        } catch (_: CorruptedDataException) {
        }
    }

    @Test fun unknown_versions_fields_and_sizes_are_incompatible() {
        val json = text()
        assertIncompatible(json.replace("\"formatVersion\":1", "\"formatVersion\":2"))
        assertIncompatible(json.replace("\"active\"", "\"paused\""))
        assertIncompatible(json.dropLast(1) + ",\"extra\":1}")
        assertIncompatible(json.replace(Regex(",\"mac\":\"[^\"]*\""), ""))
        assertIncompatible(json.replace("\"memoryKib\":19456", "\"memoryKib\":1048576"))
        assertIncompatible(json.replace("\"revision\":1", "\"revision\":0"))
        assertIncompatible(json.replace("\"revision\":1", "\"revision\":9007199254740992"))
        assertIncompatible(json.replace(Regex("\"revision\":1,"), ""))
        assertIncompatible(json.replace(encodeBase64(file.walletPublicKey), encodeBase64(ByteArray(31))))
        assertIncompatible("{}")
        assertIncompatible(" ".repeat(KeyFile.MAX_SIZE + 1))
    }

    @Test fun new_locks_take_only_the_keys_the_file_locks() {
        val cheap = KeyFixtures.cheap
        Passphrase.derive("Synthetic other pass, 2".toCharArray(), cheap).use { key ->
            WalletKeyPair.generate().use { other ->
                assertThrows { file.withPassphrase(key, cheap, root, other) }
            }
            RootKey.generate().use { other -> assertThrows { file.withPassphrase(key, cheap, other, wallet) } }
            assertTrue(file.withPassphrase(key, cheap, root, wallet).verify(root))
        }
        RecoveryKey.generate().use { newRecovery ->
            WalletKeyPair.generate().use { other -> assertThrows { file.withRecoveryKey(newRecovery, root, other) } }
        }
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
            throw AssertionError("accepted")
        } catch (_: IllegalArgumentException) {
        }
    }
}
