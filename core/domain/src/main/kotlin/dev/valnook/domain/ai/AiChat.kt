package dev.valnook.domain.ai

import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillType
import kotlinx.coroutines.flow.Flow
import java.time.LocalDateTime

/** What the checks of a draft changed or filled in, shown on its card. */
enum class AiDraftFlag {
    /** The model's category was missing or not on the list: the default one is used. */
    CATEGORY,
    /** The model's account was missing or not on the list: filled from the category's last account or the default. */
    ACCOUNT,
    /** The time could not be read or was more than a year away: now is used. */
    TIME,
    /** No usable amount: the draft needs one before it can be saved. */
    AMOUNT,
    /** A screenshot or share showed no currency the model could read: the account's (or base) currency is used. */
    CURRENCY,
    /** The repeat rule could not be read: only this bill will be recorded. */
    REPEAT,
    /** The first date is more than one repeat period before now: ask the user to confirm it. */
    REPEAT_EARLY,
}

/** A repeat rule proposed on an AI bill draft, anchored at the draft's occurred_at date in the ledger zone. */
data class AiRepeatDraft(
    val unit: dev.valnook.domain.model.RepeatUnit,
    val every: Int = 1,
    val monthEnd: Boolean = false,
    val endEpochDay: Long? = null,
    val endCount: Int? = null,
    val name: String = "",
)

/**
 * A bill the model proposed, checked against the lists it was sent: every id in it exists. A transfer with no
 * [cashAccountId] comes from outside, one with no [toCashAccountId] goes outside. [amountMinor] is in
 * [currencyCode]; a transfer between currencies said by what arrived has [toAmountMinor] (in the receiving account's
 * currency) instead, and the app works out what left. Across currencies the user may give the rate: [rate] is 1
 * [currencyCode] (what left, for a transfer) in the account's currency (what arrived), or [accountAmountMinor] what
 * the account was actually charged or credited, in its own currency (for a transfer: what arrived, [toAmountMinor]).
 * Without either the app's own rate is used.
 */
data class AiBillDraft(
    val type: BillType,
    val amountMinor: Long?,
    val currencyCode: String,
    val discountMinor: Long = 0,
    val categoryId: Long? = null,
    val subCategoryId: Long? = null,
    val cashAccountId: Long? = null,
    val toCashAccountId: Long? = null,
    val occurredAt: LocalDateTime,
    val note: String = "",
    val counterparty: String = "",
    val reimbursable: Boolean = false,
    val flags: Set<AiDraftFlag> = emptySet(),
    val toAmountMinor: Long? = null,
    val rate: java.math.BigDecimal? = null,
    val accountAmountMinor: Long? = null,
    /** Tags from the list the request sent, at most [dev.valnook.domain.model.BillTagRules.MAX_PER_BILL]. */
    val tagIds: List<Long> = emptyList(),
    /** Candidate sub-accounts when the user named a group or ambiguous account and the model could not pick one. */
    val accountCandidates: List<Long> = emptyList(),
    /** Candidate receiving sub-accounts for an ambiguous transfer destination. */
    val toAccountCandidates: List<Long> = emptyList(),
    /** UTC epoch milliseconds captured when the draft was created or loaded; null for unsaved legacy instances. */
    val occurredAtMs: Long? = null,
    /** Optional repeat rule making this draft also create a recurring bill when confirmed. */
    val repeat: AiRepeatDraft? = null,
    /** Positive canonical decimal string stated by the user or receipt while account selection is pending. */
    val statedAccountAmount: String? = null,
    /** Uppercase ISO 4217 code for [statedAccountAmount] when known. */
    val statedAccountCurrency: String? = null,
    /** Positive canonical decimal exchange rate stated by the user while account selection is pending. */
    val statedRate: String? = null,
) {
    /** An amount was given, paid or (for a transfer between currencies) received. */
    val hasAmount: Boolean get() = amountMinor != null || toAmountMinor != null

    /** Whether at least one side has multiple candidate accounts waiting for the user to pick. */
    val needsAccountPick: Boolean
        get() = (cashAccountId == null && accountCandidates.size >= 2) ||
            (type == BillType.TRANSFER && toCashAccountId == null && toAccountCandidates.size >= 2)
}

enum class AiDraftState {
    PENDING,
    CONFIRMED,
    DISCARDED,
    /** A later reply changed it: the new card carries the same label. */
    REPLACED,
}

/**
 * A draft card in a conversation. [label] is how the model names it ("d1"); [operationId] saves it, so a save whose
 * outcome was unknown, or one made from the bill form, can be matched up later. [images] go on the bill when
 * [keepImages] is on.
 */
data class AiDraftCard(
    val id: Long,
    val label: String,
    val draft: AiBillDraft,
    val state: AiDraftState,
    val billId: Long?,
    val operationId: String,
    val images: List<BillImage>,
    val keepImages: Boolean,
    /** Set when confirming this draft created a recurring bill (with or without an immediate bill). */
    val recurringId: Long? = null,
)

/**
 * How a summary query groups the bills it counts. [ACCOUNT] is by sub-account; [MAIN_ACCOUNT] by the account the
 * sub-accounts belong to, such as a card with one sub-account per currency.
 */
enum class AiQueryGroup { NONE, CATEGORY, SUB_CATEGORY, MONTH, MONTH_CATEGORY, DAY, ACCOUNT, MAIN_ACCOUNT, TAG }

/** A tag a query was limited to, with its name as it was then, so the query reads the same once it is renamed. */
data class AiQueryTag(val id: Long, val name: String)

enum class AiQuerySort { TIME_DESC, AMOUNT_DESC }

/** What a distribution query splits today's assets by, as the statistics page does; [ALL] gives all three. */
enum class AiDistributionBy { ALL, ACCOUNT, ASSET_TYPE, CURRENCY }

/**
 * A bill query the model asked for, checked: a summary ([summary]) or a list of bills, of the counted bills dated
 * [from] to [to] inclusive. [type] is required for a summary; a null one lists expenses and income both.
 * [categoryId] matches a category or one of its sub-categories; [accountIds] match bills of any of those sub-accounts
 * (every account when empty). [shortened]: the range asked for was longer than [AiRules.QUERY_MONTHS] and was cut to
 * its last months. With [distribution], it is instead a look at how today's assets are spread, and only that field
 * counts. With [cycles], it is a look at credit card billing cycles: only [accountIds] (one card, or every sent card
 * when empty) and [cycleMonth] count, or [cycleLast]. With [balances], it is a look at today's balances and credit
 * limits, or with [pastBalances] at the balances at the end of [from]: only [accountIds] (every sent account when
 * empty) and [actualBalanceMinor] count. With [balanceChanges], it is a look at how balances changed from [from] to
 * [to], by [group] (NONE or MONTH). With [cashPlanDays], it is a look at whether cash covers what falls due in that
 * many days: only the planned spending fields count.
 */
data class AiQueryCall(
    val summary: Boolean,
    val type: BillType?,
    val from: java.time.LocalDate,
    val to: java.time.LocalDate,
    val group: AiQueryGroup = AiQueryGroup.NONE,
    val categoryId: Long? = null,
    val accountIds: List<Long> = emptyList(),
    val keyword: String = "",
    val sort: AiQuerySort = AiQuerySort.TIME_DESC,
    val limit: Int = AiRules.QUERY_BILL_ROWS,
    val shortened: Boolean = false,
    /** Set for a query of how today's assets are spread (shares only); its range is then today. */
    val distribution: AiDistributionBy? = null,
    /** Set for a query of credit card billing cycles; its range is then today, the day the current cycle is found from. */
    val cycles: Boolean = false,
    /** The statement month of the one cycle asked for; null gives each card's current and previous cycles. */
    val cycleMonth: java.time.YearMonth? = null,
    /** Set for a query of balances, amounts owed and credit limits now; only with sending balances on. */
    val balances: Boolean = false,
    /**
     * What the user's bank shows for the one account in [accountIds], in its minor units, to compare with: a balance,
     * or for a credit card what is owed (below zero for a credit balance).
     */
    val actualBalanceMinor: Long? = null,
    /** Set for a cash plan: how many days ahead it looks for what falls due. Only with sending balances on. */
    val cashPlanDays: Int? = null,
    /** A planned purchase the cash plan takes off, in the minor units of [plannedCurrency]. */
    val plannedMinor: Long? = null,
    val plannedCurrency: String? = null,
    /** With [balances]: the balances at the end of [from], a day before today, without credit limits. */
    val pastBalances: Boolean = false,
    /** Set for a query of how balances changed over [from] to [to]; only with sending balances on. */
    val balanceChanges: Boolean = false,
    /** With [cycles]: this many of the one card's last statements instead, with what each left owing. */
    val cycleLast: Int? = null,
    /** Bills with any of these tags (every bill when empty); a refund goes with its bill's tags. */
    val tags: List<AiQueryTag> = emptyList(),
    /** Set for a query of recurring bills (templates, or upcoming occurrences when [recurringDays] is set). */
    val recurring: Boolean = false,
    /** Optional lookahead in days (1..90) for [recurring]. */
    val recurringDays: Int? = null,
    /** Whether [recurring] includes paused and ended items. */
    val recurringIncludeStopped: Boolean = false,
) {
    /**
     * Whether running it sends balances, amounts owed or limits, so the conversation is marked for them;
     * [balancesOn] as [AiFeatures.balances] when it ran, under which a cycle query without [cycleMonth] also gives
     * what the last statements left to pay.
     */
    fun touchesBalances(balancesOn: Boolean): Boolean =
        balances || balanceChanges || cashPlanDays != null || cycleLast != null || (cycles && cycleMonth == null && balancesOn)
}

/**
 * One query of an answer, in [step] (from 1): [call] as run, or null when its arguments could not be used; [rows]
 * what came back; [error] when nothing was run and the model was told why.
 */
data class AiQueryRecord(val step: Int, val call: AiQueryCall?, val rows: Int, val error: Boolean)

/** Tokens of one round: everything from a message sent to the reply shown. Null parts the service did not report. */
data class AiTurnUsage(val input: Long?, val output: Long?, val total: Long?, val cached: Long?, val calls: Int) {
    val known: Boolean get() = total != null || input != null || output != null
}

enum class AiMessageKind { USER, ASSISTANT, ERROR }

/** A picture on a message the user sent: a small copy kept with the conversation. */
data class AiThumbnail(val bytes: ByteArray) {
    override fun equals(other: Any?) = other is AiThumbnail && other.bytes.contentEquals(bytes)
    override fun hashCode() = bytes.contentHashCode()
}

/**
 * One message of a conversation. An assistant message may hold drafts, and [confirmedBills] names bills a reply tried
 * to change after they were saved. An error message has a [problem], or none when the user cancelled.
 */
data class AiChatMessage(
    val id: Long,
    val kind: AiMessageKind,
    val text: String,
    val pictures: List<AiThumbnail> = emptyList(),
    val reasoning: String? = null,
    val thinkingMs: Long? = null,
    val usage: AiTurnUsage? = null,
    val problem: AiProblem? = null,
    /** The model answered without making drafts. */
    val noDrafts: Boolean = false,
    val drafts: List<AiDraftCard> = emptyList(),
    val confirmedBills: List<Long> = emptyList(),
    val createdAtMs: Long,
    /** A user message shared from another app. */
    val shared: Boolean = false,
    /** A user message's pictures in the picture library (they may have been let go since). */
    val images: List<BillImage> = emptyList(),
    /** The bill queries an answer ran, in order. */
    val queries: List<AiQueryRecord> = emptyList(),
)

/** A query running for an answer in [conversationId]; [call] is null while its arguments are read. */
data class AiQueryProgress(val conversationId: Long, val call: AiQueryCall?)

/**
 * Why a conversation can be read but not continued: its earlier replies may hold balances, which continuing would
 * send again. Its drafts can still be confirmed, edited or discarded.
 */
enum class AiReadOnly {
    /** It looked up balances, and sending them is off now; turning it on again for the same address lifts this. */
    BALANCES_OFF,
    /** It looked up balances through another base URL: continuing would send them to another provider. */
    OTHER_ADDRESS;

    companion object {
        /**
         * For a conversation that looked up balances through [address] (null: never), with [balances] as
         * [AiFeatures.balances] and the saved [baseUrl]; null when it can go on.
         */
        fun of(address: String?, balances: Boolean, baseUrl: String): AiReadOnly? = when {
            address == null -> null
            address != baseUrl -> OTHER_ADDRESS
            !balances -> BALANCES_OFF
            else -> null
        }
    }
}

/**
 * A conversation in the history; [pending] is how many of its drafts wait to be confirmed, [readOnly] why it cannot
 * be continued, if so.
 */
data class AiConversation(val id: Long, val title: String, val createdAtMs: Long, val lastAtMs: Long, val tokens: Long,
    val pending: Int = 0, val readOnly: AiReadOnly? = null)

/** This month's requests and tokens, chat and shares together. */
data class AiUsageSummary(val requests: Int = 0, val tokens: Long = 0, val input: Long = 0, val output: Long = 0)

/** Bookkeeping by conversation and by sharing. Real data only; nothing here saves a bill. */
interface AiAssistant {
    fun observeConversations(): Flow<List<AiConversation>>
    fun observeMessages(conversationId: Long): Flow<List<AiChatMessage>>
    /** Whether any conversation has drafts waiting. */
    fun observePendingDrafts(): Flow<Boolean>
    fun observeUsage(): Flow<AiUsageSummary>
    /** The bill query an answer is running now, if any. */
    fun observeQuerying(): Flow<AiQueryProgress?> = kotlinx.coroutines.flow.flowOf(null)
    /**
     * The latest conversation when its last message is recent enough to go on with and it is not read-only; null
     * starts a new one.
     */
    suspend fun conversationToContinue(): Long?
    /**
     * Sends [text] and [pictures] (pictures already in the bill picture library) in [conversationId], or in a new
     * conversation when null, and stores the reply or the error. Returns the conversation's id. [onStored] gets the
     * conversation's and the message's ids as soon as the message itself is stored, before anything else is done for
     * the request, so the page shows it at once. [thinking] turns deep thinking on or off for this message where it is
     * available; null follows the setting. Without [allowQueries] the model gets no bill queries for this message,
     * whatever the setting: neither the tools nor their rules, and a query it asks for anyway is not run. Throws
     * [IllegalStateException] for a read-only conversation, before anything is stored.
     */
    suspend fun send(conversationId: Long?, text: String, pictures: List<BillImage>, thinking: Boolean? = null,
        allowQueries: Boolean = true, onStored: (conversationId: Long, messageId: Long) -> Unit = { _, _ -> }): Long
    /**
     * Sends the last message of [conversationId] again after an error; [thinking] and [allowQueries] as for [send].
     * Throws [IllegalStateException] for a read-only conversation.
     */
    suspend fun retry(conversationId: Long, thinking: Boolean? = null, allowQueries: Boolean = true)
    /**
     * Sends what another app shared as the user's message in [conversationId] (a new one when null), as if sent in
     * the chat: it is read with the draft tool required, thinking off and its currency read off it. [onStored] and a
     * read-only conversation as for [send].
     */
    suspend fun sendShared(conversationId: Long?, text: String, pictures: List<BillImage>,
        onStored: (conversationId: Long, messageId: Long) -> Unit = { _, _ -> }): Long
    suspend fun confirmed(cardId: Long, billId: Long?, recurringId: Long? = null)
    suspend fun discard(cardId: Long)
    /** The saved bill was deleted again: the card waits once more. */
    suspend fun undone(cardId: Long)
    suspend fun setKeepImages(cardId: Long, keep: Boolean)
    /** A waiting card's tags are now [tagIds]; a card that is not waiting stays as it is. */
    suspend fun setDraftTags(cardId: Long, tagIds: List<Long>)
    /** Clears the repeat rule on a waiting draft card so it records only this bill. */
    suspend fun clearDraftRepeat(cardId: Long) {}
    /** Sets a waiting card's chosen accounts; a card that is not waiting stays as it is. */
    suspend fun setDraftAccounts(cardId: Long, cashAccountId: Long?, toCashAccountId: Long?) {}
    /**
     * A saved card's bill as it is now, edited since perhaps: the card shows [draft] and, unless null, [images].
     * Cards that are not saved stay as they are.
     */
    suspend fun matchBill(cardId: Long, draft: AiBillDraft, images: List<BillImage>?)
    suspend fun deleteConversation(id: Long)
    suspend fun clearConversations()
    /** Removes conversations past keeping; also run when the app starts. */
    suspend fun expire()
}
