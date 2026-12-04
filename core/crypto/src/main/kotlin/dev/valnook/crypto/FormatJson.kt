package dev.valnook.crypto

import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The JSON reader for every format in this module. Strict on purpose: an unknown field, a missing field or a wrong type
 * fails, so a file from a newer format is never half understood. kotlinx still reads a quoted number as a number;
 * that changes no meaning, and every format here authenticates its bytes or signs its values anyway.
 */
internal val formatJson = Json

/** Runs [block], turning a JSON or field-value failure into [IncompatibleFormatException]. */
internal inline fun <T> readFormat(what: String, block: () -> T): T =
    try {
        block()
    } catch (e: IllegalArgumentException) { // includes kotlinx SerializationException
        throw IncompatibleFormatException("$what is not readable: ${e.message}")
    }

internal fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/** Standard Base64 with padding; [size] when given is the exact decoded length the field must have. */
internal fun decodeBase64(text: String, what: String, size: Int? = null): ByteArray {
    val bytes = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw IncompatibleFormatException("$what is not Base64")
    }
    if (size != null && bytes.size != size) throw IncompatibleFormatException("$what must be $size bytes")
    return bytes
}

/** [KdfParams] as stored in archive headers and the key file. Only [KdfParams.ALGORITHM] is readable. */
@Serializable
internal class KdfJson(
    val algorithm: String,
    val memoryKib: Int,
    val iterations: Int,
    val parallelism: Int,
    val salt: String,
) {
    fun toParams(): KdfParams {
        if (algorithm != KdfParams.ALGORITHM) throw IncompatibleFormatException("Unknown key derivation $algorithm")
        return KdfParams(memoryKib, iterations, parallelism, decodeBase64(salt, "Argon2 salt", KdfParams.SALT_SIZE))
    }

    companion object {
        fun of(params: KdfParams) = KdfJson(
            KdfParams.ALGORITHM, params.memoryKib, params.iterations, params.parallelism, encodeBase64(params.salt))
    }
}
