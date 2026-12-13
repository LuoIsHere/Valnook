package dev.valnook.data.encryption

import android.content.Context
import android.util.AtomicFile
import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyFileStatus
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.LocalKeyState
import dev.valnook.crypto.RootKey
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.PrivateRecords
import dev.valnook.data.repository.RecordLostException
import dev.valnook.data.repository.WalletCopyKeys
import dev.valnook.data.repository.WalletCopyTarget
import dev.valnook.domain.encryption.SensitiveSync
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject

/**
 * The key file as this device last wrote or adopted it, with the OneDrive version it has there.
 *
 * Read back from [BackupKeyStore.cache], [uploaded] and [eTag] describe the folder connected now: a file that went up
 * to another folder has not reached this one. [changedHere] tells a change made on this device that never went up to
 * any folder; it is what a newer file in the folder throws away.
 */
class CachedKeyFile(
    val bytes: ByteArray,
    val eTag: String?,
    val uploaded: Boolean,
    val changedHere: Boolean = !uploaded,
    /**
     * For a file [changedHere]: the folder file the change was made from (its revision and key id), kept by
     * [BackupKeyStore.saveCache] across further changes; null when unknown. The change goes up only while the folder
     * still holds that file.
     */
    val base: KeyFileVersion? = null,
) {
    /** Null when the cached bytes no longer parse; callers treat that like having no cache. */
    fun parsed(): KeyFile? = runCatching { KeyFile.parse(bytes) }.getOrNull()
}

/** One revision of one root key's key file. */
data class KeyFileVersion(val revision: Long, val keyId: String) {
    fun matches(file: KeyFile) = file.revision == revision && file.keyId.hex == keyId
}

/**
 * The steps of a change that is saved here but not finished in OneDrive. [cleanup] steps only tidy up after a change
 * that is already in effect; they do not stop the user from turning encryption off.
 */
enum class KeyOperation(val cleanup: Boolean = false) {
    /** [KeyProgress.file] replaces the key file (new locks or status); then it becomes the cache. */
    CHANGE,

    /** [KeyProgress.file] is the turned-off key file; once it is in OneDrive this device forgets its key. */
    DISABLE,

    /** Rotation: [KeyProgress.file] (a new root key, [KeyProgress.keyId]) replaces the key file. */
    ROTATE_WRITE,

    /** Rotation: the new key is in use here; waiting for the first checked backup with it. */
    ROTATE_BACKUP(cleanup = true),

    /** Rotation: deleting the backups made with older keys. */
    ROTATE_DELETE(cleanup = true),

    /** A restore brought another root key (in the next-root slot); it takes effect once that restore committed. */
    ADOPT,

    /**
     * [BackupKeyStore.turnOn] under way: the key waits in the next-root slot, [KeyProgress.file] is the key file to
     * cache ([KeyProgress.baseETag] its OneDrive version, [KeyProgress.uploaded]). Finished at the next chance.
     */
    SWITCH,
}

/**
 * One unfinished change. [baseETag] is the OneDrive version the change was made against; [restoreMarker] is the last
 * committed restore id before an [KeyOperation.ADOPT] restore, to tell afterwards whether that restore went through.
 */
class KeyProgress(
    val operation: KeyOperation,
    val file: ByteArray? = null,
    val baseETag: String? = null,
    val keyId: String? = null,
    val restoreMarker: String? = null,
    /** For [KeyOperation.SWITCH]: whether the file to cache is in OneDrive. */
    val uploaded: Boolean = false,
    /**
     * For [KeyOperation.CHANGE]: a change the app made on its own (an image key added to a key file that had none),
     * not one the user asked for. Losing it to another device's change needs no notice.
     */
    val quiet: Boolean = false,
)

/** The non-secret summary screens follow. */
data class KeyStoreSummary(
    val enabled: Boolean = false,
    val enabledAtMs: Long = 0,
    val operation: KeyOperation? = null,
    val uploaded: Boolean = false,
    /** See [BackupKeyStore.markRecoveryUnconfirmed]. */
    val recoveryUnconfirmed: Boolean = false,
    /** See [BackupKeyStore.markChangeDropped]. */
    val changeDropped: Boolean = false,
    /** See [BackupKeyStore.sensitiveSync]. */
    val sensitiveSync: SensitiveSync = SensitiveSync(),
)

/**
 * Backup encryption state of this device, kept apart from the data so clearing the data keeps it, like the OneDrive
 * connection:
 *
 * - whether encryption is on, the key id and since when: plain preferences, readable without any key, so a lost
 *   keystore copy reads as "key unavailable", never as "off";
 * - what backups carry besides the data ([sensitiveSync]): beside them, so turning encryption off ([clear]) turns it
 *   off too. Per device: it is not backed up, and a restore leaves it as it is;
 * - the root key: [EncryptedPrivateRecords] under its own keystore alias (not bound to user authentication, so
 *   scheduled backups run while the phone is locked), in the slots "root" and "next-root";
 * - the key file cache and the progress of a change: plain JSON beside it. The key file holds only locks and is signed.
 * - key files of earlier root keys, while passphrase copies of card backs may still be sealed to them (see
 *   [WalletCopyKeys]): beside the cache, until the copies are written again or encryption is turned off. Those of
 *   copies a restore brought, still to be recovered, stay after that too, until those card backs are recovered or
 *   cleared.
 *
 * Not for demo data. Methods are synchronous file and keystore work: call them off the main thread. Every change is
 * made while holding [changes]; reads are safe at any time.
 */
class BackupKeyStore internal constructor(
    context: Context,
    private val directory: File,
    private val records: PrivateRecords,
    preferencesName: String,
) : WalletCopyKeys {
    private val prefs = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val lock = Any()
    private val summaryFlow = MutableStateFlow(KeyStoreSummary())
    val summary: StateFlow<KeyStoreSummary> = summaryFlow.asStateFlow()

    /**
     * Held by whatever changes or relies on this device's key state across several steps: a backup run, a key
     * operation, and a restore that brings a key. Not reentrant.
     */
    val changes = Mutex()

    init {
        publish()
    }

    override val enabled: Boolean get() = prefs.getBoolean(ENABLED, false)
    val keyId: KeyId? get() = prefs.getString(KEY_ID, null)?.let { runCatching { KeyId.parse(it) }.getOrNull() }
    val enabledAtMs: Long get() = prefs.getLong(ENABLED_AT, 0)

    /**
     * The root key in [slot]; null when there is none or it cannot be read right now. [rootLost] tells whether it will
     * never be readable again; only then may a caller give it up.
     */
    fun root(slot: String = ROOT): RootKey? = synchronized(lock) {
        val bytes = try {
            records.read(slot)
        } catch (_: Exception) {
            null
        } ?: return null
        try {
            runCatching { RootKey.fromBytes(bytes) }.getOrNull()
        } finally {
            bytes.fill(0)
        }
    }

    /** Whether a key is saved in [slot], readable or not. */
    fun hasRoot(slot: String = ROOT): Boolean = synchronized(lock) { slot in records.names() }

    /**
     * Whether the key in [slot] can never be read again: its keystore key is gone or unusable, the record is damaged
     * or fails its integrity check, or encryption is on with no key in [ROOT] at all (its record went with a lost
     * keystore key). A read that failed for another reason (a busy keystore) is not a loss, and an empty [NEXT_ROOT]
     * is just empty.
     */
    fun rootLost(slot: String = ROOT): Boolean = synchronized(lock) {
        if (!hasRoot(slot)) return slot == ROOT && enabled
        try {
            // Decrypted but not a root key: damaged before it was written, and no later read changes that.
            records.read(slot)?.let { bytes -> (bytes.size != RootKey.SIZE).also { bytes.fill(0) } } ?: false
        } catch (error: Exception) {
            error is AEADBadTagException || error is RecordLostException || records.keyLost()
        }
    }

    /**
     * Saves [root] in [slot]. Records whose keystore key is gone are dropped first: they can never be read again, and
     * a new keystore key is never made while they are left.
     */
    fun saveRoot(root: RootKey, slot: String = ROOT) = synchronized(lock) {
        if (records.keyLost()) {
            records.names().forEach { records.delete(it) }
            records.destroyKey()
        }
        records.write(slot, root.copyBytes())
    }

    fun deleteRoot(slot: String) = synchronized(lock) { records.delete(slot) }

    /** Saves [root] as the only key after [rootLost]: every record of the lost keystore key goes first. */
    fun resetRoot(root: RootKey) = synchronized(lock) {
        records.names().forEach { records.delete(it) }
        records.destroyKey()
        saveRoot(root)
    }

    /** The cached key file, its OneDrive state told for the folder connected now (see [CachedKeyFile]). */
    fun cache(): CachedKeyFile? = synchronized(lock) {
        val (json, here) = cacheJson() ?: return null
        runCatching {
            val changedHere = !json.getBoolean("uploaded")
            val uploaded = !changedHere && here
            CachedKeyFile(json.getString("file").toByteArray(Charsets.UTF_8),
                if (json.isNull("eTag") || !here) null else json.getString("eTag"), uploaded, changedHere,
                json.base())
        }.getOrNull()
    }

    /**
     * Saves the key file. One that went up ([CachedKeyFile.uploaded]) belongs to the folder connected now. One changed
     * here stays with the folder of the file it was made from, and keeps that file as its base: the cache it replaces,
     * or that cache's base when it was a change made here too.
     */
    fun saveCache(cache: CachedKeyFile?) = synchronized(lock) {
        val previous = cacheJson()?.first
        val folder = if (cache?.uploaded == true) currentFolder() else previous?.folder() ?: currentFolder()
        val base = cache?.takeIf { it.changedHere }?.let { new ->
            new.base ?: previous?.let { old ->
                if (!old.getBoolean("uploaded")) old.base()
                else runCatching { KeyFile.parse(old.getString("file").toByteArray(Charsets.UTF_8)) }.getOrNull()
                    ?.let { KeyFileVersion(it.revision, it.keyId.hex) }
            }
        }
        // Another root key's file replaces the cache: keep the old one while copies of card backs may be sealed to it,
        // so they still open with its passphrase or recovery key. Its last version here has the newest locks.
        val old = previous?.let { runCatching { KeyFile.parse(it.getString("file").toByteArray(Charsets.UTF_8)) } }
            ?.getOrNull()
        val newId = cache?.parsed()?.keyId
        if (old != null && newId != null && newId != old.keyId) writeKept(old.keyId, old.encode())
        writeJson(CACHE_FILE, cache?.let {
            JSONObject().put("file", it.bytes.toString(Charsets.UTF_8)).put("eTag", it.eTag ?: JSONObject.NULL)
                .put("uploaded", !it.changedHere).put(FOLDER_FIELD, folder ?: JSONObject.NULL)
                .put("baseRevision", base?.revision ?: JSONObject.NULL).put("baseKeyId", base?.keyId ?: JSONObject.NULL)
        })
        publish()
    }

    override fun copyTarget(): WalletCopyTarget? = synchronized(lock) {
        if (!enabled) return null
        val file = cache()?.parsed() ?: return null
        if (file.keyId != keyId || file.status != KeyFileStatus.ACTIVE) return null
        WalletCopyTarget(file.keyId, file.walletPublicKey)
    }

    override fun walletKeyFile(keyId: KeyId): KeyFile? = synchronized(lock) {
        cache()?.parsed()?.takeIf { it.keyId == keyId }
            ?: keptFile(keyId).takeIf { it.baseFile.exists() || File(it.baseFile.path + ".bak").exists() }
                ?.let { runCatching { KeyFile.parse(it.readFully()) }.getOrNull() }
    }

    override fun keepWalletKeyFiles(used: Set<KeyId>, restored: Set<KeyId>) = synchronized(lock) {
        keptIds().filter { it !in used && it !in restored }.forEach { keptFile(it).delete() }
        writeJson(RESTORED_FILE, restored.takeIf { it.isNotEmpty() }
            ?.let { ids -> JSONObject().put("keyIds", JSONArray(ids.map { it.hex }.sorted())) })
    }

    /** The keys [keepWalletKeyFiles] last named for copies still to be recovered; none when unreadable. */
    private fun restoredIds(): Set<KeyId> {
        val ids = readJson(RESTORED_FILE)?.optJSONArray("keyIds") ?: return emptySet()
        return (0 until ids.length()).mapNotNull { runCatching { KeyId.parse(ids.getString(it)) }.getOrNull() }.toSet()
    }

    override fun keepWalletKeyFile(file: KeyFile) = synchronized(lock) {
        if (walletKeyFile(file.keyId) == null) writeKept(file.keyId, file.encode())
    }

    private fun keptFile(keyId: KeyId) = AtomicFile(File(directory, "$KEPT_PREFIX${keyId.hex}.json"))

    private fun keptIds(): Set<KeyId> = directory.listFiles().orEmpty().mapNotNull { file ->
        file.name.removeSuffix(".bak").removeSuffix(".new")
            .takeIf { it.startsWith(KEPT_PREFIX) && it.endsWith(".json") }
            ?.removePrefix(KEPT_PREFIX)?.removeSuffix(".json")?.let { runCatching { KeyId.parse(it) }.getOrNull() }
    }.toSet()

    private fun writeKept(keyId: KeyId, bytes: ByteArray) {
        check(directory.isDirectory || directory.mkdirs())
        val file = keptFile(keyId)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun JSONObject.base(): KeyFileVersion? =
        if (isNull("baseRevision") || isNull("baseKeyId")) null
        else KeyFileVersion(getLong("baseRevision"), getString("baseKeyId"))

    /** The cache as stored, and whether it belongs to the folder connected now. */
    private fun cacheJson(): Pair<JSONObject, Boolean>? = readJson(CACHE_FILE)?.let { it to belongsHere(it.folder()) }

    /**
     * The OneDrive folder now connected, as the coordinator last said. Kept while disconnected, so connecting the same
     * folder again finds everything as it was. Called before every decision on a folder's key file.
     */
    fun connectedTo(folderId: String) = synchronized(lock) {
        if (currentFolder() == folderId) return
        check(prefs.edit().putString(FOLDER, folderId).commit())
        publish()
    }

    private fun currentFolder(): String? = prefs.getString(FOLDER, null)

    /** Whether something saved for [folder] describes the folder now connected. Unknown on either side counts. */
    private fun belongsHere(folder: String?): Boolean =
        folder == null || currentFolder().let { it == null || it == folder }

    private fun JSONObject.folder(): String? =
        optString(FOLDER_FIELD).takeIf { has(FOLDER_FIELD) && !isNull(FOLDER_FIELD) }

    fun progress(): KeyProgress? = synchronized(lock) {
        val json = readJson(PROGRESS_FILE) ?: return null
        runCatching {
            fun text(name: String) = if (json.isNull(name)) null else json.getString(name)
            KeyProgress(
                KeyOperation.valueOf(json.getString("operation")),
                text("file")?.let { Base64.getDecoder().decode(it) },
                text("baseETag"), text("keyId"), text("restoreMarker"), json.optBoolean("uploaded"),
                json.optBoolean("quiet"))
        }.getOrNull()
    }

    fun saveProgress(progress: KeyProgress?) = synchronized(lock) {
        writeJson(PROGRESS_FILE, progress?.let {
            JSONObject().put("operation", it.operation.name)
                .put("file", it.file?.let { bytes -> Base64.getEncoder().encodeToString(bytes) } ?: JSONObject.NULL)
                .put("baseETag", it.baseETag ?: JSONObject.NULL).put("keyId", it.keyId ?: JSONObject.NULL)
                .put("restoreMarker", it.restoreMarker ?: JSONObject.NULL).put("uploaded", it.uploaded)
                .put("quiet", it.quiet)
        })
        publish()
    }

    /**
     * Turns encryption on with [root], also over a key in use. The key and what to cache are saved first as a
     * [KeyOperation.SWITCH] (replacing any other progress, which the switch makes moot), then put in place. A failure
     * or a kill part way leaves that progress, and [resumeSwitch] finishes it: never encryption off on a device that
     * had it on (exports would go out in the clear), never on without its key.
     */
    fun turnOn(root: RootKey, keyId: KeyId, cache: CachedKeyFile, atMs: Long) = synchronized(lock) {
        saveRoot(root, NEXT_ROOT)
        saveProgress(KeyProgress(KeyOperation.SWITCH, cache.bytes, cache.eTag, keyId.hex, uploaded = cache.uploaded))
        finishSwitch(root, keyId, cache, atMs)
    }

    /** Finishes a [KeyOperation.SWITCH] a failure or kill cut short; one whose key is gone for good is given up. */
    fun resumeSwitch(atMs: Long) = synchronized(lock) {
        val progress = progress()?.takeIf { it.operation == KeyOperation.SWITCH } ?: return
        val keyId = progress.keyId?.let { runCatching { KeyId.parse(it) }.getOrNull() }
        val file = progress.file
        val root = root(NEXT_ROOT)
        if (root != null && keyId != null && file != null) {
            root.use { finishSwitch(it, keyId, CachedKeyFile(file, progress.baseETag, progress.uploaded), atMs) }
            return
        }
        root?.close()
        if (keyId != null && file != null && hasRoot(NEXT_ROOT) && !rootLost(NEXT_ROOT)) return
        records.delete(NEXT_ROOT)
        saveProgress(null)
    }

    /**
     * Repeatable: each step writes the same outcome again. The old cache stays until replaced, as the new one's base.
     */
    private fun finishSwitch(root: RootKey, keyId: KeyId, cache: CachedKeyFile, atMs: Long) {
        AtomicFile(File(directory, ACKNOWLEDGED_FILE)).delete()
        saveRoot(root)
        saveCache(cache)
        setEnabled(keyId, atMs)
        records.delete(NEXT_ROOT)
        AtomicFile(File(directory, PROGRESS_FILE)).delete()
        publish()
    }

    /**
     * Switches to the root key [keyId] of a key replacement. Encryption stays on since the time it was turned on;
     * [nowMs] only when that is unknown.
     */
    fun switchKey(keyId: KeyId, nowMs: Long) = synchronized(lock) {
        setEnabled(keyId, enabledAtMs.takeIf { enabled && it > 0 } ?: nowMs)
    }

    fun setEnabled(keyId: KeyId, atMs: Long) = synchronized(lock) {
        check(prefs.edit().putBoolean(ENABLED, true).putString(KEY_ID, keyId.hex).putLong(ENABLED_AT, atMs).commit())
        publish()
    }

    /**
     * Turns encryption off here: the preferences first, then the files, then the keystore key. [acknowledgedDisabled]
     * is the turned-off key file this device wrote or checked, kept so it can keep backing up in the clear into that
     * directory (see [dev.valnook.crypto.LocalKeyState.acknowledgedDisabled]); null when it has none. Key files that
     * copies of card backs still to be recovered need stay (see [keepWalletKeyFiles]).
     *
     * Image keys retired before, and [retire] for the folder connected now, outlive the root key: all of them are
     * saved before anything goes, and the keystore key that protects them stays while there are any. Throws before
     * changing anything while the retired keys cannot be read just now, or when they are more than their record holds
     * ([IllegalArgumentException]; never dropped as if they were lost).
     */
    fun clear(acknowledgedDisabled: ByteArray? = null, retire: List<ImageKey> = emptyList()) = synchronized(lock) {
        // The connected folder and a notice the user has yet to read are not encryption state.
        val folder = currentFolder()
        val dropped = prefs.getBoolean(CHANGE_DROPPED, false)
        val kept = retiredToKeep()
        try {
            val added = retire.filter { key -> kept.none { it.key.id == key.id } }
            val retired = kept + added.map { RetiredKey(folder, it) }
            // Written first, so a process ended part way through never leaves them only in memory.
            if (added.isNotEmpty()) writeRetired(retired)
            check(prefs.edit().clear().putString(FOLDER, folder).putBoolean(CHANGE_DROPPED, dropped).commit())
            clearFiles(keepRetired = retired.isNotEmpty())
            // Records left without their keystore key would count as lost (see PrivateRecords.keyLost).
            if (retired.isEmpty()) records.destroyKey()
        } finally {
            kept.forEach { it.key.close() }
        }
        acknowledgedDisabled?.let(::acknowledgeDisabled)
        publish()
    }

    /**
     * The retired keys [clear] keeps: none when there are none or they can never be read again (damaged, or their
     * keystore key gone for good). Throws while they cannot be read just now, so they are never cleared away unread.
     */
    private fun retiredToKeep(): List<RetiredKey> {
        val bytes = try {
            records.read(RETIRED_IMAGE_KEYS)
        } catch (error: Exception) {
            if (error is AEADBadTagException || error is RecordLostException || records.keyLost()) null else throw error
        } ?: return emptyList()
        return parseRetired(bytes).orEmpty()
    }

    /** An image key of a key file this device turned off while connected to [folder]. */
    class RetiredKey(val folder: String?, val key: ImageKey)

    /**
     * The image keys of key files this device turned off whose pictures may still be encrypted in [folder]: those
     * retired while it was connected, or with no folder known. They stay, apart from the root key and through [clear],
     * until those pictures are back in the plain pool ([dropRetired]). Empty when there are none or they cannot be
     * read right now; the caller closes them.
     */
    fun retiredImageKeys(folder: String): List<ImageKey> = synchronized(lock) {
        val all = readRetired().orEmpty()
        all.filter { it.folder != null && it.folder != folder }.forEach { it.key.close() }
        all.filter { it.folder == null || it.folder == folder }.map { it.key }
    }

    /** The ids of [retiredImageKeys] for the folder connected now. */
    fun retiredIds(): Set<KeyId> = synchronized(lock) {
        val all = readRetired().orEmpty()
        val folder = currentFolder()
        try {
            all.filter { it.folder == null || it.folder == folder }.mapTo(mutableSetOf()) { it.key.id }
        } finally {
            all.forEach { it.key.close() }
        }
    }

    /** Forgets the retired image keys [ids]: their pictures are no longer encrypted with them. */
    fun dropRetired(ids: Collection<KeyId>) = synchronized(lock) {
        val all = readRetired() ?: return
        try {
            val left = all.filter { it.key.id !in ids }
            if (left.size == all.size) return
            if (left.isEmpty()) records.delete(RETIRED_IMAGE_KEYS) else writeRetired(left)
        } finally {
            all.forEach { it.key.close() }
        }
    }

    /** One entry per key: the folder (2-byte length, 0xFFFF for none, then UTF-8), the id in hex, then the key. */
    private fun writeRetired(keys: List<RetiredKey>) {
        val folders = keys.map { it.folder?.toByteArray(Charsets.UTF_8) }
        val bytes = ByteArray(1 + keys.indices.sumOf { 2 + (folders[it]?.size ?: 0) + 32 + ImageKey.SIZE })
        bytes[0] = RETIRED_VERSION
        var at = 1
        keys.forEachIndexed { index, retired ->
            val folder = folders[index]
            val length = folder?.size ?: 0xFFFF
            bytes[at++] = (length shr 8).toByte()
            bytes[at++] = length.toByte()
            folder?.copyInto(bytes, at)?.also { at += folder.size }
            retired.key.id.hex.toByteArray(Charsets.US_ASCII).copyInto(bytes, at).also { at += 32 }
            val key = retired.key.copyBytes()
            key.copyInto(bytes, at)
            key.fill(0)
            at += ImageKey.SIZE
        }
        records.write(RETIRED_IMAGE_KEYS, bytes)
    }

    /** The retired keys; null when there are none, they cannot be read right now, or the record is damaged. */
    private fun readRetired(): List<RetiredKey>? {
        val bytes = try { records.read(RETIRED_IMAGE_KEYS) } catch (_: Exception) { null } ?: return null
        return parseRetired(bytes)
    }

    /** The retired keys in [bytes], which it clears; null when the record is damaged. */
    private fun parseRetired(bytes: ByteArray): List<RetiredKey>? {
        val keys = mutableListOf<RetiredKey>()
        try {
            if (bytes.isEmpty() || bytes[0] != RETIRED_VERSION) return null
            var at = 1
            while (at < bytes.size) {
                if (at + 2 > bytes.size) return null
                val length = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
                at += 2
                val folder = if (length == 0xFFFF) null else {
                    if (at + length > bytes.size) return null
                    String(bytes, at, length, Charsets.UTF_8).also { at += length }
                }
                if (at + 32 + ImageKey.SIZE > bytes.size) return null
                val hex = String(bytes, at, 32, Charsets.US_ASCII)
                val id = runCatching { KeyId.parse(hex) }.getOrNull() ?: return null
                at += 32
                val key = bytes.copyOfRange(at, at + ImageKey.SIZE)
                at += ImageKey.SIZE
                keys += RetiredKey(folder, ImageKey.fromBytes(id, key))
                key.fill(0)
            }
            return keys.toList().also { keys.clear() }
        } finally {
            bytes.fill(0)
            keys.forEach { it.key.close() }
        }
    }

    /** While encryption is off: [file] is a turned-off key file this device checked or the user accepted. */
    fun acknowledgeDisabled(file: ByteArray) = synchronized(lock) {
        check(!enabled)
        writeJson(ACKNOWLEDGED_FILE, JSONObject().put("file", file.toString(Charsets.UTF_8))
            .put(FOLDER_FIELD, currentFolder() ?: JSONObject.NULL))
    }

    /** Drops the file [acknowledgeDisabled] kept (see [dev.valnook.crypto.KeyDecisions.supersedesAcknowledged]). */
    fun forgetAcknowledged() = synchronized(lock) {
        AtomicFile(File(directory, ACKNOWLEDGED_FILE)).delete()
    }

    /**
     * The revision of the key file this device last took from or wrote to the folder connected now: the cache while on
     * (see [floor]), the acknowledged turned-off file while off. A folder file older than this is an old file put back
     * ([dev.valnook.crypto.KeyDecisions.isOlder]); another folder has revisions of its own.
     */
    fun lastTaken(): Long? = synchronized(lock) { if (enabled) floor() else acknowledgedDisabled()?.revision }

    /**
     * The revision below which the connected folder's file is an old one put back: the cached file's, or for a change
     * made here that has not gone up, the file it was made from. Null for a cache of another folder.
     */
    private fun floor(): Long? {
        val cache = cacheJson()?.takeIf { it.second }?.let { cache() } ?: return null
        return if (cache.changedHere) cache.base?.revision else cache.parsed()?.revision
    }

    /** The file [acknowledgeDisabled] kept for the folder connected now; null when none is or it is unreadable. */
    fun acknowledgedDisabled(): KeyFile? = synchronized(lock) {
        val json = readJson(ACKNOWLEDGED_FILE)?.takeIf { belongsHere(it.folder()) } ?: return null
        runCatching { KeyFile.parse(json.getString("file").toByteArray(Charsets.UTF_8)) }.getOrNull()
    }

    /** What [dev.valnook.crypto.KeyDecisions] needs. The root key is the caller's to close. */
    fun localState(): LocalKeyState = synchronized(lock) {
        if (!enabled) return LocalKeyState(enabled = false, acknowledgedDisabled = acknowledgedDisabled())
        val cache = cache()
        val progress = progress()
        LocalKeyState(
            enabled = true,
            keyId = keyId,
            root = root(),
            cached = cache?.parsed(),
            floor = floor(),
            uploaded = cache?.uploaded == true,
            changing = progress?.operation == KeyOperation.CHANGE || cache?.changedHere == true,
            disabling = progress?.operation == KeyOperation.DISABLE,
            rotatingTo = progress?.takeIf { it.operation == KeyOperation.ROTATE_WRITE }?.keyId
                ?.let { runCatching { KeyId.parse(it) }.getOrNull() },
        )
    }

    /**
     * A change made on this device was dropped without the user being there: another device changed the key file
     * first. Kept until [dismissChangeDropped], so the user learns that a new passphrase, recovery key, key or turning
     * off did not take effect.
     */
    fun markChangeDropped() = synchronized(lock) {
        check(prefs.edit().putBoolean(CHANGE_DROPPED, true).commit())
        publish()
    }

    fun dismissChangeDropped() = synchronized(lock) {
        check(prefs.edit().remove(CHANGE_DROPPED).commit())
        publish()
    }

    /** What backups made here carry besides the data; all off while encryption is off. */
    val sensitiveSync: SensitiveSync get() = synchronized(lock) {
        if (!enabled) SensitiveSync() else prefs.getBoolean(SYNC_CARDS, false).let { cards ->
            SensitiveSync(cards, cards && prefs.getBoolean(SYNC_CVV, false), prefs.getBoolean(SYNC_AI_KEY, false),
                prefs.getBoolean(SYNC_QUOTE_KEYS, false))
        }
    }

    /**
     * Sets [sensitiveSync]; the CVVs are kept only with the cards. False, with nothing changed, while encryption is
     * off: turning it off and this check are under the same lock, so a switch never outlives encryption.
     */
    fun setSensitiveSync(sync: SensitiveSync): Boolean = synchronized(lock) {
        if (!enabled) return@synchronized false
        check(prefs.edit().putBoolean(SYNC_CARDS, sync.cards).putBoolean(SYNC_CVV, sync.cards && sync.cvv)
            .putBoolean(SYNC_AI_KEY, sync.aiKey).putBoolean(SYNC_QUOTE_KEYS, sync.quoteKeys).commit())
        publish()
        true
    }

    /**
     * The step in progress and the cached file go first: left behind by a process ended part way through, they would
     * run that step again once encryption is off here, and its clean-up would undo a confirmation made since.
     */
    private fun clearFiles(keepRetired: Boolean) {
        // Copies a restore brought, still to be recovered, keep the key files that open them: the passphrase or the
        // recovery key still brings those card backs back once encryption is off. The file in use is kept for them
        // as it stands, before it goes with the rest; a process ended in between leaves only a file kept twice.
        val restored = restoredIds()
        cache()?.parsed()?.takeIf { it.keyId in restored && keptIds().none { id -> id == it.keyId } }
            ?.let { writeKept(it.keyId, it.encode()) }
        AtomicFile(File(directory, PROGRESS_FILE)).delete()
        AtomicFile(File(directory, CACHE_FILE)).delete()
        AtomicFile(File(directory, ACKNOWLEDGED_FILE)).delete()
        // The other copies of card backs go with encryption; so do the key files kept for them.
        keptIds().filter { it !in restored }.forEach { keptFile(it).delete() }
        records.names().filter { !keepRetired || it != RETIRED_IMAGE_KEYS }.forEach { records.delete(it) }
    }

    /**
     * Marks the recovery key that [file] locks as shown to the user but not yet typed back, before [file] is saved
     * here. The mark holds the fingerprint of that lock (public, like the whole key file), so it counts only while
     * this device's key file, or the change on its way, still has that recovery key: a newer recovery key made
     * anywhere, joining another key or turning encryption off ends it without anyone clearing it.
     */
    fun markRecoveryUnconfirmed(file: KeyFile) = synchronized(lock) {
        check(prefs.edit().putString(UNCONFIRMED_RECOVERY, recoveryFingerprint(file)).commit())
        publish()
    }

    /** The user typed the recovery key back: the mark from [markRecoveryUnconfirmed] goes. */
    fun confirmRecovery() = synchronized(lock) {
        check(prefs.edit().remove(UNCONFIRMED_RECOVERY).commit())
        publish()
    }

    private fun recoveryUnconfirmed(): Boolean {
        val mark = prefs.getString(UNCONFIRMED_RECOVERY, null) ?: return false
        return listOfNotNull(cache()?.bytes, progress()?.file)
            .mapNotNull { runCatching { KeyFile.parse(it) }.getOrNull() }
            .any { recoveryFingerprint(it) == mark }
    }

    private fun recoveryFingerprint(file: KeyFile): String =
        MessageDigest.getInstance("SHA-256").digest(file.recoveryRoot).joinToString("") { "%02x".format(it) }

    private fun publish() {
        summaryFlow.value = KeyStoreSummary(enabled, enabledAtMs, progress()?.operation, cache()?.uploaded == true,
            recoveryUnconfirmed(), prefs.getBoolean(CHANGE_DROPPED, false), sensitiveSync)
    }

    private fun readJson(name: String): JSONObject? {
        val file = AtomicFile(File(directory, name))
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return runCatching { JSONObject(file.readFully().toString(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeJson(name: String, json: JSONObject?) {
        val file = AtomicFile(File(directory, name))
        if (json == null) {
            file.delete()
            return
        }
        check(directory.isDirectory || directory.mkdirs())
        val stream = file.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    companion object {
        const val ROOT = "root"

        /** A root key that is not in use yet: a rotation's new key, or one a restore brought. */
        const val NEXT_ROOT = "next-root"

        /** The image keys of turned-off key files, see [retiredImageKeys]. */
        private const val RETIRED_IMAGE_KEYS = "retired-image-keys"
        private const val RETIRED_VERSION: Byte = 1

        private const val DIRECTORY = "backup-key-v1"
        private const val PREFERENCES = "valnook_backup_encryption"
        private const val ENABLED = "enabled"
        private const val KEY_ID = "key_id"
        private const val ENABLED_AT = "enabled_at_ms"
        private const val UNCONFIRMED_RECOVERY = "unconfirmed_recovery"
        private const val CHANGE_DROPPED = "change_dropped"
        private const val SYNC_CARDS = "sync_cards"
        private const val SYNC_CVV = "sync_cvv"
        private const val SYNC_AI_KEY = "sync_ai_key"
        private const val SYNC_QUOTE_KEYS = "sync_quote_keys"
        private const val FOLDER = "folder_id"
        private const val FOLDER_FIELD = "folder"
        private const val CACHE_FILE = "keyfile.json"
        private const val PROGRESS_FILE = "progress.json"
        private const val ACKNOWLEDGED_FILE = "disabled-keyfile.json"

        /** Followed by the key id: a key file kept for older copies of card backs. */
        private const val KEPT_PREFIX = "wallet-keyfile-"

        /** The key ids of copies a restore brought that are still to be recovered; see [keepWalletKeyFiles]. */
        private const val RESTORED_FILE = "wallet-keyfiles-restored.json"

        /** The names of the keystore-protected records the store keeps. */
        internal fun isRecordName(name: String): Boolean =
            name == ROOT || name == NEXT_ROOT || name == RETIRED_IMAGE_KEYS

        /** The real store; [directoryName] and [preferencesName] change only in tests. */
        fun create(
            context: Context,
            directoryName: String = DIRECTORY,
            preferencesName: String = PREFERENCES,
        ): BackupKeyStore {
            val directory = File(context.noBackupFilesDir, directoryName)
            val records = EncryptedPrivateRecords(directory, "${context.packageName}.$directoryName", ::isRecordName)
            return BackupKeyStore(context.applicationContext, directory, records, preferencesName)
        }
    }
}
