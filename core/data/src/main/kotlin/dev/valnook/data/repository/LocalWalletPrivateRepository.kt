package dev.valnook.data.repository

import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.withTransaction
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.WalletCopy
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.database.WalletPrivateIdentity
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
 * With [copyKeys], each card back also gets a passphrase copy ([WalletCopy]) while backup encryption is on: sealed to
 * the wallet public key of the key file in use, so writing one needs no passphrase, and only the passphrase or the
 * recovery key opens it. It is what brings card backs back when the device key behind the primary record is lost. A
 * copy is written after its primary; one missing or behind (another revision or key) is written again after the next
 * successful read or save, the moments the primary can be opened.
 */
class LocalWalletPrivateRepository(
    context: Context,
    private val db: ValnookDatabase,
    persistent: Boolean = true,
    directoryName: String = "wallet-private-v1",
    preferencesName: String = "valnook_wallet",
    private val copyKeys: WalletCopyKeys? = null,
    copiesDirectoryName: String = "wallet-copies-v1",
) : WalletPrivateRepository {
    private val mutex = Mutex()
    private val records: PrivateRecords = if (persistent) EncryptedPrivateRecords(
        File(context.noBackupFilesDir, directoryName), "${context.packageName}.$directoryName") else MemoryPrivateRecords()
    // Whether the details warning was turned off is not secret: it lives in plain preferences, so reading it never
    // needs the card key. In memory when not persistent, like the records. Both are guarded by mutex.
    private val preferences =
        if (persistent) context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE) else null
    private var memoryWarningDismissed = false
    // SECURITY: copies are already encrypted, but stay in noBackupFilesDir like the primaries.
    private val copies = if (persistent && copyKeys != null)
        WalletCopyFiles(File(context.noBackupFilesDir, copiesDirectoryName)) else null
    // The key every card's copy was last found current for in this process; null until checked. Guarded by mutex.
    private var copiesCurrentFor: KeyId? = null

    override suspend fun read(cardId: Long): WalletPrivateContent = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Only the two database reads hold a transaction; decrypting the file no longer makes every save wait.
            // This repository's own writes still wait on the lock; a card deleted meanwhile reads as unavailable.
            val token = db.withTransaction {
                checkReadable(cardId)
                db.walletPrivateIdentity().token(cardId)
            } ?: return@withLock WalletPrivateContent()
            decode(requireNotNull(records.read(token)) { "Private card storage unavailable" })
                .also { tryRefreshCopies() }
        }
    }

    override suspend fun save(cardId: Long, content: WalletPrivateContent): WalletPrivateContent {
        content.validated()
        return withContext(Dispatchers.IO + NonCancellable) { mutex.withLock {
            val (token, next) = db.withTransaction {
                checkReadable(cardId)
                val existing = db.walletPrivateIdentity().token(cardId)
                val previous = existing?.let { decode(requireNotNull(records.read(it))) } ?: WalletPrivateContent()
                // Changed elsewhere since the editor opened: an ordinary conflict, named as one.
                if (content.revision != previous.revision) throw DomainException(ErrorCode.STALE_RECORD)
                val token = existing ?: UUID.randomUUID().toString()
                val next = content.copy(revision = previous.revision + 1)
                if (existing == null) db.walletPrivateIdentity().insert(WalletPrivateIdentity(cardId, token))
                records.write(token, encode(next))
                token to next
            }
            // The save stands even when its copy fails: that copy is then behind, and the refresh retries it.
            try {
                val target = copyKeys?.copyTarget()
                if (copies != null && target != null) copies.write(token, seal(target, cardId, next))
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
        mutex.withLock { storeWarning(true); records.delete(LEGACY_WARNING) }
    }

    /**
     * Deletes the files no card links to any more. FK deletion/recovery commits revoke access first, so this is safe to
     * repeat after a crash. [clearPreferences] also resets the warning and, with no card left, deletes the key.
     */
    suspend fun cleanup(clearPreferences: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (clearPreferences) {
                // The old record first: left behind, it would turn the warning off again on the next start.
                records.delete(LEGACY_WARNING)
                storeWarning(false)
            } else {
                moveLegacyWarning()
            }
            db.withTransaction {
                val live = db.walletPrivateIdentity().tokens().toSet()
                // An old warning record that could not be read just now stays for the next try.
                records.names().filter { it !in live && it != LEGACY_WARNING }.forEach(records::delete)
                if (clearPreferences && live.isEmpty()) records.destroyKey()
                cleanCopies(live)
            }
        }
    }

    /**
     * The card backs whose primary can never be read again: the device key behind them is gone, or the record is
     * damaged or missing. Each comes with its copy, when it has a readable one, to bring it back from.
     *
     * @throws Exception when that cannot be told just now (the keystore failed in another way).
     */
    suspend fun lostBacks(): List<LostWalletBack> = withContext(Dispatchers.IO) { mutex.withLock { lostBacksLocked() } }

    private suspend fun lostBacksLocked(): List<LostWalletBack> {
        val keyLost = records.keyLost()
        return db.walletPrivateIdentity().all().filter { keyLost || primaryLost(it.token) }.map { identity ->
            val copy = copies?.let { runCatching { it.read(identity.token) }.getOrNull() }
            LostWalletBack(identity.card_id, identity.token, copy)
        }
    }

    /** Whether the primary [token] names can never be read: missing, damaged, or its key unusable for good. */
    private fun primaryLost(token: String): Boolean {
        val bytes = try {
            records.read(token)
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
     */
    internal suspend fun restoreBacks(backs: List<RestoredBack>): Int = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
            val lost = lostBacksLocked().associate { it.token to it.cardId }
            val todo = backs.filter { lost[it.token] == it.cardId }
            if (todo.isEmpty()) return@withLock 0
            if (records.keyLost()) {
                records.names().forEach(records::delete)
                records.destroyKey()
            }
            for (back in todo) {
                records.write(back.token, encode(back.content))
                check(decode(requireNotNull(records.read(back.token))) == back.content) { "Card back not restored" }
            }
            // Copies of the backs written back may be sealed to an older key: the next refresh checks them all.
            copiesCurrentFor = null
            todo.size
        }
    }

    /**
     * Deletes copies no card links to any more, or all of them once backup encryption is off, and then the key files
     * no copy left is sealed to. Holds mutex.
     */
    private fun cleanCopies(live: Set<String>) {
        val copies = copies ?: return
        val keys = copyKeys ?: return
        copiesCurrentFor = null
        if (keys.enabled) copies.names().filter { it !in live }.forEach(copies::delete) else copies.deleteAll()
        val used = copies.names().mapNotNull { runCatching { copies.read(it)?.keyId }.getOrNull() }
        keys.keepWalletKeyFiles(used.toSet())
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
     * is sealed again to the current key. Opens the primaries, so it runs only right after one was opened. Once all
     * are current, it is not repeated in this process until the key changes or a copy fails, and the key files kept
     * for older copies go. A card whose primary cannot be read keeps its copy, and the key file that opens it.
     */
    private suspend fun refreshCopies() {
        val copies = copies ?: return
        val keys = copyKeys ?: return
        val target = keys.copyTarget() ?: return
        if (copiesCurrentFor == target.keyId) return
        val used = mutableSetOf(target.keyId)
        var current = true
        for (identity in db.walletPrivateIdentity().all()) {
            val copy = runCatching { copies.read(identity.token) }.getOrNull()
            try {
                val content = records.read(identity.token)?.let(::decode)
                if (content == null) {
                    copy?.let { used += it.keyId }
                } else if (copy?.keyId != target.keyId || copy.cardId != identity.card_id ||
                    copy.revision != content.revision) {
                    copies.write(identity.token, seal(target, identity.card_id, content))
                }
            } catch (error: Exception) {
                current = false
                copy?.let { used += it.keyId }
            }
        }
        keys.keepWalletKeyFiles(used)
        if (current) copiesCurrentFor = target.keyId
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

    /**
     * Earlier versions kept the warning flag as an encrypted record. Moves it to the preferences, then deletes the
     * record, so a crash in between only repeats the move. A record that cannot be read just now (a busy keystore)
     * stays for the next try; one that can never be read is dropped, and the warning shows once more.
     */
    private fun moveLegacyWarning() {
        if (LEGACY_WARNING !in records.names()) return
        val bytes = try {
            records.read(LEGACY_WARNING)
        } catch (error: Exception) {
            if (error is AEADBadTagException || error is RecordLostException || records.keyLost()) null else return
        }
        if (bytes?.contentEquals(byteArrayOf(1)) == true) storeWarning(true)
        bytes?.fill(0)
        records.delete(LEGACY_WARNING)
    }

    private suspend fun checkReadable(cardId: Long) {
        check(!db.audit().maintenanceState().maintenance_in_progress) { "Maintenance in progress" }
        checkNotNull(db.wallet().card(cardId)) { "Card no longer exists" }
    }

    private fun encode(value: WalletPrivateContent): ByteArray = ByteArrayOutputStream().use { buffer ->
        DataOutputStream(buffer).use { out ->
            out.writeInt(3)
            out.writeUTF(value.number); out.writeUTF(value.expiry); out.writeUTF(value.cvv1); out.writeUTF(value.cvv2)
            out.writeLong(value.backColor); out.writeLong(value.edgeColor); out.writeLong(value.revision)
            out.writeBoolean(value.showNumberSpacing)
            out.writeUTF(value.holder)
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

private class MemoryPrivateRecords : PrivateRecords {
    private val values = mutableMapOf<String, ByteArray>()
    override fun read(name: String) = values[name]?.copyOf()
    override fun write(name: String, bytes: ByteArray) { values.put(name, bytes.copyOf())?.fill(0); bytes.fill(0) }
    override fun names() = values.keys.toSet()
    override fun delete(name: String) { values.remove(name)?.fill(0) }
    override fun destroyKey() = Unit
}

/**
 * Encrypted records in [directory] under the Keystore key [alias]. [allowedName] limits the file names; the wallet's
 * are card ids, and "preferences" from earlier versions. The AI key reuses it with its own directory and alias.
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
            val packed = source.readNBytes(8193)
            if (packed.size !in 29..8192 || packed[0] != 1.toByte()) throw RecordLostException()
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
    override fun write(name: String, bytes: ByteArray) {
        try {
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
}

private fun walletRecordName(name: String): Boolean =
    name == "preferences" || runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
