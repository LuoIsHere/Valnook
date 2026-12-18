package dev.valnook.domain.update

/**
 * A release's version name, such as 0.0.21: three numbers compared one by one, so 0.0.10 comes after 0.0.9. The
 * release tags on GitHub put a "v" before it.
 */
data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        /** Reads 0.0.21 or v0.0.21; null for anything else, such as a missing part, a suffix or a number too long. */
        fun parse(text: String): ReleaseVersion? {
            val parts = text.removePrefix("v").split('.')
            if (parts.size != 3) return null
            val numbers = parts.map { part ->
                if (part.isEmpty() || part.length > MAX_DIGITS || part.any { it !in '0'..'9' }) return null
                part.toInt()
            }
            return ReleaseVersion(numbers[0], numbers[1], numbers[2])
        }

        private const val MAX_DIGITS = 9
    }
}
