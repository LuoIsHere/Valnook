package dev.valnook.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupContainerTest {
    private val cheap = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, bytes(16, 0x5a))
    private val passphrase = "Synthetic test pass, 1".toCharArray()
    private val root = RootKey.fromBytes(bytes(32, 0x41))
    private val keyId = KeyId.parse("00112233445566778899aabbccddeeff")
    private val recovery = RecoveryKey.fromBytes(bytes(32, 0x31))
    private val createdAt = Instant.parse("2026-11-29T08:30:00Z")
    private val header: ContainerHeader by lazy {
        Passphrase.derive(passphrase, cheap).use { key ->
            ContainerHeader.create(
                keyId, cheap, KeyWrap.sealRoot(key, keyId, root), KeyWrap.sealRoot(recovery, keyId, root),
                "backup-0001", createdAt)
        }
    }

    /** Plaintext bytes in the first Tink segment: 1 MiB segment - 16-byte tag - 40-byte stream header. */
    private val firstSegment = BackupContainer.SEGMENT_SIZE - 16 - 40

    private fun encrypt(plain: ByteArray, with: ContainerHeader = header): ByteArray =
        ByteArrayOutputStream().also { BackupContainer.encrypt(ByteArrayInputStream(plain), it, with, root) }
            .toByteArray()

    private fun decrypt(file: ByteArray, key: RootKey = root): ByteArray =
        ByteArrayOutputStream().also { BackupContainer.decrypt(ByteArrayInputStream(file), it, key) }.toByteArray()

    private fun assertCorrupted(file: ByteArray) {
        try {
            decrypt(file)
            throw AssertionError("decrypted")
        } catch (_: CorruptedDataException) {
        }
    }

    private fun assertIncompatible(file: ByteArray, case: String = "") {
        try {
            decrypt(file)
            throw AssertionError("$case: decrypted")
        } catch (_: IncompatibleFormatException) {
        } catch (e: CorruptedDataException) {
            throw AssertionError("$case: corrupted instead of incompatible", e)
        }
    }

    @Test fun round_trips_empty_one_segment_and_many_segments() {
        val random = Random(7)
        for (size in listOf(0, 1, firstSegment - 1, firstSegment, firstSegment + 1, 3 * BackupContainer.SEGMENT_SIZE + 17)) {
            val plain = random.nextBytes(size)
            assertArrayEquals("size $size", plain, decrypt(encrypt(plain)))
        }
    }

    @Test fun header_reads_back_with_its_fields() {
        val read = BackupContainer.readHeader(ByteArrayInputStream(encrypt(ByteArray(10))))
        assertEquals(keyId, read.keyId)
        assertEquals(cheap, read.kdf)
        assertEquals("backup-0001", read.backupId)
        assertEquals(createdAt, read.createdAt)
        assertArrayEquals(header.passphraseRoot, read.passphraseRoot)
        assertArrayEquals(header.recoveryRoot, read.recoveryRoot)
    }

    @Test fun sniff_tells_zip_from_encrypted() {
        assertEquals(ContainerKind.ENCRYPTED, BackupContainer.sniff(encrypt(ByteArray(4)).copyOf(8)))
        assertEquals(ContainerKind.PLAIN_ZIP, BackupContainer.sniff(byteArrayOf(0x50, 0x4b, 3, 4, 20, 0, 0, 0)))
        assertEquals(ContainerKind.UNKNOWN, BackupContainer.sniff(byteArrayOf(0x50, 0x4b)))
        assertEquals(ContainerKind.UNKNOWN, BackupContainer.sniff("VALNOOK".toByteArray()))
        assertEquals(ContainerKind.UNKNOWN, BackupContainer.sniff("SQLite format 3".toByteArray()))
    }

    @Test fun the_root_key_opens_with_the_passphrase_or_the_recovery_key() {
        val read = BackupContainer.readHeader(ByteArrayInputStream(encrypt(ByteArray(10))))
        assertArrayEquals(root.copyBytes(), BackupContainer.unlockWithPassphrase(read, passphrase).copyBytes())
        assertArrayEquals(root.copyBytes(), BackupContainer.unlockWithRecoveryKey(read, recovery).copyBytes())
        try {
            BackupContainer.unlockWithPassphrase(read, "Synthetic test pass, 2".toCharArray())
            throw AssertionError("opened")
        } catch (_: WrongSecretException) {
        }
        try {
            BackupContainer.unlockWithRecoveryKey(read, RecoveryKey.fromBytes(bytes(32, 0x32)))
            throw AssertionError("opened")
        } catch (_: WrongSecretException) {
        }
    }

    @Test fun a_changed_backup_id_or_time_in_the_header_is_detected() {
        val file = encrypt(Random(1).nextBytes(5000))
        for ((from, to) in listOf("backup-0001" to "backup-0002", "2026-11-29T08:30:00Z" to "2026-11-30T08:30:00Z")) {
            val text = String(file, Charsets.ISO_8859_1)
            assertTrue(from in text)
            assertCorrupted(text.replace(from, to).toByteArray(Charsets.ISO_8859_1))
        }
    }

    @Test fun any_changed_header_byte_never_decrypts() {
        val file = encrypt(Random(2).nextBytes(100))
        for (i in header.prefix.indices) {
            val changed = file.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            try {
                decrypt(changed)
                throw AssertionError("byte $i: decrypted")
            } catch (_: CorruptedDataException) {
            } catch (_: IncompatibleFormatException) {
            }
        }
    }

    @Test fun changed_cut_or_extended_ciphertext_is_detected() {
        val file = encrypt(Random(3).nextBytes(2 * BackupContainer.SEGMENT_SIZE + 100))
        val bodyStart = header.prefix.size
        for (i in listOf(bodyStart, bodyStart + 41, bodyStart + BackupContainer.SEGMENT_SIZE + 5, file.size - 1)) {
            assertCorrupted(file.copyOf().also { it[i] = (it[i].toInt() xor 0x80).toByte() })
        }
        assertCorrupted(file.copyOf(file.size - 1))
        assertCorrupted(file.copyOf(bodyStart + 2 * BackupContainer.SEGMENT_SIZE))
        assertCorrupted(file.copyOf(bodyStart + BackupContainer.SEGMENT_SIZE))
        assertCorrupted(file.copyOf(bodyStart + 10))
        assertCorrupted(file + byteArrayOf(0))
    }

    @Test fun another_root_key_is_detected() {
        try {
            decrypt(encrypt(ByteArray(100)), RootKey.fromBytes(bytes(32, 0x42)))
            throw AssertionError("decrypted")
        } catch (_: CorruptedDataException) {
        }
    }

    @Test fun a_file_cut_inside_the_header_is_corrupted() {
        val file = encrypt(ByteArray(100))
        assertCorrupted(file.copyOf(5))
        assertCorrupted(file.copyOf(header.prefix.size - 1))
    }

    @Test fun other_versions_lengths_and_header_fields_are_incompatible() {
        val file = encrypt(ByteArray(100))
        assertIncompatible(file.copyOf().also { it[8] = 2 })
        assertIncompatible(file.copyOf().also { it[0] = 'X'.code.toByte() })
        assertIncompatible(file.copyOf().also { it[9] = 0; it[10] = 0 })
        assertIncompatible(file.copyOf().also { it[9] = 0x40; it[10] = 1 })

        val json = String(header.prefix.copyOfRange(11, header.prefix.size), Charsets.UTF_8)
        val edits = listOf(
            json.dropLast(1) + ",\"extra\":1}",
            json.replace(",\"backupId\":\"backup-0001\"", ""),
            json.replace("\"argon2id\"", "\"argon2i\""),
            json.replace("\"memoryKib\":19456", "\"memoryKib\":524288"),
            json.replace("\"backupId\":\"backup-0001\"", "\"backupId\":\"../x y\""),
            json.replace("2026-11-29T08:30:00Z", "yesterday"),
            json.replace(encodeBase64(header.recoveryRoot), encodeBase64(header.recoveryRoot.copyOf(59))),
            "[]",
        )
        edits.forEachIndexed { index, edited ->
            assertTrue("edit $index changed nothing", edited != json)
            assertIncompatible(
                BackupContainer.prefixOf(edited) + file.copyOfRange(header.prefix.size, file.size), "edit $index")
        }
    }

    @Test fun errors_of_the_underlying_stream_are_not_reported_as_corruption() {
        val file = encrypt(Random(4).nextBytes(BackupContainer.SEGMENT_SIZE * 2))
        val failing = object : InputStream() {
            var position = 0
            override fun read(): Int = if (position < file.size / 2) file[position++].toInt() and 0xff else fail()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (position >= file.size / 2) fail()
                val count = minOf(len, file.size / 2 - position)
                System.arraycopy(file, position, b, off, count)
                position += count
                return count
            }
            fun fail(): Nothing = throw IOException("network lost")
        }
        try {
            BackupContainer.decrypt(failing, ByteArrayOutputStream(), root)
            throw AssertionError("decrypted")
        } catch (e: IOException) {
            assertTrue(e !is CorruptedDataException)
            assertEquals("network lost", e.message)
        }
    }

    @Test fun a_failed_read_while_encrypting_leaves_no_archive_that_opens() {
        val plain = object : java.io.InputStream() {
            var left = 200_000
            override fun read(): Int = if (left-- > 0) 7 else throw IOException("disk gone")
        }
        val out = ByteArrayOutputStream()
        try {
            BackupContainer.encrypt(plain, out, header, root)
            throw AssertionError("encrypt finished")
        } catch (e: IOException) {
            assertEquals("disk gone", e.message)
        }
        try {
            BackupContainer.decrypt(ByteArrayInputStream(out.toByteArray()), ByteArrayOutputStream(), root)
            throw AssertionError("the partial archive opened")
        } catch (_: CorruptedDataException) {
        }
    }

    @Test fun streams_stay_open() {
        val out = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        BackupContainer.encrypt(ByteArrayInputStream(ByteArray(10)), out, header, root)
        assertEquals(false, out.closed)
        val input = object : ByteArrayInputStream(out.toByteArray() + "tail".toByteArray()) {
            var closed = false
            override fun close() { closed = true }
        }
        val header = BackupContainer.readHeader(input)
        val body = input.readBytes()
        assertEquals(false, input.closed)
        assertArrayEquals(
            ByteArray(10),
            ByteArrayOutputStream().also {
                BackupContainer.decrypt(header, ByteArrayInputStream(body.copyOf(body.size - 4)), it, root)
            }.toByteArray())
    }
}
