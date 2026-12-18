package dev.valnook.domain.model

/**
 * A tag the user made to group bills across categories, such as a trip, a renovation or a person. A bill can have
 * several, or none; expenses, income and transfers all can. Refunds and reimbursements have none of their own: they
 * always read their bill's. Tags never change an amount, a balance or whether a bill counts.
 *
 * [colorKey] is one of [BillColors.keys]. A [hidden] tag is no longer offered when recording a bill, but the bills that
 * have it keep it and can still be filtered and counted by it.
 */
data class BillTag(
    val id: Long,
    val name: String,
    val colorKey: String,
    val sortOrder: Long,
    val hidden: Boolean,
    val revision: Long,
)

object BillTagRules {
    /** Characters, counted as code points, so one emoji or CJK character is one. */
    const val MAX_NAME_LENGTH = 20
    const val MAX_PER_BILL = 10
    const val MAX_TAGS = 200

    /** The marks that set a tag apart in a note, the list separators, and line breaks: none can be in a name. */
    private val FORBIDDEN = setOf('#', '\uFF03', ',', '\uFF0C', '\u3001', '\n', '\r')

    /**
     * [value] as a tag name: spaces around it and a leading "#" (half or full width) dropped. Throws
     * [ErrorCode.NAME] when it is empty, longer than [MAX_NAME_LENGTH] or holds a forbidden character.
     */
    fun name(value: String): String {
        val trimmed = value.trim().trimStart('#', '\uFF03').trim()
        val length = trimmed.count { !it.isLowSurrogate() }
        if (length !in 1..MAX_NAME_LENGTH || trimmed.any { it in FORBIDDEN }) throw DomainException(ErrorCode.NAME)
        return trimmed
    }

    /** Whether [value] would pass [name]. */
    fun validName(value: String): Boolean = runCatching { name(value) }.isSuccess

    /** The colour a new tag gets after [existing]: the colours in turn, so tags made one after another differ. */
    fun nextColor(existing: Int): String = BillColors.keys[existing.mod(BillColors.keys.size)]
}
