package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AiKeyBlockTest {
    private val root = RootKey.fromBytes(bytes(32, 0x71))
    private val keyId = KeyId.parse("00112233445566778899aabbccddeeff")
    private val key = "TEST-ONLY sk-synthetic-0000".toByteArray(Charsets.UTF_8)

    private inline fun <reified T : Throwable> fails(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return
            throw AssertionError("expected ${T::class.simpleName}, got $e", e)
        }
        throw AssertionError("expected ${T::class.simpleName}")
    }

    @Test fun a_block_read_back_opens_with_its_root_key() {
        val encoded = AiKeyBlock.seal(root, keyId, key).encode()
        val read = AiKeyBlock.parse(encoded)
        assertEquals(keyId, read.keyId)
        assertArrayEquals(key, read.open(root))
        // The header is in the clear, the key is not.
        assertEquals(1 + 16 + 12 + key.size + 16, encoded.size)
        assertEquals(AiKeyBlock.VERSION, encoded[0].toInt())
        assertFalse(String(encoded, Charsets.ISO_8859_1).contains("sk-synthetic"))
        // A random IV: the same key seals to other bytes each time.
        assertFalse(encoded.contentEquals(AiKeyBlock.seal(root, keyId, key).encode()))
    }

    @Test fun a_block_does_not_open_with_another_root_key_or_changed() {
        val encoded = AiKeyBlock.seal(root, keyId, key).encode()
        RootKey.fromBytes(bytes(32, 0x72)).use { other ->
            fails<CorruptedDataException> { AiKeyBlock.parse(encoded).open(other) }
        }
        // Every byte after the version is covered: the key id by the associated data, the rest by the tag.
        for (i in 1 until encoded.size) {
            val changed = encoded.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            fails<CorruptedDataException> { AiKeyBlock.parse(changed).open(root) }
        }
    }

    @Test fun unknown_versions_and_cut_or_oversized_blocks_are_refused() {
        val encoded = AiKeyBlock.seal(root, keyId, key).encode()
        fails<IncompatibleFormatException> { AiKeyBlock.parse(encoded.copyOf().also { it[0] = 2 }) }
        fails<CorruptedDataException> { AiKeyBlock.parse(ByteArray(0)) }
        fails<CorruptedDataException> { AiKeyBlock.parse(encoded.copyOf(10)) }
        // A header with no ciphertext, or a ciphertext with no key in it.
        fails<CorruptedDataException> { AiKeyBlock.parse(encoded.copyOf(17)) }
        fails<CorruptedDataException> { AiKeyBlock.parse(encoded.copyOf(17 + 28)) }
        val largest = AiKeyBlock.seal(root, keyId, ByteArray(AiKeyBlock.MAX_KEY_SIZE) { 'a'.code.toByte() }).encode()
        assertEquals(AiKeyBlock.MAX_KEY_SIZE, AiKeyBlock.parse(largest).open(root).size)
        fails<CorruptedDataException> { AiKeyBlock.parse(largest + 0.toByte()) }
    }

    @Test fun empty_or_oversized_keys_and_closed_root_keys_are_refused() {
        fails<IllegalArgumentException> { AiKeyBlock.seal(root, keyId, ByteArray(0)) }
        fails<IllegalArgumentException> { AiKeyBlock.seal(root, keyId, ByteArray(AiKeyBlock.MAX_KEY_SIZE + 1)) }
        val encoded = AiKeyBlock.seal(root, keyId, key).encode()
        val closed = RootKey.fromBytes(bytes(32, 0x71)).also { it.close() }
        fails<IllegalStateException> { AiKeyBlock.seal(closed, keyId, key) }
        fails<IllegalStateException> { AiKeyBlock.parse(encoded).open(closed) }
    }
}
