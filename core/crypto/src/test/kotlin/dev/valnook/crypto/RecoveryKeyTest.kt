package dev.valnook.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryKeyTest {
    /** A fixed key so the single-character checks below give the same result on every run. */
    private val fixed = RecoveryKey.fromBytes(ByteArray(32) { (it * 37 + 5).toByte() })

    private fun RecoveryKey.id() = wrappingKey(WrapPurpose.ROOT).toHex()

    @Test fun text_form_is_11_groups_of_5_from_the_alphabet() {
        val key = RecoveryKey.generate()
        val groups = key.groups()
        assertEquals(11, groups.size)
        assertTrue(groups.all { it.length == 5 && it.all { c -> c in RecoveryKey.ALPHABET } })
        assertEquals(groups.joinToString("-"), key.formatted())
        assertEquals(65, key.formatted().length)
    }

    @Test fun text_form_is_stable_for_a_fixed_key() {
        assertEquals(fixed.formatted(), RecoveryKey.fromBytes(ByteArray(32) { (it * 37 + 5).toByte() }).formatted())
        assertEquals(fixed.id(), RecoveryKey.parse(fixed.formatted())!!.id())
    }

    @Test fun parsing_ignores_case_spaces_and_dashes() {
        repeat(20) {
            val key = RecoveryKey.generate()
            val text = key.formatted()
            for (variant in listOf(
                text,
                text.lowercase(),
                text.replace("-", ""),
                text.replace("-", " "),
                " " + text.replace("-", " - ").lowercase() + "\n",
            )) assertEquals(variant, key.id(), RecoveryKey.parse(variant)?.id())
        }
    }

    @Test fun parsing_reads_o_as_zero_and_i_or_l_as_one() {
        val key = generateSequence { RecoveryKey.generate() }
            .first { it.formatted().count { c -> c == '1' } >= 2 && '0' in it.formatted() }
        var ones = 0
        val confused = key.formatted().map {
            when (it) {
                '0' -> 'o'
                '1' -> if (ones++ % 2 == 0) 'I' else 'l'
                else -> it
            }
        }.joinToString("")
        assertEquals(key.id(), RecoveryKey.parse(confused)?.id())
    }

    @Test fun any_single_wrong_character_is_rejected() {
        val symbols = fixed.formatted().replace("-", "")
        for (i in symbols.indices) {
            val next = RecoveryKey.ALPHABET[(RecoveryKey.ALPHABET.indexOf(symbols[i]) + 1) % 32]
            val changed = symbols.substring(0, i) + next + symbols.substring(i + 1)
            assertNull("position $i", RecoveryKey.parse(changed))
        }
    }

    @Test fun wrong_length_and_foreign_characters_are_rejected() {
        val symbols = fixed.formatted().replace("-", "")
        assertNotNull(RecoveryKey.parse(symbols))
        assertNull(RecoveryKey.parse(symbols.dropLast(1)))
        assertNull(RecoveryKey.parse(symbols + "0"))
        assertNull(RecoveryKey.parse(""))
        assertNull(RecoveryKey.parse("U" + symbols.drop(1)))
        assertNull(RecoveryKey.parse("*" + symbols.drop(1)))
    }

    @Test fun nonzero_padding_bits_are_rejected() {
        val symbols = fixed.formatted().replace("-", "")
        val last = RecoveryKey.ALPHABET.indexOf(symbols.last())
        assertEquals("the last 3 bits are padding", 0, last and 0x7)
        for (bit in 0 until 3) {
            val changed = symbols.dropLast(1) + RecoveryKey.ALPHABET[last xor (1 shl bit)]
            assertNull("padding bit $bit", RecoveryKey.parse(changed))
        }
        assertEquals(fixed.id(), RecoveryKey.parse(symbols)?.id())
    }

    @Test fun random_groups_are_distinct_sorted_and_cover_every_group() {
        val seen = mutableSetOf<Int>()
        repeat(500) {
            val picked = RecoveryKey.randomGroups(2)
            assertEquals(2, picked.size)
            assertTrue(picked[0] < picked[1])
            assertTrue(picked.all { it in 0 until 11 })
            seen += picked
        }
        assertEquals((0 until 11).toSet(), seen)
    }

    @Test fun generated_keys_differ_and_a_closed_key_cannot_be_used() {
        val key = RecoveryKey.generate()
        val before = key.id()
        assertTrue(before != RecoveryKey.generate().id())
        key.close()
        assertThrows(IllegalStateException::class.java) { key.wrappingKey(WrapPurpose.ROOT) }
        assertThrows(IllegalStateException::class.java) { key.groups() }
        val passphrase = PassphraseKey(ByteArray(32) { 1 })
        passphrase.close()
        assertThrows(IllegalStateException::class.java) { KeyWrap.seal(passphrase, WrapPurpose.ROOT, KeyId.generate(), ByteArray(32)) }
    }
}
