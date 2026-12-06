package dev.valnook.crypto

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable

/** Whether the backups of a directory are encrypted. A disabled file keeps its locks so old backups stay openable. */
enum class KeyFileStatus(internal val text: String) { ACTIVE("active"), DISABLED("disabled") }

/**
 * The key file of one backup directory, `valnook-key.json`: the root key's id, the locks that open it, the wallet key
 * pair and a signature. Format, fixed by the backup format:
 *
 * - UTF-8 JSON, at most [MAX_SIZE] bytes, with exactly the fields formatVersion (1), revision, keyId, status
 *   ("active" or "disabled"), kdf, passphraseRoot, recoveryRoot, walletPublicKey, passphraseWallet, recoveryWallet,
 *   imageKeys (only when there is at least one) and mac. Binary values are standard Base64;
 * - imageKeys: the image key generations, oldest first, each {"id", "lock"} with the key locked by this file's root
 *   key (see [ImageKey]). The last one is current: new pictures use only it, older ones stay to read what they
 *   encrypted. A file without the field has none yet;
 * - revision: 1 for a directory's first file and one more for every file written after it, a new root key's included,
 *   so a directory's revisions only go up. Devices refuse a file whose revision is below the one they last took, which
 *   stops an old, validly signed file from being put back (for example to bring back a replaced recovery key);
 * - mac = HMAC-SHA256 under the root key's [Labels.KEYFILE_MAC] key over the canonical body: the other fields in the
 *   order above as compact JSON (no whitespace), exactly as [encode] writes them.
 *
 * Only a holder of the root key can sign, so a file that fails [verify] is never acted on: not to turn encryption off,
 * not to swap the root key, not to accept new locks. A parsed file is not trusted until [verify] passes.
 */
class KeyFile private constructor(
    val revision: Long,
    val keyId: KeyId,
    val status: KeyFileStatus,
    val kdf: KdfParams,
    passphraseRoot: ByteArray,
    recoveryRoot: ByteArray,
    walletPublicKey: ByteArray,
    passphraseWallet: ByteArray,
    recoveryWallet: ByteArray,
    imageKeys: List<ImageKeyLock>,
    private val mac: ByteArray,
) {
    private val imageKeyLocks = imageKeys.map { ImageKeyLock(it.id, it.lock.copyOf()) }
    private val passphraseRootLock = passphraseRoot.copyOf()
    private val recoveryRootLock = recoveryRoot.copyOf()
    private val walletPublic = walletPublicKey.copyOf()
    private val passphraseWalletLock = passphraseWallet.copyOf()
    private val recoveryWalletLock = recoveryWallet.copyOf()

    val passphraseRoot: ByteArray get() = passphraseRootLock.copyOf()
    val recoveryRoot: ByteArray get() = recoveryRootLock.copyOf()
    val walletPublicKey: ByteArray get() = walletPublic.copyOf()

    /** The image key generations, oldest first; empty in a file made before pictures were encrypted. */
    val imageKeyIds: List<KeyId> get() = imageKeyLocks.map { it.id }

    /** The generation new pictures use; null when the file has none yet. */
    val currentImageKeyId: KeyId? get() = imageKeyLocks.lastOrNull()?.id

    private val body: ByteArray by lazy { canonicalBody() }

    /** The file as uploaded: the canonical body with the mac appended as the last field. */
    fun encode(): ByteArray = formatJson.encodeToString(FileJson.serializer(), json(encodeBase64(mac)))
        .toByteArray(Charsets.UTF_8)

    /** True when [root] signed this file; constant time. */
    fun verify(root: RootKey): Boolean = MessageDigest.isEqual(mac, sign(root, body))

    /** Same content, whatever the whitespace of the uploaded bytes. */
    fun sameAs(other: KeyFile): Boolean = body.contentEquals(other.body) && mac.contentEquals(other.mac)

    /**
     * Opens the root key with a passphrase key or a recovery key.
     *
     * @throws WrongSecretException when [secret] does not open the lock.
     */
    fun openRoot(secret: WrappingSecret): RootKey = KeyWrap.openRoot(secret, keyId, rootLock(secret))

    /**
     * The image key [id] of this file, opened with [root]; null when the file has no such generation. The caller has
     * checked the file with [verify] and closes the key.
     *
     * @throws CorruptedDataException when the lock does not open with [root].
     */
    fun openImageKey(root: RootKey, id: KeyId): ImageKey? =
        imageKeyLocks.firstOrNull { it.id == id }?.let { ImageKey.unlock(root, keyId, it.id, it.lock) }

    /**
     * This file with another [status], signed again with [root]. Turning a turned-off file on again also starts a new
     * image key generation: the device that turned it off may still be moving the old generations' pictures out and
     * deleting their folders, so pictures from now on must not go there.
     */
    fun withStatus(status: KeyFileStatus, root: RootKey): KeyFile {
        if (status != KeyFileStatus.ACTIVE || this.status != KeyFileStatus.DISABLED) return copy(root, status = status)
        require(verify(root)) { "root key of another key file" }
        return ImageKey.generate(imageKeyIds).use {
            copy(root, status = status, imageKeys = imageKeyLocks + it.lockFor(root))
        }
    }

    /**
     * This file with one more image key generation, which new pictures use from now on, signed again with [root]. For
     * a file made before pictures were encrypted, which has none.
     */
    fun withNewImageKey(root: RootKey): KeyFile {
        require(verify(root)) { "root key of another key file" }
        return ImageKey.generate(imageKeyIds).use { copy(root, imageKeys = imageKeyLocks + it.lockFor(root)) }
    }

    private fun ImageKey.lockFor(root: RootKey) = ImageKeyLock(id, lock(root, keyId))

    /**
     * This file, active and signed again with [root], to be written over [other] in its directory. [other] may be
     * another root key's (a turned-off folder this key takes over), so the revision goes on from the higher of the two.
     */
    fun replacing(other: KeyFile, root: RootKey): KeyFile {
        require(verify(root)) { "root key of another key file" }
        return signed(root, nextRevision(maxOf(revision, other.revision)), keyId, KeyFileStatus.ACTIVE, kdf,
            passphraseRootLock, recoveryRootLock, walletPublic, passphraseWalletLock, recoveryWalletLock, imageKeyLocks)
    }

    /**
     * This file with new passphrase locks under [kdf] (a fresh salt), signed again with [root]. [root] and [wallet]
     * must be the ones this file locks: others would make a signed file whose locks open the wrong keys.
     */
    fun withPassphrase(key: PassphraseKey, kdf: KdfParams, root: RootKey, wallet: WalletKeyPair): KeyFile {
        requireOwnKeys(root, wallet)
        return copy(root, kdf = kdf, passphraseRoot = KeyWrap.sealRoot(key, keyId, root),
            passphraseWallet = wallet.lock(key, keyId))
    }

    /** This file with new recovery key locks, signed again with [root]; the same rule as [withPassphrase]. */
    fun withRecoveryKey(recovery: RecoveryKey, root: RootKey, wallet: WalletKeyPair): KeyFile {
        requireOwnKeys(root, wallet)
        return copy(root, recoveryRoot = KeyWrap.sealRoot(recovery, keyId, root),
            recoveryWallet = wallet.lock(recovery, keyId))
    }

    private fun requireOwnKeys(root: RootKey, wallet: WalletKeyPair) {
        require(verify(root)) { "root key of another key file" }
        require(wallet.publicKey.contentEquals(walletPublic)) { "card key pair of another key file" }
    }

    internal fun walletLock(secret: WrappingSecret): ByteArray =
        (if (secret is RecoveryKey) recoveryWalletLock else passphraseWalletLock).copyOf()

    private fun rootLock(secret: WrappingSecret) = if (secret is RecoveryKey) recoveryRootLock else passphraseRootLock

    /** Every change is a new revision. */
    private fun copy(
        root: RootKey,
        status: KeyFileStatus = this.status,
        kdf: KdfParams = this.kdf,
        passphraseRoot: ByteArray = passphraseRootLock,
        recoveryRoot: ByteArray = recoveryRootLock,
        passphraseWallet: ByteArray = passphraseWalletLock,
        recoveryWallet: ByteArray = recoveryWalletLock,
        imageKeys: List<ImageKeyLock> = imageKeyLocks,
    ) = signed(root, nextRevision(revision), keyId, status, kdf, passphraseRoot, recoveryRoot, walletPublic,
        passphraseWallet, recoveryWallet, imageKeys)

    private fun json(mac: String) = FileJson(
        VERSION, revision, keyId.hex, status.text, KdfJson.of(kdf), encodeBase64(passphraseRootLock),
        encodeBase64(recoveryRootLock), encodeBase64(walletPublic), encodeBase64(passphraseWalletLock),
        encodeBase64(recoveryWalletLock),
        imageKeyLocks.takeIf { it.isNotEmpty() }?.map { ImageKeyJson(it.id.hex, encodeBase64(it.lock)) }, mac)

    private fun canonicalBody(): ByteArray {
        val full = json("")
        val body = BodyJson(
            full.formatVersion, full.revision, full.keyId, full.status, full.kdf, full.passphraseRoot, full.recoveryRoot,
            full.walletPublicKey, full.passphraseWallet, full.recoveryWallet, full.imageKeys)
        return formatJson.encodeToString(BodyJson.serializer(), body).toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val VERSION = 1
        const val MAX_SIZE = 64 * 1024
        const val FILE_NAME = "valnook-key.json"
        private const val MAC_SIZE = 32

        /** The revision of a directory's first key file. */
        const val FIRST_REVISION = 1L

        /** The most image key generations a file holds; far more than key replacements and re-enablings will make. */
        const val MAX_IMAGE_KEYS = 256

        /**
         * A new key file for [root]: locks it and the wallet private key with [passphrase] (derived with [kdf]) and
         * [recovery], and signs the result. [after] is the file it replaces in its directory, if any (another root
         * key's, when the key is replaced or encryption is turned on again with a new key): the new file continues its
         * revisions.
         *
         * The file gets a new image key generation for new pictures. [imageKeys] are the older generations to keep,
         * oldest first, already opened: when the root key is replaced, those of the file it replaces, so pictures
         * uploaded before stay readable; they are locked again by [root]. The caller closes them.
         */
        fun create(
            root: RootKey,
            keyId: KeyId,
            kdf: KdfParams,
            passphrase: PassphraseKey,
            recovery: RecoveryKey,
            wallet: WalletKeyPair,
            status: KeyFileStatus = KeyFileStatus.ACTIVE,
            after: KeyFile? = null,
            imageKeys: List<ImageKey> = emptyList(),
        ): KeyFile {
            val locks = imageKeys.map { ImageKeyLock(it.id, it.lock(root, keyId)) }
            return ImageKey.generate(imageKeys.map { it.id }).use { new ->
                signed(
                    root, after?.let { nextRevision(it.revision) } ?: FIRST_REVISION, keyId, status, kdf,
                    KeyWrap.sealRoot(passphrase, keyId, root), KeyWrap.sealRoot(recovery, keyId, root),
                    wallet.publicKey, wallet.lock(passphrase, keyId), wallet.lock(recovery, keyId),
                    locks + ImageKeyLock(new.id, new.lock(root, keyId)))
            }
        }

        /**
         * Parses an uploaded key file without checking its signature.
         *
         * @throws IncompatibleFormatException for a file larger than [MAX_SIZE], another format version, unknown or
         *   missing fields, a value of the wrong length or Argon2 parameters out of range. Callers treat an unreadable
         *   key file like a changed one: they pause and never act on it.
         */
        fun parse(bytes: ByteArray): KeyFile {
            if (bytes.size > MAX_SIZE) throw IncompatibleFormatException("Key file too large")
            return readFormat("Key file") {
                val json = formatJson.decodeFromString(FileJson.serializer(), bytes.toString(Charsets.UTF_8))
                if (json.formatVersion != VERSION) {
                    throw IncompatibleFormatException("Unknown key file version ${json.formatVersion}")
                }
                val status = KeyFileStatus.entries.firstOrNull { it.text == json.status }
                    ?: throw IncompatibleFormatException("Unknown key file status")
                if (json.revision !in FIRST_REVISION..MAX_REVISION) {
                    throw IncompatibleFormatException("Key file revision out of range")
                }
                val lockSize = KeyWrap.ROOT_LOCK_SIZE
                val imageKeys = json.imageKeys?.let { list ->
                    if (list.isEmpty() || list.size > MAX_IMAGE_KEYS) {
                        throw IncompatibleFormatException("Key file image key count out of range")
                    }
                    list.map {
                        ImageKeyLock(KeyId.parse(it.id), decodeBase64(it.lock, "Image key lock", ImageKey.LOCK_SIZE))
                    }.also { locks ->
                            if (locks.distinctBy { it.id }.size != locks.size) {
                                throw IncompatibleFormatException("Key file repeats an image key")
                            }
                        }
                } ?: emptyList()
                KeyFile(
                    json.revision,
                    KeyId.parse(json.keyId),
                    status,
                    json.kdf.toParams(),
                    decodeBase64(json.passphraseRoot, "Passphrase lock", lockSize),
                    decodeBase64(json.recoveryRoot, "Recovery key lock", lockSize),
                    decodeBase64(json.walletPublicKey, "Wallet public key", WalletKeyPair.KEY_SIZE),
                    decodeBase64(json.passphraseWallet, "Passphrase wallet lock", KeyWrap.WALLET_LOCK_SIZE),
                    decodeBase64(json.recoveryWallet, "Recovery key wallet lock", KeyWrap.WALLET_LOCK_SIZE),
                    imageKeys,
                    decodeBase64(json.mac, "Key file signature", MAC_SIZE),
                )
            }
        }

        /** Below 2^53, so every JSON reader keeps the number exact. */
        private const val MAX_REVISION = (1L shl 53) - 1

        private fun nextRevision(revision: Long): Long {
            if (revision >= MAX_REVISION) throw IncompatibleFormatException("Key file revision out of range")
            return revision + 1
        }

        private fun signed(
            root: RootKey,
            revision: Long,
            keyId: KeyId,
            status: KeyFileStatus,
            kdf: KdfParams,
            passphraseRoot: ByteArray,
            recoveryRoot: ByteArray,
            walletPublic: ByteArray,
            passphraseWallet: ByteArray,
            recoveryWallet: ByteArray,
            imageKeys: List<ImageKeyLock>,
        ): KeyFile {
            if (imageKeys.size > MAX_IMAGE_KEYS) throw IncompatibleFormatException("Too many image keys")
            val unsigned = KeyFile(
                revision, keyId, status, kdf, passphraseRoot, recoveryRoot, walletPublic, passphraseWallet,
                recoveryWallet, imageKeys, ByteArray(MAC_SIZE))
            return KeyFile(
                revision, keyId, status, kdf, passphraseRoot, recoveryRoot, walletPublic, passphraseWallet, recoveryWallet,
                imageKeys, sign(root, unsigned.body))
        }

        private fun sign(root: RootKey, body: ByteArray): ByteArray {
            val key = root.derive(Labels.KEYFILE_MAC)
            try {
                return Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(key, "HmacSHA256"))
                    doFinal(body)
                }
            } finally {
                key.fill(0)
            }
        }
    }
}

/** The signed fields, in signing order. Must list the same fields in the same order as [FileJson] minus mac. */
@Serializable
private class BodyJson(
    val formatVersion: Int,
    val revision: Long,
    val keyId: String,
    val status: String,
    val kdf: KdfJson,
    val passphraseRoot: String,
    val recoveryRoot: String,
    val walletPublicKey: String,
    val passphraseWallet: String,
    val recoveryWallet: String,
    val imageKeys: List<ImageKeyJson>? = null,
)

@Serializable
private class FileJson(
    val formatVersion: Int,
    val revision: Long,
    val keyId: String,
    val status: String,
    val kdf: KdfJson,
    val passphraseRoot: String,
    val recoveryRoot: String,
    val walletPublicKey: String,
    val passphraseWallet: String,
    val recoveryWallet: String,
    val imageKeys: List<ImageKeyJson>? = null,
    val mac: String,
)

/** One image key generation as stored: its id and its lock. */
@Serializable
private class ImageKeyJson(val id: String, val lock: String)

/** One image key generation of a key file: its id and the key locked by the file's root key. */
internal class ImageKeyLock(val id: KeyId, val lock: ByteArray)
