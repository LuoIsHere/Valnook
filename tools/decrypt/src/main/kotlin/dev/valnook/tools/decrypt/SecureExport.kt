package dev.valnook.tools.decrypt

import dev.valnook.crypto.AiKeyBlock
import dev.valnook.crypto.CorruptedDataException
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.QuoteKeysBlock
import dev.valnook.crypto.WalletCopy
import dev.valnook.crypto.WalletKeyPair
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.zip.ZipFile

/**
 * What `--secure` saves: the card details, the AI service key and the price data services' keys an encrypted backup
 * carries, opened. Everything is
 * opened in memory first, so a part that fails to open leaves no file. The results are plain text by design: the
 * user asked for them to use elsewhere.
 */
internal class SecureExport private constructor(
    /** The cards as a JSON array; null when the backup carries none. */
    private val cards: String?,
    val cardCount: Int,
    private val aiKey: ByteArray?,
    /** One `SERVICE=key` line per key, as Valnook writes them into the backup. */
    private val quoteKeys: ByteArray? = null,
) {
    val isEmpty: Boolean get() = cards == null && aiKey == null && quoteKeys == null

    /** Writes the parts there are into [folder], which is new or empty; returns the files written. */
    fun write(folder: File): List<File> {
        if (!folder.isDirectory && !folder.mkdirs()) throw java.io.IOException("Cannot create $folder")
        return listOfNotNull(
            cards?.let { write(folder, CARDS_FILE, it.toByteArray(Charsets.UTF_8)) },
            aiKey?.let { write(folder, AI_KEY_FILE, it) },
            quoteKeys?.let { write(folder, QUOTE_KEYS_FILE, it) },
        )
    }

    private fun write(folder: File, name: String, bytes: ByteArray): File {
        val target = File(folder, name)
        val temporary = Outputs.temporary(folder)
        try {
            temporary.writeBytes(bytes)
            Outputs.finish(temporary, target, force = false)
        } finally {
            temporary.delete()
        }
        return target
    }

    fun clear() {
        aiKey?.fill(0)
        quoteKeys?.fill(0)
    }

    companion object {
        const val CARDS_FILE = "cards.json"
        const val AI_KEY_FILE = "ai-key.txt"
        const val QUOTE_KEYS_FILE = "quote-keys.txt"

        private val pretty = Json { prettyPrint = true }

        /** The details fields shown first, in this order; any others follow as the card carries them. */
        private val LEADING = listOf("number", "expiry", "holder")

        /**
         * Opens the `secure/` entries of [zip], the archive of a backup made with root key [keyId], with [unlocked].
         * Like Valnook on restore, every part must belong to that key, and the key file the cards are sealed to must
         * be signed by it.
         *
         * The card key pair is opened from [current] instead when it is given and carries the same public key: it is
         * the key file [unlocked] was opened through, whose locks may be newer than those in the backup.
         *
         * @throws CorruptedDataException when a part is malformed, belongs to another key or does not open.
         */
        fun read(zip: ZipFile, keyId: KeyId, unlocked: Unlocked, current: KeyFile? = null): SecureExport {
            val copies = zip.bytes(Archive.WALLET_COPIES, WalletCopy.MAX_LIST_BYTES)?.let(WalletCopy::parseList).orEmpty()
            val aiBlock = zip.bytes(Archive.AI_KEY, AiKeyBlock.MAX_SIZE)?.let(AiKeyBlock::parse)
            val keyFile = zip.bytes(Archive.WALLET_KEY_FILE, KeyFile.MAX_SIZE)?.let(KeyFile::parse)
            val quoteBlock = zip.bytes(Archive.QUOTE_KEYS, QuoteKeysBlock.MAX_SIZE)?.let(QuoteKeysBlock::parse)
            val belongs = copies.all { it.keyId == keyId } && (aiBlock?.keyId ?: keyId) == keyId &&
                (keyFile?.keyId ?: keyId) == keyId && (quoteBlock?.keyId ?: keyId) == keyId
            if (!belongs) {
                throw CorruptedDataException()
            }
            val cards = if (copies.isEmpty()) {
                null
            } else {
                val file = keyFile ?: throw CorruptedDataException()
                if (!file.verify(unlocked.root)) throw CorruptedDataException()
                val names = cardNames(zip)
                val locks = current?.takeIf { it.walletPublicKey.contentEquals(file.walletPublicKey) } ?: file
                unlocked.walletPair(locks).use { pair -> copies.map { card(it, pair, names[it.cardId]) } }
            }
            val aiKey = aiBlock?.open(unlocked.root)
            val quoteKeys = try {
                quoteBlock?.open(unlocked.root)
            } catch (error: CorruptedDataException) {
                aiKey?.fill(0)
                throw error
            }
            return SecureExport(cards?.let { pretty.encodeToString(JsonElement.serializer(), JsonArray(it)) + "\n" },
                cards?.size ?: 0, aiKey, quoteKeys)
        }

        private fun card(copy: WalletCopy, pair: WalletKeyPair, name: String?): JsonObject {
            val details = copy.open(pair, WalletCopy.Section.DETAILS) ?: throw CorruptedDataException()
            val cvv = copy.open(pair, WalletCopy.Section.CVV)
            try {
                val main = parseObject(details)
                val codes = cvv?.let(::parseObject)
                return buildJsonObject {
                    put("cardId", JsonPrimitive(copy.cardId))
                    put("name", JsonPrimitive(name))
                    LEADING.forEach { put(it, main[it] ?: JsonNull) }
                    put("cvv1", codes?.get("cvv1") ?: JsonNull)
                    put("cvv2", codes?.get("cvv2") ?: JsonNull)
                    main.filterKeys { it !in LEADING }.forEach { (key, value) -> put(key, value) }
                    put("revision", JsonPrimitive(copy.revision))
                }
            } finally {
                details.fill(0)
                cvv?.fill(0)
            }
        }

        private fun parseObject(bytes: ByteArray): JsonObject = try {
            Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: throw CorruptedDataException()
        } catch (e: SerializationException) {
            throw CorruptedDataException(e)
        }

        /**
         * Card names by id from the wallet table, where ids are written as strings. Names only label the output, so a
         * row that does not read is skipped rather than failing the export.
         */
        private fun cardNames(zip: ZipFile): Map<Long, String> {
            val entry = zip.getEntry(Archive.WALLET_CARDS) ?: return emptyMap()
            return zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.filter { it.isNotBlank() }.mapNotNull { line ->
                    runCatching {
                        val row = Json.parseToJsonElement(line).jsonObject
                        val id = row.getValue("id").jsonPrimitive.content.toLong()
                        row["name"]?.jsonPrimitive?.contentOrNull?.let { id to it }
                    }.getOrNull()
                }.toMap()
            }
        }

        private fun ZipFile.bytes(name: String, max: Int): ByteArray? =
            getEntry(name)?.let { entry -> getInputStream(entry).use { Inputs.readLimited(it, max) } }
    }
}
