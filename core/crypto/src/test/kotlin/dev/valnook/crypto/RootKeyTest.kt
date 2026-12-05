package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RootKeyTest {
    @Test fun hkdf_matches_rfc5869_test_case_1() {
        val okm = hkdfSha256(bytes(22, 0x0b), hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
    }

    @Test fun hkdf_with_empty_salt_matches_rfc5869_test_case_3() {
        val okm = hkdfSha256(bytes(22, 0x0b), ByteArray(0), ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.toHex())
    }

    @Test fun derived_keys_differ_by_label_and_repeat_for_the_same_key() {
        val root = RootKey.fromBytes(bytes(32, 0x11))
        val archive = root.derive(Labels.ARCHIVE)
        assertEquals(32, archive.size)
        assertArrayEquals(archive, RootKey.fromBytes(bytes(32, 0x11)).derive(Labels.ARCHIVE))
        assertNotEquals(archive.toHex(), root.derive(Labels.KEYFILE_MAC).toHex())
        assertNotEquals(archive.toHex(), RootKey.fromBytes(bytes(32, 0x12)).derive(Labels.ARCHIVE).toHex())
    }

    @Test fun generated_keys_are_random_and_a_closed_key_cannot_be_used() {
        val first = RootKey.generate()
        assertNotEquals(first.copyBytes().toHex(), RootKey.generate().copyBytes().toHex())
        first.close()
        first.close()
        assertThrows(IllegalStateException::class.java) { first.copyBytes() }
        assertThrows(IllegalStateException::class.java) { first.derive(Labels.ARCHIVE) }
    }

    @Test(expected = IncompatibleFormatException::class)
    fun root_key_of_the_wrong_size_is_rejected() {
        RootKey.fromBytes(ByteArray(31))
    }

    @Test fun key_ids_are_32_lowercase_hex_characters() {
        val id = KeyId.generate()
        assertEquals(id, KeyId.parse(id.hex))
        assertFalse(id == KeyId.generate())
        for (bad in listOf("", "0".repeat(31), "0".repeat(33), "A".repeat(32), "g".repeat(32))) {
            try {
                KeyId.parse(bad)
                throw AssertionError("accepted $bad")
            } catch (_: IncompatibleFormatException) {
            }
        }
    }
}
