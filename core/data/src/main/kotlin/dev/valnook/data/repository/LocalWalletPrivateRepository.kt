package dev.valnook.data.repository

import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.withTransaction
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.WalletCopy
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.database.WalletPrivateIdentity
import dev.valnook.domain.encryption.CardBackState
import dev.valnook.domain.encryption.CardBackStatus
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import dev.valnook.domain.repository.WalletPrivateRepository
import dev.valnook.domain.repository.walletCvvValid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.*
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SECURITY: No network/export capability. Only linkage UUIDs enter Room; all values stay in this vault.
 * 安全边界：卡号、有效期、CVV、持卡人和配色只能进入此加密存储，禁止写入普通数据库、日志或导出模型。
 * `persistent=false` is exclusively for isolated tests/disabled demo sessions; never use it as a crypto fallback.
 * persistent=false 仅用于隔离测试及不提供卡背功能的演示会话；真实模式始终加密，失败必须报错。
 *
 * Card backs live in [EncryptedCardBackRecords] under a key that, with [userAuthentication], works only for a while
 * after the user confirms it is them, and that needs a secure lock screen: without one, reads and saves throw
 * [WalletPrivateProblem.NO_SCREEN_LOCK] and nothing moves. Earlier versions kept them under a key with no such
 * condition (in [legacyDirectoryName]); the first read or save that may use the new key moves them all over, then
 * deletes the old files and the old key.
 *
 * With [copyKeys], each card back also gets a passphrase copy ([WalletCopy]) while backup encryption is on: sealed to
 * the wallet public key of the key file in use, so writing one needs no passphrase, and only the passphrase or the
 * recovery key opens it. It is what brings card backs back when the device key behind the primary record is lost. A
 * copy is written after its primary; one missing or behind (another revision or key) is written again after the next
 * successful read or save, while the key is usable. Copies a restore brought ([adoptCopies]) stand for card backs
 * not written here yet: they stay, with their key files, while encryption is off and when it is turned off, until
 * brought back or cleared.
 *
 * Nothing here waits for the user: a use of the key outside its window throws
 * [WalletPrivateProblem.AUTHENTICATION_REQUIRED] at once, and the caller asks the user, then calls again.
 */
class LocalWalletPrivateRepository(
    context: Context,
    private val db: ValnookDatabase,
    persistent: Boolean = true,
    directoryName: String = "wallet-private-v2",
    preferencesName: String = "valnook_wallet",
    private val copyKeys: WalletCopyKeys? = null,
    copiesDirectoryName: String = "wallet-copies-v1",
    legacyDirectoryName: String = "wallet-private-v1",
    /** Whether the card key needs the user confirmed. The app always sets it; tests of other things turn it off. */
    userAuthentication: Boolean = true,
    /** Whether a secure lock screen is set; tests replace it. */
    private val screenLockSet: () -> Boolean = { context.getSystemService(KeyguardManager::class.java).isDeviceSecure },
) : WalletPrivateRepository {
    private val mutex = Mutex()
    private val bound = persistent && userAuthentication
    private val records: CardBackRecords = if (persistent) EncryptedCardBackRecords(
        File(context.noBackupFilesDir, directoryName), "${context.packageName}.$directoryName", userAuthentication)
        else MemoryCardBackRecords()
    // Where earlier versions kept card backs and the warning flag; emptied by migrate, then its key is deleted.
    private val legacy: PrivateRecords? = if (persistent) EncryptedPrivateRecords(
        File(context.noBackupFilesDir, legacyDirectoryName), "${context.packageName}.$legacyDirectoryName") else null
    // Set once the old store is empty and its key gone, so later calls skip looking. Guarded by mutex.
    private var migrated = !persistent
    // Whether the details warning was turned off is not secret: it lives in plain preferences, so reading it never
    // needs the card key. In memory when not persistent, like the records. Both are guarded by mutex.
    private val preferences =
        if (persistent) context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE) else null
    private var memoryWarningDismissed = false
    private var memoryAddCardBackTipDismissed = false
    // SECURITY: copies are already encrypted, but stay in noBackupFilesDir like the primaries.
    private val copies = if (persistent && copyKeys != null)
        WalletCopyFiles(File(context.noBackupFilesDir, copiesDirectoryName)) else null
    // The key every card's copy was last found current for in this process; null until checked. Guarded by mutex.
    private var copiesCurrentFor: KeyId? = null
    // Records whose body failed its check when opened in this process: the key works, but they can never be read, so
    // their cards count as lost. Found only by opening, which needs the user. Guarded by mutex.
    private val damaged = mutableSetOf<String>()

    override suspend fun read(cardId: Long): WalletPrivateContent = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireScreenLock()
            // Only the two database reads hold a transaction; decrypting the file no longer makes every save wait.
            // This repository's own writes still wait on the lock; a card deleted meanwhile reads as unavailable.
            val token = db.withTransaction {
                checkReadable(cardId)
                db.walletPrivateIdentity().token(cardId)
            } ?: return@withLock WalletPrivateContent()
            val content = try {
                migrate()
                decode(readRecord(token))
            } catch (error: Exception) {
                throw invalidated(cardId, error)
            }
            tryRefreshCopies()
            content
        }
    }

    override suspend fun save(cardId: Long, content: WalletPrivateContent): WalletPrivateContent {
        content.validated()
        return withContext(Dispatchers.IO + NonCancellable) { mutex.withLock {
            requireScreenLock()
            val (token, next) = try {
                migrate()
                db.withTransaction {
                    checkReadable(cardId)
                    val existing = db.walletPrivateIdentity().token(cardId)
                    val previous = existing?.let { decode(readRecord(it)) } ?: WalletPrivateContent()
                    // Changed elsewhere since the editor opened: an ordinary conflict, named as one.
                    if (content.revision != previous.revision) throw DomainException(ErrorCode.STALE_RECORD)
                    val token = existing ?: UUID.randomUUID().toString()
                    val next = content.copy(revision = previous.revision + 1)
                    if (existing == null) db.walletPrivateIdentity().insert(WalletPrivateIdentity(cardId, token))
                    records.write(token, encode(next), next.revision)
                    token to next
                }
            } catch (error: Exception) {
                throw invalidated(cardId, error)
            }
            // The save stands even when its copy fails or has no key to be sealed to just now: that copy is then
            // behind, and the refresh checks every card again.
            try {
                val target = copyKeys?.copyTarget()
                if (copies != null && target != null) copies.write(token, seal(target, cardId, next))
                else copiesCurrentFor = null
            } catch (error: Exception) {
                copiesCurrentFor = null
            }
            tryRefreshCopies()
            next
        } }
    }

    override suspend fun warningDismissed(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { moveLegacyWarning(); storedWarning() }
    }
    override suspend fun dismissWarning() = withContext(Dispatchers.IO) {
        mutex.withLock { storeWarning(true); legacy?.delete(LEGACY_WARNING); Unit }
    }
    override suspend fun addCardBackTipDismissed(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { storedAddCardBackTip() }
    }
    override suspend fun dismissAddCardBackTip() = withContext(Dispatchers.IO) {
        mutex.withLock { storeAddCardBackTip(true) }
    }
    override suspend fun hasScreenLock(): Boolean = !bound || screenLockSet()

    /**
     * Deletes the files no card links to any more. FK deletion/recovery commits revoke access first, so this is safe to
     * repeat after a crash. [clearPreferences] also resets the warning and, with no card left, deletes the keys.
     */
    suspend fun cleanup(clearPreferences: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (clearPreferences) {
                // The old record first: left behind, it would turn the warning off again on the next start.
                legacy?.delete(LEGACY_WARNING)
                storeWarning(false)
                storeAddCardBackTip(false)
            } else {
                moveLegacyWarning()
            }
            db.withTransaction {
                val live = db.walletPrivateIdentity().tokens().toSet()
                records.names().filter { it !in live }.forEach(records::delete)
                // An old warning record that could not be read just now stays for the next try.
                legacy?.let { old -> old.names().filter { it !in live && it != LEGACY_WARNING }.forEach(old::delete) }
                if (clearPreferences && live.isEmpty()) {
                    records.destroyKey()
                    legacy?.destroyKey()
                }
                cleanCopies(live)
            }
        }
    }

    /** How this device's card backs stand. Needs neither the user nor the screen lock. */
    suspend fun cardBackStatus(): CardBackStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val lost = lostBacksLocked()
            val state = when {
                bound && !screenLockSet() -> CardBackState.NO_SCREEN_LOCK
                lost.isNotEmpty() -> CardBackState.LOST
                else -> CardBackState.PROTECTED
            }
            val recoverable = lost.count { it.copy?.let(::opensHere) == true }
            CardBackStatus(state, lost.size, recoverable)
        }
    }

    /**
     * Deletes the card backs this device can never read again, with their copies; the cards and their faces stay,
     * with empty backs that save as new ones. When the key is gone or invalid for good, every record goes with it,
     * so the next save makes a new key. The links go first, so a stop part way leaves only files no card links to,
     * which [cleanup] deletes. Needs neither the user nor the screen lock. Returns how many were cleared.
     */
    suspend fun clearLostBacks(): Int = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
            val keyLost = records.keyLost()
            val lost = db.withTransaction {
                lostBacksLocked().onEach { db.walletPrivateIdentity().delete(it.cardId) }
            }
            for (back in lost) {
                records.delete(back.token)
                legacy?.delete(back.token)
                copies?.delete(back.token)
                damaged -= back.token
            }
            if (keyLost) {
                records.names().forEach(records::delete)
                records.destroyKey()
                damaged.clear()
            }
            cleanCopies(db.walletPrivateIdentity().tokens().toSet())
            lost.size
        }
    }

    /**
     * [failure], or [WalletPrivateProblem.KEY_INVALIDATED] in its place when it came from card backs this device can
     * never read again: the key is gone or invalid for good (then no card back can be written either), or the record
     * of [cardId] is damaged or missing. Holds mutex.
     */
    private suspend fun invalidated(cardId: Long, failure: Exception): Exception {
        if (failure is WalletPrivateException || failure is DomainException || failure is CancellationException) {
            return failure
        }
        val lost = try {
            records.keyLost() || lostBacksLocked().any { it.cardId == cardId }
        } catch (error: Exception) {
            false
        }
        return if (lost) WalletPrivateException(WalletPrivateProblem.KEY_INVALIDATED, failure) else failure
    }

    /** The record [token] names, decrypted; one whose body fails its check is noted as damaged. Holds mutex. */
    private fun readRecord(token: String): ByteArray = try {
        requireNotNull(records.read(token)) { "Private card storage unavailable" }
    } catch (error: AEADBadTagException) {
        damaged += token
        throw error
    }

    /** A key bound to the user needs a secure lock screen; without one, card backs stay where they are, unread. */
    private fun requireScreenLock() {
        if (bound && !screenLockSet()) throw WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK)
    }

    /**
     * Moves the card backs earlier versions kept into [records]: each one written, read back and compared, then the
     * old files and, last, the old key. One already moved is skipped, so a move cut short (by a kill, or by the user
     * having to be confirmed first) goes on where it stopped; while both stores hold a card, [records] is the one
     * read. An old record that can never be read is not moved but deleted with the rest: its card counts as lost, for
     * its copy to bring back.
     * Holds mutex. Throws like a write does, [WalletPrivateProblem.AUTHENTICATION_REQUIRED] included.
     */
    private suspend fun migrate() {
        val legacy = legacy ?: return
        if (migrated) return
        moveLegacyWarning()
        val old = legacy.names()
        if (old.isNotEmpty()) {
            val moved = records.names()
            for (identity in db.walletPrivateIdentity().all()) {
                if (identity.token in moved || identity.token !in old) continue
                val bytes = try {
                    legacy.read(identity.token)
                } catch (error: Exception) {
                    if (error is RecordLostException || error is AEADBadTagException || legacy.keyLost()) null
                    else throw error
                } ?: continue
                val content = decode(bytes)
                records.write(identity.token, encode(content), content.revision)
                check(decode(requireNotNull(records.read(identity.token))) == content) { "Card back not moved" }
            }
            // What is left belongs to no card, or can never be read, or is a warning record that could not be.
            legacy.names().forEach(legacy::delete)
        }
        legacy.destroyKey()
        migrated = true
    }

    /**
     * The card backs whose primary can never be read again: the device key behind them is gone, or the record is
     * damaged or missing. Each comes with its copy, when it has a readable one, to bring it back from. Needs neither
     * the user nor the screen lock.
     *
     * @throws Exception when that cannot be told just now (the keystore failed in another way).
     */
    suspend fun lostBacks(): List<LostWalletBack> = withContext(Dispatchers.IO) { mutex.withLock { lostBacksLocked() } }

    private suspend fun lostBacksLocked(): List<LostWalletBack> {
        val keyLost = records.keyLost()
        val moved = records.names()
        val old = legacy?.names().orEmpty()
        val oldKeyLost = old.isNotEmpty() && legacy?.keyLost() == true
        return db.walletPrivateIdentity().all().filter { identity ->
            when (identity.token) {
                // A damaged header shows without the key; a damaged body only once it failed to open (see damaged).
                in moved -> keyLost || identity.token in damaged ||
                    runCatching { records.revision(identity.token) }.isFailure
                in old -> oldKeyLost || legacyLost(identity.token)
                else -> true
            }
        }.map { identity ->
            val copy = copies?.let { runCatching { it.read(identity.token) }.getOrNull() }
            LostWalletBack(identity.card_id, identity.token, copy)
        }
    }

    /** Whether the old record [token] names can never be read: damaged, or its key unusable for good. */
    private fun legacyLost(token: String): Boolean {
        val bytes = try {
            legacy?.read(token)
        } catch (error: Exception) {
            if (error is RecordLostException || error is AEADBadTagException) return true
            throw error
        }
        bytes?.fill(0)
        return bytes == null
    }

    /**
     * Writes [backs], opened from their copies, back as primaries, each read back and compared. Only backs still lost
     * and still linked to the same card are written, so a primary that reads again is never replaced by its copy.
     * When the device key is gone, every record goes first, as none can be read and a new key is made only for an
     * empty store; lost backs not among [backs] keep their copies for a later try. Repeatable after a failure or a
     * kill part way: what is not written back yet still counts as lost. Returns how many were written.
     *
     * Throws like a save does, [WalletPrivateProblem.AUTHENTICATION_REQUIRED] and NO_SCREEN_LOCK included.
     */
    internal suspend fun restoreBacks(backs: List<RestoredBack>): Int = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            requireScreenLock()
            check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
            val lost = lostBacksLocked().associate { it.token to it.cardId }
            val todo = backs.filter { lost[it.token] == it.cardId }
            if (todo.isEmpty()) return@withLock 0
            if (records.keyLost()) {
                records.names().forEach(records::delete)
                records.destroyKey()
            }
            for (back in todo) {
                records.write(back.token, encode(back.content), back.content.revision)
                check(decode(requireNotNull(records.read(back.token))) == back.content) { "Card back not restored" }
                damaged -= back.token
            }
            // Copies of the backs written back may be sealed to an older key: the next refresh checks them all. With
            // encryption off nothing refreshes them, so they go now, with key files no copy needs any more. Either
            // way they no longer count as still to be recovered.
            cleanCopies(db.walletPrivateIdentity().tokens().toSet())
            todo.size
        }
    }

    /**
     * The passphrase copies sealed to [keyId], one for each card still linked to its card back, as they are stored: for
     * an encrypted backup, which carries them without opening any. Needs neither the card key nor the user, so a
     * scheduled backup can ask while the phone is locked. A copy missing, unreadable, sealed to another key or made
     * for another card is left out; one behind its card back's revision is kept, as the newest the passphrase opens.
     */
    internal suspend fun copiesFor(keyId: KeyId): List<WalletCopy> = withContext(Dispatchers.IO) {
        val copies = copies ?: return@withContext emptyList()
        mutex.withLock {
            db.walletPrivateIdentity().all().mapNotNull { identity ->
                runCatching { copies.read(identity.token) }.getOrNull()
                    ?.takeIf { it.keyId == keyId && it.cardId == identity.card_id }
            }.distinctBy { it.cardId }
        }
    }

    /**
     * Links the passphrase copies a restored backup carried ([restored]) to the cards it brought back, each under a
     * new token with no primary record: so they count as lost card backs with a copy, and the usual recovery, with the
     * passphrase or the recovery key, writes them back. Call right after the restore commits and before [cleanup],
     * which would otherwise drop key files kept for older copies.
     *
     * [keyFile], the key file the backup carried for its copies and checked with its root key when it was staged, is
     * kept first unless this device has one for that key already. Then only copies sealed to a key file this device
     * has are linked (the one in use, one kept for older copies, the one the restore took over, or [keyFile]): any
     * other could never be opened here, yet would show as a card back to recover. That holds whether backup encryption
     * is on or off. A copy whose card is not here, or whose card already has a card back, is dropped; so are a card's
     * copies after its first. Copy files go first and the links after them in one transaction, so a stop part way
     * leaves only files no card links to, which [cleanup] deletes. Needs neither the card key nor the user. Returns
     * how many were linked.
     */
    internal suspend fun adoptCopies(restored: List<WalletCopy>, keyFile: KeyFile? = null): Int =
        withContext(Dispatchers.IO + NonCancellable) {
            val copies = copies ?: return@withContext 0
            val keys = copyKeys ?: return@withContext 0
            mutex.withLock {
                if (restored.isEmpty()) return@withLock 0
                keyFile?.takeIf { file -> restored.any { it.keyId == file.keyId } }?.let(keys::keepWalletKeyFile)
                val opens = restored.map { it.keyId }.toSet().filter { keys.walletKeyFile(it) != null }.toSet()
                val taken = db.walletPrivateIdentity().all().map { it.card_id }.toSet()
                val links = restored.distinctBy { it.cardId }
                    .filter { it.keyId in opens && it.cardId !in taken && db.wallet().card(it.cardId) != null }
                    .map { copy -> WalletPrivateIdentity(copy.cardId, UUID.randomUUID().toString()) to copy }
                if (links.isEmpty()) return@withLock 0
                links.forEach { (identity, copy) -> copies.write(identity.token, copy) }
                val linked = db.withTransaction {
                    check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
                    links.count { (identity, _) ->
                        // A card deleted, or given a card back, since the check above keeps what it has now.
                        val free = db.wallet().card(identity.card_id) != null &&
                            db.walletPrivateIdentity().token(identity.card_id) == null
                        if (free) db.walletPrivateIdentity().insert(identity)
                        free
                    }
                }
                // Names their keys as still to be recovered at once, so turning encryption off keeps their key files.
                cleanCopies(db.walletPrivateIdentity().tokens().toSet())
                linked
            }
        }

    /**
     * Deletes copies no card links to any more, and then the key files no copy left is sealed to. Once backup
     * encryption is off, no copy is written or refreshed: only those standing for card backs never written here
     * (brought by a restore, still to be recovered) stay, while their key file is here to open them. Their keys are
     * named to the key store as such, so turning encryption off later keeps those key files too. Holds mutex.
     */
    private fun cleanCopies(live: Set<String>) {
        val copies = copies ?: return
        val keys = copyKeys ?: return
        copiesCurrentFor = null
        val written = writtenTokens()
        val keep = if (keys.enabled) live else live.filter { token ->
            token !in written && runCatching { copies.read(token) }.getOrNull()?.let(::opensHere) == true
        }.toSet()
        copies.names().filter { it !in keep }.forEach(copies::delete)
        val left = copies.names()
            .mapNotNull { token -> runCatching { copies.read(token) }.getOrNull()?.let { token to it } }
        keys.keepWalletKeyFiles(left.map { it.second.keyId }.toSet(),
            left.filter { it.first !in written }.map { it.second.keyId }.toSet())
    }

    /** The tokens with a card back written here, old store included: a copy of any other stands for one to recover. */
    private fun writtenTokens(): Set<String> = records.names() + legacy?.names().orEmpty()

    /**
     * Whether [copy] can be opened from this device: always while backup encryption is on (a key file this device
     * lacks may still come from OneDrive), otherwise only with a key file kept here for its key.
     */
    private fun opensHere(copy: WalletCopy): Boolean {
        val keys = copyKeys ?: return false
        return keys.enabled || keys.walletKeyFile(copy.keyId) != null
    }

    /** [refreshCopies], whose failures never fail the read or the save it follows: the next one tries again. */
    private suspend fun tryRefreshCopies() {
        try {
            refreshCopies()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            copiesCurrentFor = null
        }
    }

    /**
     * Brings every card's copy up to its primary: one missing, unreadable, or sealed to another key, card or revision
     * than the primary states is sealed again to the current key, which opens only the primaries that need it. Runs
     * right after a primary was opened, while the key is usable; when it no longer is, the rest waits for next time.
     * Once all are current, it is not repeated in this process until the key changes or a copy fails, and the key
     * files kept for older copies go. A card with no primary keeps its copy, and the key file that opens it.
     */
    private suspend fun refreshCopies() {
        val copies = copies ?: return
        val keys = copyKeys ?: return
        val target = keys.copyTarget() ?: return
        if (copiesCurrentFor == target.keyId) return
        val used = mutableSetOf(target.keyId)
        val restored = mutableSetOf<KeyId>()
        val written = writtenTokens()
        var current = true
        for (identity in db.walletPrivateIdentity().all()) {
            // Nothing in this loop suspends, so a cancel would otherwise go unnoticed until every card was sealed.
            currentCoroutineContext().ensureActive()
            val copy = runCatching { copies.read(identity.token) }.getOrNull()
            val revision = runCatching { records.revision(identity.token) }.getOrNull()
            if (revision == null || identity.token in damaged) {
                copy?.let {
                    used += it.keyId
                    if (identity.token !in written) restored += it.keyId
                }
                continue
            }
            if (copy?.keyId == target.keyId && copy.cardId == identity.card_id && copy.revision == revision) continue
            try {
                val content = decode(readRecord(identity.token))
                copies.write(identity.token, seal(target, identity.card_id, content))
            } catch (error: Exception) {
                current = false
                if (error is WalletPrivateException) break
            }
        }
        // Until every copy is current, an older key file may still be the only way to open one.
        if (!current) return
        keys.keepWalletKeyFiles(used, restored)
        copiesCurrentFor = target.keyId
    }

    private fun seal(target: WalletCopyTarget, cardId: Long, content: WalletPrivateContent): WalletCopy {
        val details = WalletCopySections.details(content)
        val cvv = WalletCopySections.cvv(content)
        try {
            return WalletCopy.seal(target.publicKey, target.keyId, cardId, content.revision, details, cvv)
        } finally {
            details.fill(0)
            cvv.fill(0)
        }
    }

    private fun storedWarning(): Boolean = preferences?.getBoolean(WARNING_DISMISSED, false) ?: memoryWarningDismissed
    private fun storeWarning(dismissed: Boolean) {
        val preferences = preferences ?: run { memoryWarningDismissed = dismissed; return }
        val edit = preferences.edit()
        if (dismissed) edit.putBoolean(WARNING_DISMISSED, true) else edit.remove(WARNING_DISMISSED)
        check(edit.commit()) { "Wallet preferences not saved" }
    }
    private fun storedAddCardBackTip(): Boolean =
        preferences?.getBoolean(ADD_CARD_BACK_TIP_DISMISSED, false) ?: memoryAddCardBackTipDismissed
    private fun storeAddCardBackTip(dismissed: Boolean) {
        val preferences = preferences ?: run { memoryAddCardBackTipDismissed = dismissed; return }
        val edit = preferences.edit()
        if (dismissed) edit.putBoolean(ADD_CARD_BACK_TIP_DISMISSED, true) else edit.remove(ADD_CARD_BACK_TIP_DISMISSED)
        check(edit.commit()) { "Wallet preferences not saved" }
    }

    /**
     * Earlier versions kept the warning flag as an encrypted record. Moves it to the preferences, then deletes the
     * record, so a crash in between only repeats the move. A record that cannot be read just now (a busy keystore)
     * stays for the next try; one that can never be read is dropped, and the warning shows once more.
     */
    private fun moveLegacyWarning() {
        val legacy = legacy ?: return
        if (LEGACY_WARNING !in legacy.names()) return
        val bytes = try {
            legacy.read(LEGACY_WARNING)
        } catch (error: Exception) {
            if (error is AEADBadTagException || error is RecordLostException || legacy.keyLost()) null else return
        }
        if (bytes?.contentEquals(byteArrayOf(1)) == true) storeWarning(true)
        bytes?.fill(0)
        legacy.delete(LEGACY_WARNING)
    }

    private suspend fun checkReadable(cardId: Long) {
        check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
        checkNotNull(db.wallet().card(cardId)) { "Card no longer exists" }
    }

    /**
     * Version 3, except for details still holding a CVV the strict rule refuses. Saves never pass those; they reach
     * here only when a record is moved or brought back from its copy, and they only ever come from a version 1 record
     * (spacing shown, no holder). Written as version 1 again, they stay readable until the next save checks them.
     */
    private fun encode(value: WalletPrivateContent): ByteArray = ByteArrayOutputStream().use { buffer ->
        val legacy = !(walletCvvValid(value.cvv1) && walletCvvValid(value.cvv2))
        if (legacy) require(value.showNumberSpacing && value.holder.isEmpty()) { "Not a version 1 card back" }
        DataOutputStream(buffer).use { out ->
            out.writeInt(if (legacy) 1 else 3)
            out.writeUTF(value.number); out.writeUTF(value.expiry); out.writeUTF(value.cvv1); out.writeUTF(value.cvv2)
            out.writeLong(value.backColor); out.writeLong(value.edgeColor); out.writeLong(value.revision)
            if (!legacy) {
                out.writeBoolean(value.showNumberSpacing)
                out.writeUTF(value.holder)
            }
        }
        buffer.toByteArray()
    }
    private fun decode(bytes: ByteArray): WalletPrivateContent = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readInt()
            check(version in 1..3)
            // Device-only format upgrade: keep v1/v2 readable without exposing or truncating old values.
            // 仅升级本机密文格式；旧版默认显示间隔、持卡人为空，旧 CVV 保留，新保存严格校验，不进入任何导出。
            WalletPrivateContent(input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF(),
                input.readLong(), input.readLong(), input.readLong(),
                if(version >= 2) input.readBoolean() else true,
                if(version >= 3) input.readUTF() else "")
                .validated(legacyCvv = version == 1).also { check(input.available() == 0) }
        }
    } finally { bytes.fill(0) }

    private companion object {
        /** The encrypted record that held the warning flag before it moved to the preferences. */
        const val LEGACY_WARNING = "preferences"
        const val WARNING_DISMISSED = "private_details_warning_dismissed"
        const val ADD_CARD_BACK_TIP_DISMISSED = "add_card_back_tip_dismissed"
    }
}

internal interface PrivateRecords {
    fun read(name: String): ByteArray?
    fun write(name: String, bytes: ByteArray)
    fun names(): Set<String>
    fun delete(name: String)
    fun destroyKey()

    /**
     * True when records exist but the key that wrote them is gone for good (the keystore entry was removed, as after
     * a lock screen reset on some devices), so they can never be read again. False while a failed read may still pass.
     */
    fun keyLost(): Boolean = false
}

/**
 * A record that can never be read again: damaged on disk, or its keystore key exists but can no longer be used. A read
 * failing in any other way (a busy keystore) may pass later.
 */
internal class RecordLostException(cause: Throwable? = null) :
    GeneralSecurityException("record can never be read", cause)

/**
 * Encrypted records in [directory] under the Keystore key [alias], which needs no user confirmation. [allowedName]
 * limits the file names. Card backs were kept like this before they moved to [EncryptedCardBackRecords] (card tokens,
 * and "preferences" for the old warning flag); the AI key and the backup key store use it with their own directory
 * and alias.
 */
internal class EncryptedPrivateRecords(private val directory: File, private val alias: String,
    private val allowedName: (String) -> Boolean = ::walletRecordName) : PrivateRecords {
    // SECURITY: Keep the key in Android Keystore, ciphertext in noBackupFilesDir, and fresh GCM IVs per write.
    // 安全边界：密钥不得导出，文件不得搬到共享/备份目录，nonce 不得复用。不得增加明文兼容或失败降级。
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Local encryption key unavailable" }
        check(directory.listFiles().orEmpty().none { it.name.contains(".bin") }) { "Local encryption key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
    /** The key for reading: one the keystore holds as something else is lost; a failure to hand it out may pass. */
    private fun readKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(alias, null)
        if (key is SecretKey) return key
        if (key != null) throw RecordLostException()
        error("Local encryption key unavailable")
    }
    private fun file(name: String): AtomicFile {
        require(allowedName(name))
        return AtomicFile(File(directory, "$name.bin"))
    }
    override fun read(name: String): ByteArray? {
        val file = file(name)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return file.openRead().use { source ->
            val packed = source.readNBytes(MAX_FILE_SIZE + 1)
            if (packed.size !in OVERHEAD..MAX_FILE_SIZE || packed[0] != 1.toByte()) throw RecordLostException()
            // Authentication failure must propagate; never display unauthenticated or substituted plaintext.
            // 验证失败必须中止读取；禁止返回未认证数据、旧缓存或明文“兼容”结果。
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                try {
                    init(Cipher.DECRYPT_MODE, readKey(), GCMParameterSpec(128, packed.copyOfRange(1, 13)))
                } catch (error: KeyPermanentlyInvalidatedException) {
                    throw RecordLostException(error)
                }
                updateAAD(name.toByteArray(Charsets.UTF_8))
            }.doFinal(packed, 13, packed.size - 13)
        }
    }
    /**
     * @throws IllegalArgumentException when [bytes] is longer than [read] accepts, before anything is written: such a
     *   record would read as lost. It is the caller's mistake, not a [RecordLostException].
     */
    override fun write(name: String, bytes: ByteArray) {
        try {
            require(bytes.size <= MAX_FILE_SIZE - OVERHEAD) { "Record too large" }
            check(directory.isDirectory || directory.mkdirs())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key(true)); updateAAD(name.toByteArray(Charsets.UTF_8))
            }
            val encrypted = cipher.doFinal(bytes)
            val file = file(name)
            val stream = file.startWrite()
            try {
                stream.write(1); stream.write(cipher.iv); stream.write(encrypted); file.finishWrite(stream)
            } catch (error: Exception) { file.failWrite(stream); throw error }
        } finally { bytes.fill(0) }
    }
    override fun names(): Set<String> = directory.listFiles().orEmpty().mapNotNull { file ->
        file.name.removeSuffix(".bak").removeSuffix(".new").takeIf { it.endsWith(".bin") }?.removeSuffix(".bin")
    }.toSet()
    override fun delete(name: String) { file(name).delete() }
    override fun destroyKey() { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) } }
    override fun keyLost(): Boolean =
        names().isNotEmpty() && !KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)

    private companion object {
        /** The largest file [read] takes; a larger one reads as lost. */
        const val MAX_FILE_SIZE = 8192

        /** A file's bytes around the ciphertext of the record: the format byte, the 12-byte IV and the 16-byte tag. */
        const val OVERHEAD = 1 + 12 + 16
    }
}

private fun walletRecordName(name: String): Boolean =
    name == "preferences" || runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
