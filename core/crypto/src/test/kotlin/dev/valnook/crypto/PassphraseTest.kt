package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PassphraseTest {
    /** The smallest cost the format accepts, so derivation tests stay fast. */
    private val cheap = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, bytes(16, 0x5a))

    @Test fun argon2id_matches_rfc9106_test_vector() {
        val tag = argon2id(
            password = bytes(32, 0x01),
            salt = bytes(16, 0x02),
            memoryKib = 32,
            iterations = 3,
            parallelism = 4,
            secret = bytes(8, 0x03),
            additional = bytes(12, 0x04),
        )
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", tag.toHex())
    }

    @Test fun derivation_repeats_and_keeps_every_character_including_edge_spaces() {
        fun rootKeyOf(text: String) = Passphrase.derive(text.toCharArray(), cheap).wrappingKey(WrapPurpose.ROOT)
        val plain = rootKeyOf("Tidy-Lamp-42")
        assertArrayEquals(plain, rootKeyOf("Tidy-Lamp-42"))
        assertNotEquals(plain.toHex(), rootKeyOf(" Tidy-Lamp-42").toHex())
        assertNotEquals(plain.toHex(), rootKeyOf("Tidy-Lamp-42 ").toHex())
        assertNotEquals(plain.toHex(), rootKeyOf("tidy-lamp-42").toHex())
    }

    @Test fun derivation_depends_on_the_salt_and_the_purpose() {
        val other = KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, bytes(16, 0x5b))
        val key = Passphrase.derive("Tidy-Lamp-42".toCharArray(), cheap)
        assertNotEquals(
            key.wrappingKey(WrapPurpose.ROOT).toHex(),
            Passphrase.derive("Tidy-Lamp-42".toCharArray(), other).wrappingKey(WrapPurpose.ROOT).toHex())
        assertNotEquals(key.wrappingKey(WrapPurpose.ROOT).toHex(), key.wrappingKey(WrapPurpose.WALLET).toHex())
    }

    @Test fun derivation_refuses_characters_outside_printable_ascii() {
        for (text in listOf("", "Tidy-Lamp-\u4e2d\u6587", "Tidy\tLamp-42", "\uff34idy-Lamp-42", "x".repeat(129))) {
            try {
                Passphrase.derive(text.toCharArray(), cheap)
                throw AssertionError("derived from ${text.length} characters")
            } catch (_: WrongSecretException) {
            }
        }
    }

    @Test fun policy_accepts_printable_ascii_of_the_right_length() {
        assertNull(PassphrasePolicy.check("Tidy-Lamp-42".toCharArray()))
        assertNull(PassphrasePolicy.check("  Tidy Lamp 42 ".toCharArray()))
        assertNull(PassphrasePolicy.check("Kx7!mQ2#pZ".toCharArray()))
        assertNull(PassphrasePolicy.check(("Ab3" + "q".repeat(125)).toCharArray()))
    }

    @Test fun policy_rejects_other_characters_first() {
        for (text in listOf(
            "\u5bc6\u7801\u5bc6\u7801Tidy-Lamp-42", // Chinese
            "\uff34\uff49\uff44\uff59-Lamp-42", // full-width Latin
            "Tidy-Lamp-42\ud83d\udd11", // emoji
            "Tidy\tLamp-42", // tab
            "Caf\u00e9-Lamp-42", // accented Latin
        )) assertEquals(text, PassphraseProblem.UNSUPPORTED_CHARACTER, PassphrasePolicy.check(text.toCharArray()))
    }

    @Test fun policy_checks_length() {
        assertEquals(PassphraseProblem.TOO_SHORT, PassphrasePolicy.check("Tidy-Lamp".toCharArray()))
        assertEquals(PassphraseProblem.TOO_LONG, PassphrasePolicy.check(("Ab3" + "q".repeat(126)).toCharArray()))
        assertEquals(PassphraseProblem.TOO_SHORT, PassphrasePolicy.check("Tidy-Lamp-42".toCharArray(), minLength = 14))
        assertNull(PassphrasePolicy.check("Tidy-Lamp-4242".toCharArray(), minLength = 14))
    }

    @Test fun policy_rejects_repeated_sequential_and_common_passphrases() {
        assertEquals(PassphraseProblem.REPEATED, PassphrasePolicy.check("aaaaaaaaaaaa".toCharArray()))
        assertEquals(PassphraseProblem.REPEATED, PassphrasePolicy.check("          ".toCharArray()))
        assertEquals(PassphraseProblem.SEQUENTIAL, PassphrasePolicy.check("abcdefghijk".toCharArray()))
        assertEquals(PassphraseProblem.SEQUENTIAL, PassphrasePolicy.check("aBcDeFgHiJ".toCharArray()))
        assertEquals(PassphraseProblem.SEQUENTIAL, PassphrasePolicy.check("9876543210".toCharArray()))
        assertEquals(PassphraseProblem.COMMON, PassphrasePolicy.check("1234567890".toCharArray()))
        assertEquals(PassphraseProblem.COMMON, PassphrasePolicy.check("Password123".toCharArray()))
        assertEquals(PassphraseProblem.COMMON, PassphrasePolicy.check("QWERTYUIOP".toCharArray()))
    }

    @Test fun parameters_in_range_are_accepted() {
        KdfParams(KdfParams.MIN_MEMORY_KIB, 1, 1, ByteArray(16))
        KdfParams(KdfParams.MAX_MEMORY_KIB, 4, 1, ByteArray(16))
        KdfParams(KdfParams.MIN_MEMORY_KIB, KdfParams.MAX_ITERATIONS, 1, ByteArray(16))
        val generated = KdfParams.generate()
        assertEquals(64 * 1024, generated.memoryKib)
        assertEquals(3, generated.iterations)
        assertEquals(1, generated.parallelism)
        assertNotEquals(generated, KdfParams.generate())
    }

    @Test fun parameters_out_of_range_are_incompatible() {
        val cases = listOf(
            { KdfParams(KdfParams.MIN_MEMORY_KIB - 1, 3, 1, ByteArray(16)) },
            { KdfParams(KdfParams.MAX_MEMORY_KIB + 1, 3, 1, ByteArray(16)) },
            { KdfParams(65536, 0, 1, ByteArray(16)) },
            { KdfParams(65536, 11, 1, ByteArray(16)) },
            // Each bound alone is met, but memory times iterations is over the cost cap.
            { KdfParams(KdfParams.MAX_MEMORY_KIB, 5, 1, ByteArray(16)) },
            { KdfParams(64 * 1024, 9, 1, ByteArray(16)) },
            { KdfParams(65536, 3, 2, ByteArray(16)) },
            { KdfParams(65536, 3, 0, ByteArray(16)) },
            { KdfParams(65536, 3, 1, ByteArray(15)) },
            { KdfParams(65536, 3, 1, ByteArray(32)) },
        )
        cases.forEachIndexed { index, make ->
            try {
                make()
                throw AssertionError("case $index accepted")
            } catch (_: IncompatibleFormatException) {
            }
        }
    }
}
