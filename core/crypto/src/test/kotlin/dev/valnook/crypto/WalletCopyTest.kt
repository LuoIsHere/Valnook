package dev.valnook.crypto

import java.nio.ByteBuffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WalletCopyTest {
    private val wallet = WalletKeyPair.generate()
    private val keyId = KeyId.generate()
    private val details = "TEST-ONLY details of a synthetic card".toByteArray()
    private val cvv = "TEST-ONLY 123 / 4567".toByteArray()

    @After fun close() = wallet.close()

    private fun copy(cvv: ByteArray? = this.cvv) = WalletCopy.seal(wallet.publicKey, keyId, 7, 3, details, cvv)

    private inline fun <reified T : Throwable> expect(block: () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.java.simpleName}")
        } catch (e: Throwable) {
            if (e !is T) throw e
        }
    }

    /** [bytes] with the byte at [index] changed. */
    private fun flipped(bytes: ByteArray, index: Int) =
        bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

    @Test fun a_copy_reads_back_and_opens_both_sections() {
        val read = WalletCopy.parse(copy().encode())
        assertEquals(keyId, read.keyId)
        assertEquals(7L, read.cardId)
        assertEquals(3L, read.revision)
        assertTrue(read.hasCvv)
        assertArrayEquals(details, read.open(wallet, WalletCopy.Section.DETAILS))
        assertArrayEquals(cvv, read.open(wallet, WalletCopy.Section.CVV))
    }

    @Test fun a_copy_without_cvvs_opens_its_details_and_has_no_cvv_section() {
        for (copy in listOf(copy(cvv = null), copy().withoutCvv())) {
            val read = WalletCopy.parse(copy.encode())
            assertFalse(read.hasCvv)
            assertNull(read.open(wallet, WalletCopy.Section.CVV))
            assertArrayEquals(details, read.open(wallet, WalletCopy.Section.DETAILS))
        }
        // Empty plaintexts are allowed: a card may have no CVVs at all.
        assertArrayEquals(ByteArray(0), WalletCopy.parse(copy(cvv = ByteArray(0)).encode())
            .open(wallet, WalletCopy.Section.CVV))
    }

    @Test fun sealing_twice_gives_different_bytes() {
        assertFalse(copy().encode().contentEquals(copy().encode()))
    }

    @Test fun changing_the_card_the_revision_or_the_key_id_in_the_header_stops_both_sections_opening() {
        val bytes = copy().encode()
        // Header: version (0), key id (1..16), card id (17..24), revision (25..32).
        for (index in listOf(1, 16, 17, 24, 25, 32)) {
            val changed = WalletCopy.parse(flipped(bytes, index))
            expect<CorruptedDataException> { changed.open(wallet, WalletCopy.Section.DETAILS) }
            expect<CorruptedDataException> { changed.open(wallet, WalletCopy.Section.CVV) }
        }
    }

    @Test fun a_section_moved_to_another_card_or_kind_does_not_open() {
        val first = copy().encode()
        val other = WalletCopy.seal(wallet.publicKey, keyId, 8, 3, details, cvv).encode()
        // The other card's sections under this card's header.
        val spliced = first.copyOfRange(0, 33) + other.copyOfRange(33, other.size)
        expect<CorruptedDataException> { WalletCopy.parse(spliced).open(wallet, WalletCopy.Section.DETAILS) }
        // The CVV section relabelled as the details, and the details as the CVVs.
        val sections = sections(first)
        val swapped = first.copyOfRange(0, 33) + section(1, sections[1]) + section(2, sections[0])
        expect<CorruptedDataException> { WalletCopy.parse(swapped).open(wallet, WalletCopy.Section.DETAILS) }
        expect<CorruptedDataException> { WalletCopy.parse(swapped).open(wallet, WalletCopy.Section.CVV) }
    }

    @Test fun any_changed_byte_in_a_section_stops_it_opening() {
        val bytes = copy().encode()
        val detailsStart = 33 + 5
        val detailsEnd = detailsStart + sections(bytes)[0].size
        for (index in listOf(detailsStart, detailsStart + 31, detailsStart + 32, detailsEnd - 1)) {
            expect<CorruptedDataException> {
                WalletCopy.parse(flipped(bytes, index)).open(wallet, WalletCopy.Section.DETAILS)
            }
        }
        expect<CorruptedDataException> {
            WalletCopy.parse(flipped(bytes, bytes.size - 1)).open(wallet, WalletCopy.Section.CVV)
        }
    }

    @Test fun another_pairs_private_key_does_not_open_it() {
        WalletKeyPair.generate().use { other ->
            val read = WalletCopy.parse(copy().encode())
            expect<CorruptedDataException> { read.open(other, WalletCopy.Section.DETAILS) }
            expect<CorruptedDataException> { read.open(other, WalletCopy.Section.CVV) }
        }
    }

    @Test fun unknown_versions_and_sections_are_incompatible_and_broken_layouts_corrupted() {
        val bytes = copy().encode()
        expect<IncompatibleFormatException> { WalletCopy.parse(byteArrayOf(2) + bytes.copyOfRange(1, bytes.size)) }
        val sections = sections(bytes)
        expect<IncompatibleFormatException> { WalletCopy.parse(bytes.copyOfRange(0, 33) + section(3, sections[0])) }
        // Cut off in the header, in a length, and in a section.
        for (size in listOf(0, 20, 33 + 3, bytes.size - 1)) {
            expect<CorruptedDataException> { WalletCopy.parse(bytes.copyOf(size)) }
        }
        val header = bytes.copyOfRange(0, 33)
        expect<CorruptedDataException> { WalletCopy.parse(header) }
        expect<CorruptedDataException> { WalletCopy.parse(header + section(2, sections[1])) }
        expect<CorruptedDataException> { WalletCopy.parse(header + section(1, sections[0]) + section(1, sections[0])) }
        expect<CorruptedDataException> { WalletCopy.parse(header + section(1, ByteArray(10))) }
        expect<IllegalArgumentException> {
            WalletCopy.seal(wallet.publicKey, keyId, 7, 3, ByteArray(WalletCopy.MAX_SECTION_SIZE + 1), null)
        }
    }

    /** The sealed sections of an encoded copy, in order. */
    private fun sections(bytes: ByteArray): List<ByteArray> {
        val buffer = ByteBuffer.wrap(bytes, 33, bytes.size - 33)
        return buildList {
            while (buffer.hasRemaining()) {
                buffer.get()
                add(ByteArray(buffer.int).also { buffer.get(it) })
            }
        }
    }

    private fun section(code: Int, sealed: ByteArray) =
        ByteBuffer.allocate(5 + sealed.size).put(code.toByte()).putInt(sealed.size).put(sealed).array()
}
