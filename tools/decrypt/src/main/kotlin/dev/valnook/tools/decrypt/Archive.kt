package dev.valnook.tools.decrypt

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The backup archive inside an encrypted container: the same ZIP as an unencrypted backup, plus entries under
 * `secure/` that only an encrypted archive may hold (card copies, the key file they are sealed to, the AI service
 * key and the price data services' keys). Valnook refuses those entries in an unencrypted backup, so a decrypted backup is restorable only without them.
 */
internal object Archive {
    const val SECURE_FOLDER = "secure/"
    const val WALLET_COPIES = "secure/wallet-copies.bin"
    const val AI_KEY = "secure/ai-key.bin"
    const val QUOTE_KEYS = "secure/quote-keys.bin"
    const val WALLET_KEY_FILE = "secure/wallet-key-file.json"
    const val WALLET_CARDS = "data/wallet_cards.jsonl"

    fun isSecure(name: String) = name.startsWith(SECURE_FOLDER)

    /** The names of the entries in [zip], from its central directory, without reading the entries. */
    fun names(zip: File): List<String> = ZipFile(zip).use { file -> file.entries().asSequence().map { it.name }.toList() }

    /**
     * Copies [source] to [target] entry by entry, in order and with their times, leaving out the `secure/` entries.
     * Entries are compressed again, which Valnook reads like the original.
     */
    fun copyWithoutSecure(source: File, target: File) {
        ZipInputStream(source.inputStream().buffered(), Charsets.UTF_8).use { input ->
            ZipOutputStream(target.outputStream().buffered(), Charsets.UTF_8).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (isSecure(entry.name)) continue
                    output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    input.copyTo(output)
                    output.closeEntry()
                }
            }
        }
    }
}
