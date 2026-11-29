package dev.valnook.crypto

/**
 * HKDF-SHA256 info labels, one per purpose. Each label also names its purpose in the associated data of the locks made
 * with the derived key (see [KeyWrap]), so a key or a lock made for one purpose is useless for any other.
 *
 * These strings are part of the backup format: changing one makes every existing backup and key file unreadable.
 * A new purpose gets a new label; an existing label is never edited or reused.
 */
object Labels {
    /** From the root key: the key that encrypts backup archives. */
    const val ARCHIVE = "valnook/v1/archive"

    /** From the root key: the HMAC-SHA256 key that signs the key file. */
    const val KEYFILE_MAC = "valnook/v1/keyfile-mac"

    /** From the passphrase key (the Argon2id output): the key that locks the root key. */
    const val PASSPHRASE_ROOT = "valnook/v1/passphrase/root"

    /** From the passphrase key: the key that locks the wallet private key. */
    const val PASSPHRASE_WALLET = "valnook/v1/passphrase/wallet"

    /** From the recovery key: the key that locks the root key. */
    const val RECOVERY_ROOT = "valnook/v1/recovery/root"

    /** From the recovery key: the key that locks the wallet private key. */
    const val RECOVERY_WALLET = "valnook/v1/recovery/wallet"
}
