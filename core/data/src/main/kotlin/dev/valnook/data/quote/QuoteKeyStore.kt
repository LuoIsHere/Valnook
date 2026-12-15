package dev.valnook.data.quote

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.RecordLostException
import dev.valnook.domain.quote.QuoteProviderId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import javax.crypto.AEADBadTagException

/**
 * The price data services' keys, one per service, kept on this device. They leave it only inside an encrypted backup,
 * and only when the user chose to carry them ([dev.valnook.domain.encryption.SensitiveSync.quoteKeys]); never in a
 * plain backup, the web admin, workbooks or logs.
 */
interface QuoteKeyStore {
    /** The services that have a key saved. */
    val saved: StateFlow<Set<QuoteProviderId>>
    /**
     * Null when none is saved. A record that can never be read again is removed and counts as none, so the service
     * shows as having no key and another can be saved; a failure that may pass is thrown.
     */
    fun read(provider: QuoteProviderId): String?
    fun write(provider: QuoteProviderId, key: String)
    fun clear(provider: QuoteProviderId)
    /** Clearing all data: both keys and their encryption key go. */
    fun destroy()
}

/**
 * The keys encrypted like the AI key (AES-GCM, key in Android Keystore), in their own directory under noBackupFilesDir
 * and under their own alias.
 */
class EncryptedQuoteKeyStore(context: Context) : QuoteKeyStore {
    private val records = EncryptedPrivateRecords(File(context.noBackupFilesDir, "quote_private"), "valnook_quote_keys_v1") {
        name -> QuoteProviderId.entries.any { record(it) == name }
    }
    override val saved = MutableStateFlow(runCatching {
        val names = records.names()
        QuoteProviderId.entries.filterTo(linkedSetOf()) { record(it) in names }
    }.getOrDefault(emptySet()))

    override fun read(provider: QuoteProviderId): String? = synchronized(this) {
        runCatching {
            records.read(record(provider))?.let { bytes -> try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) } }
        }.getOrElse { error ->
            if (!lost(error)) throw error
            clear(provider)
            null
        }
    }
    override fun write(provider: QuoteProviderId, key: String) = synchronized(this) {
        runCatching { records.write(record(provider), key.toByteArray(Charsets.UTF_8)) }.getOrElse { error ->
            // The encryption key is gone or unusable, and it is the only one: neither record can be read again.
            if (!lost(error)) throw error
            destroy()
            records.write(record(provider), key.toByteArray(Charsets.UTF_8))
        }
        saved.value = saved.value + provider
    }
    override fun clear(provider: QuoteProviderId) = synchronized(this) {
        records.delete(record(provider))
        saved.value = saved.value - provider
    }
    override fun destroy() = synchronized(this) {
        QuoteProviderId.entries.forEach { runCatching { records.delete(record(it)) } }
        runCatching { records.destroyKey() }
        saved.value = emptySet()
    }

    private fun lost(error: Throwable) = error is AEADBadTagException || error is RecordLostException ||
        error is KeyPermanentlyInvalidatedException || runCatching { records.keyLost() }.getOrDefault(false)

    private companion object {
        fun record(provider: QuoteProviderId) = provider.name.lowercase()
    }
}

class MemoryQuoteKeyStore(initial: Map<QuoteProviderId, String> = emptyMap()) : QuoteKeyStore {
    private val keys = initial.toMutableMap()
    override val saved = MutableStateFlow(initial.keys.toSet())
    override fun read(provider: QuoteProviderId) = synchronized(this) { keys[provider] }
    override fun write(provider: QuoteProviderId, key: String) = synchronized(this) {
        keys[provider] = key
        saved.value = keys.keys.toSet()
    }
    override fun clear(provider: QuoteProviderId) = synchronized(this) {
        keys.remove(provider)
        saved.value = keys.keys.toSet()
    }
    override fun destroy() = synchronized(this) {
        keys.clear()
        saved.value = emptySet()
    }
}

/**
 * How the keys are written inside an encrypted backup's [dev.valnook.crypto.QuoteKeysBlock]: one line per saved key,
 * `NAME=key` with the service's [QuoteProviderId] name, in UTF-8. The desktop decrypt tool writes the same text out,
 * so the user can read it. A key never holds whitespace, so a line break always ends one; [decode] refuses anything
 * else as a whole.
 */
object QuoteKeysText {
    fun encode(keys: Map<QuoteProviderId, String>): ByteArray =
        QuoteProviderId.entries.mapNotNull { provider -> keys[provider]?.let { "${provider.name}=$it\n" } }
            .joinToString("").toByteArray(Charsets.UTF_8)

    /** The keys [bytes] holds; null when it is not text [encode] could have written. */
    fun decode(bytes: ByteArray): Map<QuoteProviderId, String>? {
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
            .getOrNull() ?: return null
        if (!text.endsWith("\n")) return null
        val keys = linkedMapOf<QuoteProviderId, String>()
        text.dropLast(1).split('\n').forEach { line ->
            val name = line.substringBefore('=', "")
            val key = line.substringAfter('=', "")
            val provider = QuoteProviderId.entries.firstOrNull { it.name == name } ?: return null
            if (key.isEmpty() || key.any { it.isWhitespace() } || keys.put(provider, key) != null) return null
        }
        return keys.takeIf { it.isNotEmpty() }
    }
}
