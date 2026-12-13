package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QuoteKeysBlockTest {
    private val root = RootKey.fromBytes(bytes(32, 0x71))
    private val keyId = KeyId.parse("00112233445566778899aabbccddeeff")
    private val plain = "EODHD=TEST-ONLY-eodhd-0000\nFINNHUB=TEST-ONLY-finnhub-0000\n".toByteArray(Charsets.UTF_8)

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
        val encoded = QuoteKeysBlock.seal(root, keyId, plain).encode()
        val read = QuoteKeysBlock.parse(encoded)
        assertEquals(keyId, read.keyId)
        assertArrayEquals(plain, read.open(root))
        assertEquals(1 + 16 + 12 + plain.size + 16, encoded.size)
        assertFalse(String(encoded, Charsets.ISO_8859_1).contains("TEST-ONLY"))
    }

    @Test fun a_block_of_one_kind_never_opens_as_the_other() {
        // Same format and root key, but each kind derives its own key and binds its label: neither opens the other.
        val quote = QuoteKeysBlock.seal(root, keyId, plain).encode()
        val ai = AiKeyBlock.seal(root, keyId, plain).encode()
        fails<CorruptedDataException> { AiKeyBlock.parse(quote).open(root) }
        fails<CorruptedDataException> { QuoteKeysBlock.parse(ai).open(root) }
    }

    @Test fun changed_unknown_or_cut_blocks_are_refused() {
        val encoded = QuoteKeysBlock.seal(root, keyId, plain).encode()
        for (i in 1 until encoded.size) {
            val changed = encoded.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            fails<CorruptedDataException> { QuoteKeysBlock.parse(changed).open(root) }
        }
        fails<IncompatibleFormatException> { QuoteKeysBlock.parse(encoded.copyOf().also { it[0] = 2 }) }
        fails<CorruptedDataException> { QuoteKeysBlock.parse(encoded.copyOf(17 + 28)) }
        fails<IllegalArgumentException> { QuoteKeysBlock.seal(root, keyId, ByteArray(0)) }
        fails<IllegalArgumentException> { QuoteKeysBlock.seal(root, keyId, ByteArray(QuoteKeysBlock.MAX_KEY_SIZE + 1)) }
    }
}
