package dev.valnook.data.transaction

import java.text.Normalizer
import java.util.Locale

/**
 * The key two names are compared by: NFKC (so full and half width match), lower case, runs of spaces as one. Stored
 * in the unique normalized_name columns, so changing it would let names that clash today slip past each other.
 */
internal fun labelKey(label: String): String =
    Normalizer.normalize(label, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
