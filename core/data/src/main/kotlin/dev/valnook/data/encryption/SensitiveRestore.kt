package dev.valnook.data.encryption

import dev.valnook.data.ai.AiKeyStore
import dev.valnook.data.portability.StagedRestore
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.quote.QuoteKeysText
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.domain.quote.QuoteProviderId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Puts back what an encrypted backup carried besides the data, once its restore has committed:
 *
 * - the AI key replaces this device's when the backup has one, without asking, as the restore already took the AI
 *   address and model from the backup; a backup without one leaves this device's key alone;
 * - each price data key the backup has replaces this device's key for that service, the same way; a service it has no
 *   key for keeps this device's. [onQuoteKeyReplaced] names each service whose key is another one now, which does not
 *   count as verified until it is checked;
 * - card back copies become card backs to recover ([LocalWalletPrivateRepository.adoptCopies]), with the key file the
 *   backup carried for them, so this device need not have had that key. Nothing is opened here: the user brings them
 *   back later with the passphrase or the recovery key of that backup, confirming it is them.
 *
 * Run it before the card back cleanup that follows every restore. The restore stands when either part fails, and the
 * other part still runs; a key that could not be written leaves this device's as it was.
 */
class SensitiveRestore(
    private val wallet: LocalWalletPrivateRepository,
    private val aiKeys: AiKeyStore,
    private val quoteKeys: QuoteKeyStore? = null,
    private val onQuoteKeyReplaced: suspend (QuoteProviderId) -> Unit = {},
) {
    suspend fun afterCommit(staged: StagedRestore) = withContext(Dispatchers.IO + NonCancellable) {
        staged.aiKey?.let { key -> runCatching { aiKeys.write(key.toString(Charsets.UTF_8)) } }
        val store = quoteKeys
        if (store != null) staged.quoteKeys?.let(QuoteKeysText::decode)?.forEach { (provider, key) ->
            runCatching {
                // A key that cannot be read any more is replaced like any other.
                if (runCatching { store.read(provider) }.getOrNull() == key) return@runCatching
                store.write(provider, key)
                onQuoteKeyReplaced(provider)
            }
        }
        staged.secure?.let { secure -> runCatching { wallet.adoptCopies(secure.walletCopies, secure.walletKeyFile) } }
        Unit
    }
}
