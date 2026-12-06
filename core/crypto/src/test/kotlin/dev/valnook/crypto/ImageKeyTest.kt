package dev.valnook.crypto

import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun pictureKey(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

private inline fun <reified T : Throwable> fails(block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return
        throw AssertionError("expected ${T::class.simpleName}, got $e", e)
    }
    throw AssertionError("expected ${T::class.simpleName}")
}

class ImageKeyTest {
    private val key = ImageKey.fromBytes(KeyId.parse("0123456789abcdef0123456789abcdef"), bytes(32, 0x51))
    private val other = ImageKey.fromBytes(KeyId.parse("fedcba9876543210fedcba9876543210"), bytes(32, 0x52))
    private val picture = ByteArray(3000) { (it * 7).toByte() }
    private val image = pictureKey(picture)
    private val second = ByteArray(1200) { (it * 13).toByte() }
    private val secondImage = pictureKey(second)

    @Test fun the_same_picture_under_the_same_key_gives_the_same_name_and_bytes() {
        assertEquals(key.name(image), key.name(image))
        assertTrue(Regex("[0-9a-f]{64}").matches(key.name(image)))
        assertNotEquals(image, key.name(image))
        val sealed = key.seal(image, picture)
        assertArrayEquals(sealed, key.seal(image, picture))
        assertEquals(picture.size + ImageKey.SEAL_OVERHEAD, sealed.size)
        assertArrayEquals(picture, key.open(image, sealed))
    }

    @Test fun a_key_stored_as_bytes_and_read_back_opens_what_it_sealed() {
        val sealed = key.seal(image, picture)
        val copy = key.copyBytes()
        ImageKey.fromBytes(key.id, copy).use { stored ->
            assertArrayEquals(picture, stored.open(image, sealed))
            assertEquals(key.name(image), stored.name(image))
        }
        // A copy: clearing it leaves the key as it was.
        copy.fill(0)
        assertArrayEquals(picture, key.open(image, sealed))
    }

    @Test fun another_key_or_another_picture_gives_other_names_and_bytes() {
        assertNotEquals(key.name(image), other.name(image))
        assertNotEquals(key.name(image), key.name(secondImage))
        assertFalse(key.seal(image, picture).contentEquals(other.seal(image, picture)))
    }

    @Test fun a_picture_does_not_open_with_another_key_under_another_picture_or_changed() {
        val sealed = key.seal(image, picture)
        fails<CorruptedDataException> { other.open(image, sealed) }
        // Swapped with another picture's file: the associated data names the picture.
        fails<CorruptedDataException> { key.open(secondImage, sealed) }
        for (i in listOf(0, 15, 16, sealed.size / 2, sealed.size - 1)) {
            val changed = sealed.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            fails<CorruptedDataException> { key.open(image, changed) }
        }
        fails<CorruptedDataException> { key.open(image, sealed.copyOf(sealed.size - 1)) }
        fails<CorruptedDataException> { key.open(image, ByteArray(0)) }
    }

    @Test fun a_list_opens_only_for_its_own_backup_and_key() {
        val list = "{\"protocolVersion\":2,\"images\":[\"$image\"]}".toByteArray()
        val sealed = key.sealList("backup-1", list)
        assertFalse(sealed.contentEquals(key.sealList("backup-1", list)))
        assertArrayEquals(list, key.openList("backup-1", sealed))
        fails<CorruptedDataException> { key.openList("backup-2", sealed) }
        fails<CorruptedDataException> { other.openList("backup-1", sealed) }
        val changed = sealed.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        fails<CorruptedDataException> { key.openList("backup-1", changed) }
    }

    @Test fun malformed_picture_keys_and_backup_ids_are_refused() {
        fails<IllegalArgumentException> { key.name(image.uppercase()) }
        fails<IllegalArgumentException> { key.seal("abc", picture) }
        fails<IllegalArgumentException> { key.sealList("", ByteArray(1)) }
        fails<IllegalArgumentException> { key.sealList("a b", ByteArray(1)) }
    }

    @Test fun a_closed_key_cannot_be_used() {
        val closing = ImageKey.generate()
        closing.close()
        fails<IllegalStateException> { closing.name(image) }
        fails<IllegalStateException> { closing.seal(image, picture) }
    }

    @Test fun generated_keys_avoid_taken_ids() {
        val taken = List(3) { KeyId.generate() }
        ImageKey.generate(taken).use { assertFalse(it.id in taken) }
    }
}

class KeyFileImageKeyTest {
    private val root = RootKey.fromBytes(bytes(32, 0x61))
    private val recovery = RecoveryKey.fromBytes(bytes(32, 0x62))
    private val wallet = WalletKeyPair.generate()
    private val file = KeyFixtures.newFile(root, recovery = recovery, wallet = wallet)
    private val picture = ByteArray(500) { it.toByte() }
    private val image = pictureKey(picture)

    private fun text(f: KeyFile) = f.encode().toString(Charsets.UTF_8)

    /** The name each generation of [f] gives the test picture: equal lists mean the same image keys. */
    private fun names(f: KeyFile, key: RootKey = root) = f.imageKeyIds.map { id ->
        f.openImageKey(key, id)!!.use { it.name(image) }
    }

    @Test fun a_new_file_has_one_generation_that_opens_only_with_its_root_key() {
        assertEquals(1, file.imageKeyIds.size)
        assertEquals(file.imageKeyIds.last(), file.currentImageKeyId)
        val read = KeyFile.parse(file.encode())
        assertTrue(read.verify(root))
        assertEquals(names(file), names(read))
        RootKey.fromBytes(bytes(32, 0x63)).use { stranger ->
            fails<CorruptedDataException> { read.openImageKey(stranger, read.currentImageKeyId!!) }
        }
        assertNull(read.openImageKey(root, KeyId.generate()))
    }

    @Test fun every_change_of_the_same_key_keeps_the_image_keys() {
        val before = names(file)
        val changed = listOf(
            Passphrase.derive("Another synthetic pass, 2".toCharArray(), KeyFixtures.cheap).use {
                file.withPassphrase(it, KeyFixtures.cheap, root, wallet)
            },
            RecoveryKey.generate().use { file.withRecoveryKey(it, root, wallet) },
            file.withStatus(KeyFileStatus.DISABLED, root),
            file.replacing(KeyFixtures.newFile(), root),
        )
        for (f in changed) {
            val read = KeyFile.parse(f.encode())
            assertTrue(read.verify(root))
            assertEquals(file.imageKeyIds, read.imageKeyIds)
            assertEquals(before, names(read))
        }
    }

    @Test fun turning_a_turned_off_file_on_again_starts_a_new_generation() {
        val off = file.withStatus(KeyFileStatus.DISABLED, root)
        val on = KeyFile.parse(off.withStatus(KeyFileStatus.ACTIVE, root).encode())
        assertTrue(on.verify(root))
        assertEquals(file.imageKeyIds, on.imageKeyIds.dropLast(1))
        assertNotEquals(file.currentImageKeyId, on.currentImageKeyId)
        assertEquals(names(file), names(on).dropLast(1))
    }

    @Test fun a_new_root_key_keeps_the_old_generations_locked_by_itself_and_adds_one() {
        val opened = file.imageKeyIds.map { file.openImageKey(root, it)!! }
        val newRoot = RootKey.fromBytes(bytes(32, 0x64))
        val rotated = try {
            KeyFixtures.newFile(newRoot, after = file, imageKeys = opened)
        } finally {
            opened.forEach { it.close() }
        }
        val read = KeyFile.parse(rotated.encode())
        assertTrue(read.verify(newRoot))
        assertEquals(2, read.imageKeyIds.size)
        assertEquals(file.imageKeyIds, read.imageKeyIds.take(1))
        assertEquals(names(file), names(read, newRoot).take(1))
        // The old root key opens none of the new file's locks: they are bound to the new root key and its id.
        fails<CorruptedDataException> { read.openImageKey(root, read.imageKeyIds.first()) }
    }

    @Test fun a_file_without_image_keys_reads_as_none_and_can_gain_one() {
        val old = text(file).replace(Regex(",\"imageKeys\":\\[([^\\[]*?)]"), "")
        val read = KeyFile.parse(old.toByteArray())
        assertTrue(read.imageKeyIds.isEmpty())
        assertNull(read.currentImageKeyId)
        // The signature covered the field, so the file without it no longer verifies; a genuine old file was signed
        // without it (see KeyFileFixtureTest).
        assertFalse(read.verify(root))
        val gained = file.withStatus(KeyFileStatus.DISABLED, root).withNewImageKey(root)
        assertEquals(2, gained.imageKeyIds.size)
        assertTrue(KeyFile.parse(gained.encode()).verify(root))
    }

    @Test fun changed_removed_or_foreign_image_keys_fail_the_signature() {
        val json = text(file)
        val other = KeyFixtures.newFile()
        val otherEntry = Regex("\"imageKeys\":\\[([^\\[]*?)]").find(text(other))!!.value
        val ownEntry = Regex("\"imageKeys\":\\[([^\\[]*?)]").find(json)!!.value
        val id = file.currentImageKeyId!!.hex
        val edits = listOf(
            json.replace(id, KeyId.generate().hex),
            json.replace(ownEntry, otherEntry),
            json.replace(",$ownEntry", ""),
        )
        for (edit in edits) {
            val read = KeyFile.parse(edit.toByteArray())
            assertFalse(edit, read.verify(root))
        }
    }

    @Test fun malformed_image_key_lists_are_incompatible() {
        val json = text(file)
        val ownEntry = Regex("\"imageKeys\":\\[([^\\[]*?)]").find(json)!!
        val item = ownEntry.groupValues[1]
        val tooMany = List(KeyFile.MAX_IMAGE_KEYS + 1) { item }.joinToString(",")
        val bad = listOf(
            json.replace(ownEntry.value, "\"imageKeys\":[]"),
            json.replace(ownEntry.value, "\"imageKeys\":[$item,$item]"),
            json.replace(ownEntry.value, "\"imageKeys\":[$tooMany]"),
            json.replace(item, item.replace("\"lock\":\"", "\"lock\":\"AAAA")),
            json.replace(item, item.replace("\"id\":\"", "\"id\":\"x")),
            json.replace(item, item.replace("}", ",\"extra\":1}")),
        )
        for (edit in bad) fails<IncompatibleFormatException> { KeyFile.parse(edit.toByteArray()) }
    }
}
