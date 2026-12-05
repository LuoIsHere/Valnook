package dev.valnook.crypto

/**
 * Input this version cannot read: an unknown format version, a field out of its allowed range (for example Argon2
 * parameters that would exhaust memory), or a value with the wrong length. Callers treat it as "made by a newer or
 * different app", never as a wrong secret.
 */
class IncompatibleFormatException(message: String) : Exception(message)

/**
 * A lock did not open: the passphrase or recovery key is wrong, or the lock was changed after it was made. The two
 * cannot be told apart by design, so the user is told the secret is wrong.
 */
class WrongSecretException : Exception("The passphrase or recovery key is wrong")

/**
 * The passphrase could not be derived because the app ran out of memory for Argon2id. Nothing is wrong with the
 * passphrase or the file; the same unlock may work with more free memory.
 */
class KdfMemoryException : Exception("Not enough memory to derive the passphrase key")

/**
 * Encrypted data failed its integrity check with the right key: a byte was changed, the end is missing, or the header
 * was edited. Also what a wrong root key looks like, so callers pick the key by key id before decrypting. An
 * [java.io.IOException] so it passes through stream code; errors of the underlying stream are thrown as they are.
 */
class CorruptedDataException(cause: Throwable? = null) :
    java.io.IOException("The encrypted data was changed or is incomplete", cause)
