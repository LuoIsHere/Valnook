package dev.valnook.data.encryption

import android.content.Context
import android.util.AtomicFile
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.LocalKeyState
import dev.valnook.crypto.RootKey
import dev.valnook.data.repository.EncryptedPrivateRecords
import dev.valnook.data.repository.PrivateRecords
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/** The key file as this device last wrote or adopted it, with the OneDrive version it has there. */
class CachedKeyFile(val bytes: ByteArray, val eTag: String?, val uploaded: Boolean) {
    /** Null when the cached bytes no longer parse; callers treat that like having no cache. */
    fun parsed(): KeyFile? = runCatching { KeyFile.parse(bytes) }.getOrNull()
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
)

/** The non-secret summary screens follow. */
data class KeyStoreSummary(
    val enabled: Boolean = false,
    val enabledAtMs: Long = 0,
    val operation: KeyOperation? = null,
    val uploaded: Boolean = false,
    /** See [BackupKeyStore.markRecoveryUnconfirmed]. */
    val recoveryUnconfirmed: Boolean = false,
)

/**
 * Backup encryption state of this device, kept apart from the data so clearing the data keeps it, like the OneDrive
 * connection:
 *
 * - whether encryption is on, the key id and since when: plain preferences, readable without any key, so a lost
 *   keystore copy reads as "key unavailable", never as "off";
 * - the root key: [EncryptedPrivateRecords] under its own keystore alias (not bound to user authentication, so
 *   scheduled backups run while the phone is locked), in the slots "root" and "next-root";
 * - the key file cache and the progress of a change: plain JSON beside it. The key file holds only locks and is signed.
 *
 * Not for demo data. Methods are synchronous file and keystore work: call them off the main thread. Every change is
 * made while holding [changes]; reads are safe at any time.
 */
class BackupKeyStore internal constructor(
    context: Context,
    private val directory: File,
    private val records: PrivateRecords,
    preferencesName: String,
) {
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

    val enabled: Boolean get() = prefs.getBoolean(ENABLED, false)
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
     * Whether the key in [slot] can never be read again: its keystore key is gone, the record fails its integrity
     * check, or encryption is on with no key in [ROOT] at all (its record went with a lost keystore key). A read that
     * failed for another reason (a busy keystore) is not a loss, and an empty [NEXT_ROOT] is just empty.
     */
    fun rootLost(slot: String = ROOT): Boolean = synchronized(lock) {
        if (!hasRoot(slot)) return slot == ROOT && enabled
        try {
            records.read(slot)?.fill(0)
            false
        } catch (error: Exception) {
            error is AEADBadTagException || records.keyLost()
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

    fun cache(): CachedKeyFile? = synchronized(lock) {
        val json = readJson(CACHE_FILE) ?: return null
        runCatching {
            CachedKeyFile(json.getString("file").toByteArray(Charsets.UTF_8),
                if (json.isNull("eTag")) null else json.getString("eTag"), json.getBoolean("uploaded"))
        }.getOrNull()
    }

    fun saveCache(cache: CachedKeyFile?) = synchronized(lock) {
        writeJson(CACHE_FILE, cache?.let {
            JSONObject().put("file", it.bytes.toString(Charsets.UTF_8)).put("eTag", it.eTag ?: JSONObject.NULL)
                .put("uploaded", it.uploaded)
        })
        publish()
    }

    fun progress(): KeyProgress? = synchronized(lock) {
        val json = readJson(PROGRESS_FILE) ?: return null
        runCatching {
            fun text(name: String) = if (json.isNull(name)) null else json.getString(name)
            KeyProgress(
                KeyOperation.valueOf(json.getString("operation")),
                text("file")?.let { Base64.getDecoder().decode(it) },
                text("baseETag"), text("keyId"), text("restoreMarker"))
        }.getOrNull()
    }

    fun saveProgress(progress: KeyProgress?) = synchronized(lock) {
        writeJson(PROGRESS_FILE, progress?.let {
            JSONObject().put("operation", it.operation.name)
                .put("file", it.file?.let { bytes -> Base64.getEncoder().encodeToString(bytes) } ?: JSONObject.NULL)
                .put("baseETag", it.baseETag ?: JSONObject.NULL).put("keyId", it.keyId ?: JSONObject.NULL)
                .put("restoreMarker", it.restoreMarker ?: JSONObject.NULL)
        })
        publish()
    }

    /**
     * Turns encryption on with [root]: anything left from before goes first, then the key, the cache and last the
     * preferences, so a process ended part way leaves encryption off.
     */
    fun turnOn(root: RootKey, keyId: KeyId, cache: CachedKeyFile, atMs: Long) = synchronized(lock) {
        clearFiles()
        saveRoot(root)
        saveCache(cache)
        setEnabled(keyId, atMs)
    }

    /** Marks encryption on with [keyId]; the key in the root slot must already be that key. */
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
     * directory (see [dev.valnook.crypto.LocalKeyState.acknowledgedDisabled]); null when it has none.
     */
    fun clear(acknowledgedDisabled: ByteArray? = null) = synchronized(lock) {
        check(prefs.edit().clear().commit())
        clearFiles()
        records.destroyKey()
        acknowledgedDisabled?.let(::acknowledgeDisabled)
        publish()
    }

    /** While encryption is off: [file] is a turned-off key file this device checked or the user accepted. */
    fun acknowledgeDisabled(file: ByteArray) = synchronized(lock) {
        check(!enabled)
        writeJson(ACKNOWLEDGED_FILE, JSONObject().put("file", file.toString(Charsets.UTF_8)))
    }

    /** Drops the file [acknowledgeDisabled] kept (see [dev.valnook.crypto.KeyDecisions.supersedesAcknowledged]). */
    fun forgetAcknowledged() = synchronized(lock) {
        AtomicFile(File(directory, ACKNOWLEDGED_FILE)).delete()
    }

    /**
     * The key file this device last took for its folder: the cache while on, the acknowledged turned-off file while
     * off. A folder file older than this is an old file put back ([dev.valnook.crypto.KeyDecisions.isOlder]).
     */
    fun lastTaken(): KeyFile? = synchronized(lock) { if (enabled) cache()?.parsed() else acknowledgedDisabled() }

    /** The file [acknowledgeDisabled] kept; null when there is none or it no longer parses. */
    fun acknowledgedDisabled(): KeyFile? = synchronized(lock) {
        val json = readJson(ACKNOWLEDGED_FILE) ?: return null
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
            uploaded = cache?.uploaded == true,
            disabling = progress?.operation == KeyOperation.DISABLE,
            rotatingTo = progress?.takeIf { it.operation == KeyOperation.ROTATE_WRITE }?.keyId
                ?.let { runCatching { KeyId.parse(it) }.getOrNull() },
        )
    }

    private fun clearFiles() {
        records.names().forEach { records.delete(it) }
        AtomicFile(File(directory, CACHE_FILE)).delete()
        AtomicFile(File(directory, PROGRESS_FILE)).delete()
        AtomicFile(File(directory, ACKNOWLEDGED_FILE)).delete()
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
            recoveryUnconfirmed())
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

        private const val DIRECTORY = "backup-key-v1"
        private const val PREFERENCES = "valnook_backup_encryption"
        private const val ENABLED = "enabled"
        private const val KEY_ID = "key_id"
        private const val ENABLED_AT = "enabled_at_ms"
        private const val UNCONFIRMED_RECOVERY = "unconfirmed_recovery"
        private const val CACHE_FILE = "keyfile.json"
        private const val PROGRESS_FILE = "progress.json"
        private const val ACKNOWLEDGED_FILE = "disabled-keyfile.json"

        /** The real store; [directoryName] and [preferencesName] change only in tests. */
        fun create(
            context: Context,
            directoryName: String = DIRECTORY,
            preferencesName: String = PREFERENCES,
        ): BackupKeyStore {
            val directory = File(context.noBackupFilesDir, directoryName)
            val records = EncryptedPrivateRecords(directory, "${context.packageName}.$directoryName") {
                it == ROOT || it == NEXT_ROOT
            }
            return BackupKeyStore(context.applicationContext, directory, records, preferencesName)
        }
    }
}
