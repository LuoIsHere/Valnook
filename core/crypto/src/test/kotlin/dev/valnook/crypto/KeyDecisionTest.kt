package dev.valnook.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyDecisionTest {
    private val root = RootKey.generate()
    private val keyId = KeyId.generate()
    private val recovery = RecoveryKey.generate()
    private val wallet = WalletKeyPair.generate()
    private val file = KeyFixtures.newFile(root, keyId, recovery, wallet)

    private fun on(
        cached: KeyFile? = file,
        uploaded: Boolean = true,
        root: RootKey? = this.root,
        disabling: Boolean = false,
        rotatingTo: KeyId? = null,
    ) = LocalKeyState(true, keyId, root, cached, uploaded, disabling, rotatingTo)

    private fun present(f: KeyFile) = RemoteKeyFile.Present(KeyFile.parse(f.encode()))

    private fun pause(decision: KeyDecision): KeyPauseReason = (decision as KeyDecision.Pause).reason

    /** Results a file that fails the signature may never produce. */
    private fun assertOnlyPauses(decision: KeyDecision) {
        assertTrue("$decision", decision is KeyDecision.Pause)
    }

    @Test fun encryption_off() {
        val off = LocalKeyState.OFF
        assertSame(KeyDecision.BackupPlain, KeyDecisions.decide(off, RemoteKeyFile.Absent))
        assertSame(KeyDecision.BackupPlain,
            KeyDecisions.decide(off, present(file.withStatus(KeyFileStatus.DISABLED, root))))
        assertEquals(KeyPauseReason.KEY_REQUIRED, pause(KeyDecisions.decide(off, present(file))))
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(off, RemoteKeyFile.Unreadable)))
    }

    @Test fun encryption_on_with_a_matching_or_updated_file() {
        assertSame(KeyDecision.BackupEncrypted, KeyDecisions.decide(on(), present(file)))
        // Another device changed the passphrase: same id, signed, new content.
        val changed = WalletKeyPair.open(file, recovery).use { pair ->
            Passphrase.derive("Another synthetic pass".toCharArray(), KeyFixtures.cheap).use {
                file.withPassphrase(it, KeyFixtures.cheap, root, pair)
            }
        }
        val adopt = KeyDecisions.decide(on(), present(changed)) as KeyDecision.Adopt
        assertTrue(adopt.file.sameAs(changed))
        // Without a cache yet (first run after a restore), a signed file is adopted too.
        assertTrue(KeyDecisions.decide(on(cached = null), present(file)) is KeyDecision.Adopt)
    }

    @Test fun encryption_on_with_a_missing_file() {
        assertSame(KeyDecision.UploadFirst, KeyDecisions.decide(on(uploaded = false), RemoteKeyFile.Absent))
        assertEquals(KeyPauseReason.MISSING, pause(KeyDecisions.decide(on(), RemoteKeyFile.Absent)))
    }

    @Test fun disabled_elsewhere_pauses_and_own_turn_off_finishes() {
        val disabled = present(file.withStatus(KeyFileStatus.DISABLED, root))
        assertEquals(KeyPauseReason.DISABLED_ELSEWHERE, pause(KeyDecisions.decide(on(), disabled)))
        assertSame(KeyDecision.FinishOwnOperation, KeyDecisions.decide(on(disabling = true), disabled))
        assertSame(KeyDecision.FinishOwnOperation, KeyDecisions.decide(on(disabling = true), present(file)))
    }

    @Test fun another_root_key_asks_for_its_passphrase_unless_it_is_our_rotation() {
        val other = KeyFixtures.newFile()
        assertEquals(KeyPauseReason.KEY_REQUIRED, pause(KeyDecisions.decide(on(), present(other))))
        assertSame(KeyDecision.FinishOwnOperation, KeyDecisions.decide(on(rotatingTo = other.keyId), present(other)))
        // A rotation to some other id does not excuse a foreign file.
        assertEquals(KeyPauseReason.KEY_REQUIRED,
            pause(KeyDecisions.decide(on(rotatingTo = KeyId.generate()), present(other))))
        // Two devices turned encryption on one after another: the second finds the first one's file.
        val first = KeyFixtures.newFile()
        assertEquals(KeyPauseReason.KEY_REQUIRED, pause(KeyDecisions.decide(on(uploaded = false), present(first))))
    }

    @Test fun forged_or_unreadable_files_only_pause() {
        val foreignRoot = RootKey.generate()
        // Forged "disabled" under our id, signed with another key.
        val forgedDisabled = KeyFixtures.newFile(foreignRoot, keyId).withStatus(KeyFileStatus.DISABLED, foreignRoot)
        // Our file with one byte of the signed content changed.
        val json = file.encode().toString(Charsets.UTF_8)
        val flipped = json.replace("\"active\"", "\"disabled\"")
        // Our file with another wallet public key.
        val otherWallet = encodeBase64(WalletKeyPair.generate().publicKey)
        val swappedWallet = json.replace(encodeBase64(file.walletPublicKey), otherWallet)
        for (remote in listOf(
            present(forgedDisabled),
            RemoteKeyFile.Present(KeyFile.parse(flipped.toByteArray())),
            RemoteKeyFile.Present(KeyFile.parse(swappedWallet.toByteArray())),
            RemoteKeyFile.Unreadable,
        )) {
            for (local in listOf(on(), on(disabling = true), on(uploaded = false))) {
                val decision = KeyDecisions.decide(local, remote)
                assertOnlyPauses(decision)
                assertEquals(KeyPauseReason.TAMPERED, pause(decision))
            }
        }
    }

    @Test fun an_unreadable_keystore_copy_pauses_first() {
        for (remote in listOf(RemoteKeyFile.Absent, present(file), RemoteKeyFile.Unreadable)) {
            assertEquals(KeyPauseReason.KEY_UNAVAILABLE, pause(KeyDecisions.decide(on(root = null), remote)))
        }
    }

    @Test fun restore_key_rules() {
        val other = KeyId.generate()
        fun need(d: RestoreKeyDecision) = (d as RestoreKeyDecision.NeedSecret).afterUnlock
        for (source in RestoreSource.entries) {
            assertSame(RestoreKeyDecision.UseLocalKey, KeyDecisions.forRestore(on(), keyId, source))
        }
        assertEquals(AfterUnlock.SAVE, need(KeyDecisions.forRestore(LocalKeyState.OFF, keyId, RestoreSource.CLOUD)))
        assertEquals(AfterUnlock.ASK_OVERWRITE, need(KeyDecisions.forRestore(on(), other, RestoreSource.CLOUD)))
        assertEquals(AfterUnlock.SAVE, need(KeyDecisions.forRestore(on(root = null), keyId, RestoreSource.CLOUD)))
        assertEquals(AfterUnlock.KEEP_LOCAL, need(KeyDecisions.forRestore(on(), other, RestoreSource.LOCAL_FILE)))
        assertEquals(AfterUnlock.KEEP_LOCAL,
            need(KeyDecisions.forRestore(LocalKeyState.OFF, keyId, RestoreSource.LOCAL_FILE)))
    }
}
