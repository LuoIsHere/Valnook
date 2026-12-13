package dev.valnook.data.encryption

import dev.valnook.crypto.AiKeyBlock
import dev.valnook.crypto.QuoteKeysBlock
import dev.valnook.data.ai.AiKeyStore
import dev.valnook.data.portability.SecureBackupSource
import dev.valnook.data.quote.QuoteKeyStore
import dev.valnook.data.quote.QuoteKeysText
import dev.valnook.data.portability.SecureEntries
import dev.valnook.data.repository.LocalWalletPrivateRepository
import dev.valnook.domain.quote.QuoteProviderId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What this device's encrypted backups carry besides the data, as the user set it in [BackupKeyStore.sensitiveSync].
 * Every backup gets it, scheduled ones included: the cloud keeps only the newest few backups, so data carried by a
 * manual backup alone would soon be rotated away. Nothing here asks the user:
 *
 * - card backs travel as their passphrase copies, read as stored and never opened, so the device key that needs the
 *   user is not used. Without the CVV option each copy goes without its CVV section. The key file they are sealed
 *   to goes with them, so a device that never had it opens them with the passphrase or the recovery key;
 * - the AI key is not bound to the user either. It is sealed with the backup's root key; one that cannot be read
 *   just now is left out of this backup rather than failing it, since every scheduled backup would fail with it;
 * - the price data keys go the same way, both in one block, with whichever of them can be read.
 */
class SensitiveBackupSource(
    private val keys: BackupKeyStore,
    private val wallet: LocalWalletPrivateRepository,
    private val aiKeys: AiKeyStore,
    private val quoteKeys: QuoteKeyStore? = null,
) : SecureBackupSource {
    override suspend fun entries(key: ArchiveKey): SecureEntries {
        val sync = keys.sensitiveSync
        val copies = if (!sync.cards) emptyList()
            else wallet.copiesFor(key.file.keyId).map { if (sync.cvv) it else it.withoutCvv() }
        val aiKey = if (!sync.aiKey) null else withContext(Dispatchers.IO) {
            val bytes = runCatching { aiKeys.read() }.getOrNull()?.toByteArray(Charsets.UTF_8) ?: return@withContext null
            try {
                if (bytes.size in 1..AiKeyBlock.MAX_KEY_SIZE) AiKeyBlock.seal(key.root, key.file.keyId, bytes) else null
            } finally {
                bytes.fill(0)
            }
        }
        val quoteBlock = if (!sync.quoteKeys || quoteKeys == null) null else withContext(Dispatchers.IO) {
            val saved = QuoteProviderId.entries.mapNotNull { provider ->
                runCatching { quoteKeys.read(provider) }.getOrNull()?.let { provider to it }
            }.toMap()
            if (saved.isEmpty()) return@withContext null
            val bytes = QuoteKeysText.encode(saved)
            try {
                if (bytes.size in 1..QuoteKeysBlock.MAX_KEY_SIZE) QuoteKeysBlock.seal(key.root, key.file.keyId, bytes)
                else null
            } finally {
                bytes.fill(0)
            }
        }
        return SecureEntries(copies, aiKey, key.file.takeIf { copies.isNotEmpty() }, quoteBlock)
    }
}
