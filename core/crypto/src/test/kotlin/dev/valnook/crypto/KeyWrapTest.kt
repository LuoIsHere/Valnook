package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyWrapTest {
    private val keyId = KeyId.parse("0123456789abcdef0123456789abcdef")
    private val otherId = KeyId.parse("fedcba9876543210fedcba9876543210")
    private val passphrase = PassphraseKey(bytes(32, 0x21))
    private val wrongPassphrase = PassphraseKey(bytes(32, 0x22))
    private val recovery = RecoveryKey.fromBytes(bytes(32, 0x31))
    private val wrongRecovery = RecoveryKey.fromBytes(bytes(32, 0x32))
    private val root = RootKey.fromBytes(bytes(32, 0x41))
    private val walletPrivate = bytes(32, 0x51)

    private fun assertWrong(block: () -> Unit) {
        try {
            block()
            throw AssertionError("lock opened")
        } catch (_: WrongSecretException) {
        }
    }

    @Test fun root_key_opens_with_the_secret_it_was_locked_with() {
        for (secret in listOf(passphrase, recovery)) {
            val sealed = KeyWrap.sealRoot(secret, keyId, root)
            assertEquals(12 + 32 + 16, sealed.size)
            val opened = KeyWrap.openRoot(secret, keyId, sealed)
            assertArrayEquals(root.copyBytes(), opened.copyBytes())
        }
    }

    @Test fun wallet_key_opens_with_the_secret_it_was_locked_with() {
        for (secret in listOf(passphrase, recovery)) {
            val sealed = KeyWrap.seal(secret, WrapPurpose.WALLET, keyId, walletPrivate)
            assertArrayEquals(walletPrivate, KeyWrap.open(secret, WrapPurpose.WALLET, keyId, sealed))
        }
    }

    @Test fun every_lock_uses_a_new_iv() {
        val first = KeyWrap.sealRoot(passphrase, keyId, root)
        val second = KeyWrap.sealRoot(passphrase, keyId, root)
        assertEquals(false, first.contentEquals(second))
    }

    @Test fun wrong_passphrase_or_recovery_key_is_rejected() {
        val byPassphrase = KeyWrap.sealRoot(passphrase, keyId, root)
        val byRecovery = KeyWrap.sealRoot(recovery, keyId, root)
        assertWrong { KeyWrap.openRoot(wrongPassphrase, keyId, byPassphrase) }
        assertWrong { KeyWrap.openRoot(wrongRecovery, keyId, byRecovery) }
    }

    @Test fun a_lock_moved_to_another_purpose_secret_type_or_key_id_does_not_open() {
        val rootLock = KeyWrap.seal(passphrase, WrapPurpose.ROOT, keyId, root.copyBytes())
        val walletLock = KeyWrap.seal(passphrase, WrapPurpose.WALLET, keyId, walletPrivate)
        assertWrong { KeyWrap.open(passphrase, WrapPurpose.WALLET, keyId, rootLock) }
        assertWrong { KeyWrap.open(passphrase, WrapPurpose.ROOT, keyId, walletLock) }
        assertWrong { KeyWrap.open(passphrase, WrapPurpose.ROOT, otherId, rootLock) }

        // Same 32 bytes behind both secret types: the label still keeps their locks apart.
        val sameBytesRecovery = RecoveryKey.fromBytes(bytes(32, 0x21))
        assertWrong { KeyWrap.open(sameBytesRecovery, WrapPurpose.ROOT, keyId, rootLock) }
    }

    @Test fun any_changed_byte_is_rejected() {
        val sealed = KeyWrap.sealRoot(passphrase, keyId, root)
        for (i in sealed.indices) {
            val changed = sealed.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertWrong { KeyWrap.openRoot(passphrase, keyId, changed) }
        }
    }

    @Test(expected = IncompatibleFormatException::class)
    fun a_truncated_lock_is_incompatible() {
        KeyWrap.openRoot(passphrase, keyId, ByteArray(28))
    }
}
