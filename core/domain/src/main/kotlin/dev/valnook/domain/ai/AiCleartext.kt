package dev.valnook.domain.ai

/**
 * Where a plain `http://` AI address may point: this device or the user's own network, where a local model rarely has
 * https. Anything else must use https, since the request carries the API key and the user's bills unencrypted.
 *
 * Allowed: loopback (127.0.0.0/8, ::1), private IPv4 (10/8, 172.16/12, 192.168/16, which includes the emulator's host
 * 10.0.2.2), link-local (169.254/16, fe80::/10), IPv6 unique local (fc00::/7) and 100.64/10, the shared range overlay
 * networks such as Tailscale use (their traffic is encrypted by the overlay). An IPv4-mapped IPv6 address counts as its
 * IPv4 address.
 *
 * Pure Kotlin on purpose: no java.net, so the rule can be shared by every platform.
 */
object AiCleartext {
    private const val HEX = "0123456789abcdef"

    /**
     * Whether `http://` may go to [host], as written in a URL (IPv6 in brackets or not). False only for an address
     * literal outside the ranges above; a name cannot be judged until it is looked up, which [addressAllowed] does then.
     */
    fun hostAllowed(host: String): Boolean {
        val bare = host.removePrefix("[").removeSuffix("]")
        val bytes = parseIpv4(bare) ?: parseIpv6(bare) ?: return true
        return addressAllowed(bytes)
    }

    /** Whether a looked-up address (4 or 16 bytes, network order) is one `http://` may go to. */
    fun addressAllowed(address: ByteArray): Boolean = when (address.size) {
        4 -> ipv4Allowed(address.map { it.toInt() and 0xFF })
        16 -> ipv6Allowed(address.map { it.toInt() and 0xFF })
        else -> false
    }

    private fun ipv4Allowed(b: List<Int>): Boolean =
        b[0] == 127 || b[0] == 10 ||
            (b[0] == 172 && b[1] in 16..31) ||
            (b[0] == 192 && b[1] == 168) ||
            (b[0] == 169 && b[1] == 254) ||
            (b[0] == 100 && b[1] in 64..127)

    private fun ipv6Allowed(b: List<Int>): Boolean {
        val loopback = (0 until 15).all { b[it] == 0 } && b[15] == 1
        val mapped = (0 until 10).all { b[it] == 0 } && b[10] == 0xFF && b[11] == 0xFF
        return loopback ||
            (mapped && ipv4Allowed(b.subList(12, 16))) ||
            (b[0] and 0xFE) == 0xFC ||
            (b[0] == 0xFE && (b[1] and 0xC0) == 0x80)
    }

    /** Four dotted decimal parts, each 0-255 without a sign; anything else is not an IPv4 literal. */
    private fun parseIpv4(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        parts.forEachIndexed { index, part ->
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            val value = part.toInt()
            if (value > 255) return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    /** An IPv6 literal with at most one `::` and an optional dotted IPv4 tail; a zone (`%wlan0`) is ignored. */
    private fun parseIpv6(text: String): ByteArray? {
        val address = text.substringBefore('%')
        if (':' !in address) return null
        val halves = address.split("::")
        if (halves.size > 2) return null
        fun groups(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val pieces = part.split(':')
            val out = mutableListOf<Int>()
            pieces.forEachIndexed { index, piece ->
                if (index == pieces.lastIndex && '.' in piece) {
                    val v4 = parseIpv4(piece) ?: return null
                    out += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                    out += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                } else {
                    if (piece.isEmpty() || piece.length > 4 || piece.any { it.lowercaseChar() !in HEX }) return null
                    out += piece.toInt(16)
                }
            }
            return out
        }
        val head = groups(halves[0]) ?: return null
        val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
        val all = when {
            halves.size == 1 -> head.takeIf { it.size == 8 } ?: return null
            head.size + tail.size > 7 -> return null
            else -> head + List(8 - head.size - tail.size) { 0 } + tail
        }
        return ByteArray(16) { index -> (all[index / 2] shr (if (index % 2 == 0) 8 else 0)).toByte() }
    }
}
