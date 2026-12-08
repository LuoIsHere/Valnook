package dev.valnook.crypto

import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.hybrid.internal.HpkeEncrypt
import com.google.crypto.tink.util.Bytes
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException

/**
 * The passphrase copy of one card's private details, encrypted to the wallet public key of a key file. Writing one
 * needs only that public key, so neither the passphrase nor the user is asked. Reading one needs the wallet private
 * key, which only the passphrase or the recovery key unlocks: the device's keystore cannot open it.
 *
 * Two sections, each encrypted on its own: [Section.DETAILS] (everything but the CVVs) and the optional [Section.CVV],
 * so a copy can be passed on without the CVVs. What the sections hold is up to the caller; this class only seals them.
 *
 * Format, version 1. It is fixed: changing it makes existing copies unreadable, so a change gets a new version.
 * - Header, in the clear: version (1 byte, 1) || key id (16 bytes) || card id (8 bytes, big-endian) || revision of
 *   the device's own copy it was made from (8 bytes, big-endian). The clear revision and key id let a copy be checked
 *   for being out of date without opening anything.
 * - Then each section, DETAILS first and CVV after it if present: kind (1 byte: 1 DETAILS, 2 CVV) || length of what
 *   follows (4 bytes, big-endian) || the HPKE output.
 * - HPKE: RFC 9180 base mode, DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, AES-256-GCM. Output = encapsulated key (32
 *   bytes) || ciphertext with its tag. The info is ASCII [Labels.WALLET_COPY] || 0x00 || header || kind, so a section
 *   moved to another card, key, revision or kind does not open, and an edit to the clear header is caught on opening.
 */
class WalletCopy private constructor(
    val keyId: KeyId,
    val cardId: Long,
    val revision: Long,
    private val details: ByteArray,
    private val cvv: ByteArray?,
) {
    enum class Section(internal val code: Int) { DETAILS(1), CVV(2) }

    val hasCvv: Boolean get() = cvv != null

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(header(keyId, cardId, revision))
            for ((section, sealed) in listOfNotNull(Section.DETAILS to details, cvv?.let { Section.CVV to it })) {
                out.writeByte(section.code)
                out.writeInt(sealed.size)
                out.write(sealed)
            }
        }
        return bytes.toByteArray()
    }

    /** The same copy without its CVV section. */
    fun withoutCvv(): WalletCopy = WalletCopy(keyId, cardId, revision, details, null)

    /**
     * Opens [section] with [wallet], which must be the pair of the key file named by [keyId]: pick the key file by its
     * key id first. Null when the copy has no such section. The caller clears what it gets.
     *
     * @throws CorruptedDataException when the section does not open: it or the header was changed, or it was sealed
     *   to another pair.
     */
    fun open(wallet: WalletKeyPair, section: Section): ByteArray? {
        val sealed = when (section) {
            Section.DETAILS -> details
            Section.CVV -> cvv ?: return null
        }
        return try {
            wallet.hpkeOpen(sealed, info(header(keyId, cardId, revision), section))
        } catch (e: GeneralSecurityException) {
            throw CorruptedDataException(e)
        }
    }

    companion object {
        const val VERSION = 1

        /** The largest plaintext a section may hold. Card details are far smaller. */
        const val MAX_SECTION_SIZE = 4096

        private const val KEY_ID_SIZE = 16
        private const val HEADER_SIZE = 1 + KEY_ID_SIZE + 8 + 8

        /** The encapsulated X25519 key and the AES-GCM tag that HPKE adds to a plaintext. */
        private const val OVERHEAD = 32 + 16

        /** The version of the list format of [encodeList]. */
        const val LIST_VERSION = 1

        /** The most copies one list may hold, one per card. */
        const val MAX_LIST_SIZE = 2000

        /** The longest a copy can be: the header and both sections at their largest. */
        private const val MAX_COPY_SIZE = HEADER_SIZE + 2 * (1 + 4 + OVERHEAD + MAX_SECTION_SIZE)

        /** The longest a list can be, so a reader can refuse a larger one before reading it. */
        const val MAX_LIST_BYTES = 1 + 4 + MAX_LIST_SIZE * (4 + MAX_COPY_SIZE)

        /**
         * [copies] in one byte string, as an encrypted backup carries them. Format, version 1, fixed like the copy's:
         * version (1 byte, 1) || count (4 bytes, big-endian) || each copy as its length (4 bytes, big-endian) ||
         * [encode]. At most [MAX_LIST_SIZE] copies, at most one per card.
         */
        fun encodeList(copies: List<WalletCopy>): ByteArray {
            require(copies.size <= MAX_LIST_SIZE) { "Too many wallet copies" }
            require(copies.distinctBy { it.cardId }.size == copies.size) { "Two copies of one card" }
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeByte(LIST_VERSION)
                out.writeInt(copies.size)
                for (copy in copies) {
                    val encoded = copy.encode()
                    out.writeInt(encoded.size)
                    out.write(encoded)
                }
            }
            return bytes.toByteArray()
        }

        /**
         * Reads a list made by [encodeList] without opening any copy, in its order.
         *
         * @throws IncompatibleFormatException when the list or a copy in it was made in a version this one does not
         *   know.
         * @throws CorruptedDataException when it is cut off or runs on, a count or length is out of range, a copy is
         *   malformed, or two copies are of one card.
         */
        fun parseList(bytes: ByteArray): List<WalletCopy> {
            if (bytes.size > MAX_LIST_BYTES) throw CorruptedDataException()
            val buffer = ByteBuffer.wrap(bytes)
            try {
                val version = buffer.get().toInt()
                if (version != LIST_VERSION) throw IncompatibleFormatException("Unknown wallet copy list version $version")
                val count = buffer.int
                if (count !in 0..MAX_LIST_SIZE) throw CorruptedDataException()
                val copies = List(count) {
                    val size = buffer.int
                    if (size !in HEADER_SIZE..MAX_COPY_SIZE) throw CorruptedDataException()
                    parse(ByteArray(size).also { buffer.get(it) })
                }
                if (buffer.hasRemaining()) throw CorruptedDataException()
                if (copies.distinctBy { it.cardId }.size != copies.size) throw CorruptedDataException()
                return copies
            } catch (e: BufferUnderflowException) {
                throw CorruptedDataException(e)
            }
        }

        /** NO_PREFIX: the output starts with the encapsulated key, with no Tink key id before it. */
        internal val PARAMETERS: HpkeParameters = HpkeParameters.builder()
            .setVariant(HpkeParameters.Variant.NO_PREFIX)
            .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
            .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
            .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
            .build()

        internal fun hpkePublicKey(walletPublicKey: ByteArray): HpkePublicKey =
            HpkePublicKey.create(PARAMETERS, Bytes.copyFrom(walletPublicKey), null)

        /**
         * Seals [details] and, unless null, [cvv] for card [cardId] to [walletPublicKey], the public key of the key
         * file [keyId]. [revision] is the revision of the device's own copy the plaintext comes from.
         */
        fun seal(walletPublicKey: ByteArray, keyId: KeyId, cardId: Long, revision: Long, details: ByteArray,
            cvv: ByteArray?): WalletCopy {
            require(walletPublicKey.size == WalletKeyPair.KEY_SIZE) { "Wallet public key must be 32 bytes" }
            require(details.size <= MAX_SECTION_SIZE && (cvv?.size ?: 0) <= MAX_SECTION_SIZE) { "Section too large" }
            val encrypt = HpkeEncrypt.create(hpkePublicKey(walletPublicKey))
            val header = header(keyId, cardId, revision)
            return WalletCopy(keyId, cardId, revision,
                encrypt.encrypt(details, info(header, Section.DETAILS)),
                cvv?.let { encrypt.encrypt(it, info(header, Section.CVV)) })
        }

        /**
         * Reads a copy without opening it.
         *
         * @throws IncompatibleFormatException when it was made in a version or with a section this one does not know.
         * @throws CorruptedDataException when it is cut off, a length is out of range, or a section is missing or
         *   repeated.
         */
        fun parse(bytes: ByteArray): WalletCopy {
            val buffer = ByteBuffer.wrap(bytes)
            try {
                val version = buffer.get().toInt()
                if (version != VERSION) throw IncompatibleFormatException("Unknown wallet copy version $version")
                val keyId = keyIdOf(ByteArray(KEY_ID_SIZE).also { buffer.get(it) })
                val cardId = buffer.long
                val revision = buffer.long
                var details: ByteArray? = null
                var cvv: ByteArray? = null
                while (buffer.hasRemaining()) {
                    val code = buffer.get().toInt()
                    if (code != Section.DETAILS.code && code != Section.CVV.code) {
                        throw IncompatibleFormatException("Unknown wallet copy section $code")
                    }
                    val size = buffer.int
                    if (size !in OVERHEAD..OVERHEAD + MAX_SECTION_SIZE) throw CorruptedDataException()
                    val sealed = ByteArray(size).also { buffer.get(it) }
                    when {
                        code == Section.DETAILS.code && details == null && cvv == null -> details = sealed
                        code == Section.CVV.code && details != null && cvv == null -> cvv = sealed
                        else -> throw CorruptedDataException()
                    }
                }
                return WalletCopy(keyId, cardId, revision, details ?: throw CorruptedDataException(), cvv)
            } catch (e: BufferUnderflowException) {
                throw CorruptedDataException(e)
            }
        }

        private fun header(keyId: KeyId, cardId: Long, revision: Long): ByteArray =
            ByteBuffer.allocate(HEADER_SIZE).put(VERSION.toByte()).put(keyIdBytes(keyId))
                .putLong(cardId).putLong(revision).array()

        private fun info(header: ByteArray, section: Section): ByteArray =
            Labels.WALLET_COPY.toByteArray(Charsets.US_ASCII) + 0.toByte() + header + section.code.toByte()

        private fun keyIdBytes(keyId: KeyId) =
            ByteArray(KEY_ID_SIZE) { keyId.hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /** A key id read back is valid hex by construction; parse still checks it. */
        private fun keyIdOf(bytes: ByteArray) = KeyId.parse(bytes.joinToString("") { "%02x".format(it) })
    }
}
