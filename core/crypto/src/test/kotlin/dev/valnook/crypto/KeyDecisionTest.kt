package dev.valnook.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        floor: Long? = cached?.revision,
        changing: Boolean = false,
    ) = LocalKeyState(enabled = true, keyId = keyId, root = root, cached = cached, floor = floor, uploaded = uploaded,
        changing = changing, disabling = disabling, rotatingTo = rotatingTo)

    private fun present(f: KeyFile) = RemoteKeyFile.Present(KeyFile.parse(f.encode()))

    private fun pause(decision: KeyDecision): KeyPauseReason = (decision as KeyDecision.Pause).reason

    /** Results a file that fails the signature may never produce. */
    private fun assertOnlyPauses(decision: KeyDecision) {
        assertTrue("$decision", decision is KeyDecision.Pause)
    }

    @Test fun encryption_off() {
        val off = LocalKeyState.OFF
        assertSame(KeyDecision.BackupPlain, KeyDecisions.decide(off, RemoteKeyFile.Absent))
        assertEquals(KeyPauseReason.KEY_REQUIRED, pause(KeyDecisions.decide(off, present(file))))
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(off, RemoteKeyFile.Unreadable)))
    }

    @Test fun an_off_device_backs_up_in_the_clear_only_into_the_turned_off_file_it_accepted() {
        val disabled = file.withStatus(KeyFileStatus.DISABLED, root)
        val accepted = LocalKeyState(enabled = false, acknowledgedDisabled = KeyFile.parse(disabled.encode()))
        assertSame(KeyDecision.BackupPlain, KeyDecisions.decide(accepted, present(disabled)))
        // Without having accepted it, or with another one in the folder (anyone with access could put a forged,
        // unsigned one there), the device waits for the user instead of uploading in the clear.
        assertEquals(KeyPauseReason.DISABLED_UNCONFIRMED, pause(KeyDecisions.decide(LocalKeyState.OFF, present(disabled))))
        val forged = KeyFixtures.newFile(RootKey.generate(), keyId).withStatus(KeyFileStatus.DISABLED, RootKey.generate())
        assertEquals(KeyPauseReason.DISABLED_UNCONFIRMED, pause(KeyDecisions.decide(accepted, present(forged))))
        // An active file older than the accepted one is an old file put back.
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(accepted, present(file))))
    }

    @Test fun a_newer_file_ends_the_acceptance_of_a_turned_off_one() {
        val disabled = file.withStatus(KeyFileStatus.DISABLED, root)
        val accepted = LocalKeyState(enabled = false, acknowledgedDisabled = disabled)
        val reenabled = disabled.withStatus(KeyFileStatus.ACTIVE, root)
        assertTrue(KeyDecisions.supersedesAcknowledged(accepted, present(reenabled)))
        // Another file of the same age as well; the accepted file itself, an older one or none do not.
        val sameAge = KeyFixtures.newFile(after = file)
        assertEquals(disabled.revision, sameAge.revision)
        assertTrue(KeyDecisions.supersedesAcknowledged(accepted, present(sameAge)))
        assertFalse(KeyDecisions.supersedesAcknowledged(accepted, present(KeyFile.parse(disabled.encode()))))
        assertFalse(KeyDecisions.supersedesAcknowledged(accepted, present(file)))
        assertFalse(KeyDecisions.supersedesAcknowledged(accepted, RemoteKeyFile.Absent))
        assertFalse(KeyDecisions.supersedesAcknowledged(LocalKeyState.OFF, present(reenabled)))
    }

    @Test fun revisions_only_go_up() {
        assertEquals(1L, file.revision)
        val changed = file.withStatus(KeyFileStatus.DISABLED, root).withStatus(KeyFileStatus.ACTIVE, root)
        assertEquals(3L, changed.revision)
        val rotated = KeyFixtures.newFile(after = changed)
        assertEquals(4L, rotated.revision)
        // An old, validly signed file put back after a newer one was taken: never adopted, and never the reason for
        // joining another key either.
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(on(cached = changed), present(file))))
        val oldForeign = KeyFixtures.newFile()
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(on(cached = changed), present(oldForeign))))
        // The same revision with other content is two devices changing at once: the signed one in the folder wins.
        val sibling = WalletKeyPair.open(file, recovery).use { pair ->
            Passphrase.derive("Another synthetic pass".toCharArray(), KeyFixtures.cheap).use {
                file.withPassphrase(it, KeyFixtures.cheap, root, pair)
            }
        }
        val other = WalletKeyPair.open(file, recovery).use { pair ->
            Passphrase.derive("Yet another synthetic".toCharArray(), KeyFixtures.cheap).use {
                file.withPassphrase(it, KeyFixtures.cheap, root, pair)
            }
        }
        assertEquals(sibling.revision, other.revision)
        assertTrue(KeyDecisions.decide(on(cached = sibling), present(other)) is KeyDecision.Adopt)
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
        // Another key's turned-off file: nothing to join; the user turns off here or keeps encrypting with this key.
        val otherRoot = RootKey.generate()
        val turnedOff = KeyFixtures.newFile(otherRoot).withStatus(KeyFileStatus.DISABLED, otherRoot)
        assertEquals(KeyPauseReason.DISABLED_ELSEWHERE,
            pause(KeyDecisions.decide(on(uploaded = false), present(turnedOff))))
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

    @Test fun an_older_file_counts_as_put_back_only_in_the_folder_this_device_took_its_file_from() {
        val changed = file.withStatus(KeyFileStatus.DISABLED, root).withStatus(KeyFileStatus.ACTIVE, root)
        val otherFolders = KeyFixtures.newFile()
        assertEquals(KeyPauseReason.TAMPERED, pause(KeyDecisions.decide(on(cached = changed), present(otherFolders))))
        // Another folder, with its own revisions: its file of another key asks for that key.
        assertEquals(KeyPauseReason.KEY_REQUIRED,
            pause(KeyDecisions.decide(on(cached = changed, floor = null), present(otherFolders))))
    }

    @Test fun a_change_still_on_its_way_settles_before_another_file_is_taken() {
        val relocked = file.withRecoveryKey(RecoveryKey.generate(), root, wallet)
        assertTrue(KeyDecisions.decide(on(), present(relocked)) is KeyDecision.Adopt)
        assertSame(KeyDecision.FinishOwnOperation, KeyDecisions.decide(on(changing = true), present(relocked)))
        // Its own file, as it was, backs up as usual.
        assertSame(KeyDecision.BackupEncrypted, KeyDecisions.decide(on(changing = true), present(file)))
        // A file failing the signature still only pauses.
        assertOnlyPauses(KeyDecisions.decide(on(changing = true), present(KeyFixtures.newFile(keyId = keyId))))
        // Nothing cached to write: taking the folder's file is the way out, not waiting on it forever.
        assertTrue(KeyDecisions.decide(on(cached = null, changing = true), present(relocked)) is KeyDecision.Adopt)
    }
}
