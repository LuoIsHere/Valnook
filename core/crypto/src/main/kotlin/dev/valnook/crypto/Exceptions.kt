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
