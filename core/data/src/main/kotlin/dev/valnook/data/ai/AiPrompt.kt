package dev.valnook.data.ai

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.ai.AiSettings
import dev.valnook.domain.model.AccountGroup
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillTag
import kotlinx.serialization.json.*
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * What every request starts with, in a fixed order so services that cache a repeated beginning can: tools, the fixed
 * rules, the user's rules, categories and accounts, then the time, which changes on every request, last.
 */
/** A note the user filed under [categoryId] (a subcategory when it had one), and the tags of that bill. */
data class AiHabit(val note: String, val categoryId: Long, val tagIds: List<Long> = emptyList())

/**
 * What a request says about tags. [sent]: the tags drafts may take, listed in the prompt and offered as tag_ids;
 * empty when drafts take none. [queries]: the query tools may name tags and group by them. [cannotSet]: the user has
 * tags but drafts may not take them, which the rules then say. All off adds nothing to a request.
 */
data class AiTagOffer(val sent: List<BillTag> = emptyList(), val queries: Boolean = false, val cannotSet: Boolean = false) {
    val drafts: Boolean get() = sent.isNotEmpty()
}

object AiPrompt {
    /** Raised whenever the fixed rules change. */
    const val RULES_VERSION = 18

    /** The most accounts a request lists; past it the frequent and the most recently used are kept. */
    const val ACCOUNT_LIMIT = 100

    /** The most tags a request lists; past it the most recently used are kept. */
    const val TAG_LIMIT = 100

    /** The bill draft tool, with tag_ids when drafts may take the listed tags ([tags]). */
    fun billTool(tags: Boolean): JsonObject = if (tags) taggedBillTool else billTool

    /**
     * What [settings] let a request say about [tags] (every tag, hidden ones too): drafts may take tags when
     * [AiSettings.autoTag] is on and the request offers [bills]; queries may name them when it offers [queries].
     * [lastUse]: when each tag was last put on a bill, to choose among more than [TAG_LIMIT].
     */
    fun tagOffer(settings: AiSettings, tags: List<BillTag>, lastUse: Map<Long, Long>, bills: Boolean,
        queries: Boolean): AiTagOffer = AiTagOffer(
        sent = if (bills && settings.autoTag) sentTags(tags, lastUse) else emptyList(),
        queries = queries && tags.isNotEmpty(),
        cannotSet = bills && !settings.autoTag && tags.isNotEmpty())

    /** The tags drafts may take: those not hidden, at most [TAG_LIMIT], keeping the most recently used; by id. */
    fun sentTags(tags: List<BillTag>, lastUse: Map<Long, Long>): List<BillTag> {
        val shown = tags.filter { !it.hidden }
        val kept = if (shown.size <= TAG_LIMIT) shown else shown.sortedWith(compareByDescending<BillTag> {
            lastUse[it.id] ?: Long.MIN_VALUE }.thenBy { it.sortOrder }.thenBy { it.id }).take(TAG_LIMIT)
        return kept.sortedBy { it.id }
    }

    /** The bill draft tool: the only one in bill requests. Names and descriptions are short English to save tokens. */
    val billTool: JsonObject = billToolOf(tags = false)
    private val taggedBillTool: JsonObject = billToolOf(tags = true)

    private fun billToolOf(tags: Boolean): JsonObject = tool(BILL_TOOL,
        "Create bill drafts for the user to confirm in the app. Pass draft_id to replace an unconfirmed draft.",
        obj(
            "message" to prop("string", "Reply or question shown to the user"),
            "bills" to JsonObject(mapOf("type" to JsonPrimitive("array"), "items" to JsonObject(mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to obj(
                    "draft_id" to prop("string", "Id of an unconfirmed draft to replace"),
                    "type" to JsonObject(mapOf("type" to JsonPrimitive("string"),
                        "enum" to JsonArray(listOf("EXPENSE", "INCOME", "TRANSFER").map(::JsonPrimitive)))),
                    "amount" to prop("string", "Decimal price before any discount, e.g. \"35.50\"; what was paid when no discount is known"),
                    "currency" to prop("string", "ISO 4217 code"),
                    "discount" to prop("string", "Decimal total taken off the price; the app takes it from amount to get what was paid"),
                    "rate" to prop("string", "Only a rate the user gave: 1 currency = rate account currency (transfer: to account's)"),
                    "account_amount" to prop(
                        "string",
                        "Only if the user or receipt states it: actual amount charged or credited in the " +
                            "account's own currency (transfer: what arrived); pass even when using account_candidates",
                    ),
                    "account_currency" to prop(
                        "string",
                        "ISO 4217 code of account_amount when the user or receipt states the actual currency " +
                            "charged or credited to the account (transfer: currency received)",
                    ),
                    "category_id" to prop("integer", null),
                    "sub_category_id" to prop("integer", null),
                    "account_id" to prop("integer", null),
                    "account_candidates" to JsonObject(mapOf("type" to JsonPrimitive("array"),
                        "items" to prop("integer", null),
                        "description" to JsonPrimitive("Candidate account ids when a group or name fits several accounts " +
                            "and none can be chosen uniquely"))),
                    "to_account_id" to prop("integer", "Transfer destination"),
                    "to_account_candidates" to JsonObject(mapOf("type" to JsonPrimitive("array"),
                        "items" to prop("integer", null),
                        "description" to JsonPrimitive("Candidate transfer destination ids when several fit"))),
                    "occurred_at" to prop("string", "YYYY-MM-DDTHH:MM in the time zone above, or YYYY-MM-DD without a time"),
                    "note" to prop("string", null),
                    "counterparty" to prop("string", "Who pays back, or the other side of a transfer"),
                    "reimbursable" to prop("boolean", "Someone is to pay all of this expense back"),
                    "repeat" to JsonObject(mapOf(
                        "type" to JsonPrimitive("object"),
                        "description" to JsonPrimitive("Only for a bill the user says recurs on a schedule. occurred_at is then the first time."),
                        "properties" to obj(
                            "unit" to JsonObject(mapOf("type" to JsonPrimitive("string"),
                                "enum" to JsonArray(listOf("DAY", "WEEK", "MONTH", "YEAR").map(::JsonPrimitive)))),
                            "every" to prop("integer", "1-99, default 1; WEEK with 2 is every other week"),
                            "last_day_of_month" to prop("boolean", "MONTH or YEAR only; on the last day of the month"),
                            "until" to prop("string", "YYYY-MM-DD, the last date it may fall on"),
                            "count" to prop("integer", "1-999, how many times in all, this one included"),
                            "name" to prop("string", "Short name such as the service, up to 30 characters"),
                        ),
                        "required" to JsonArray(listOf(JsonPrimitive("unit"))),
                    )),
                    *(if (tags) arrayOf("tag_ids" to JsonObject(mapOf("type" to JsonPrimitive("array"),
                        "items" to prop("integer", null), "description" to JsonPrimitive("Ids from the Tags list"))))
                    else emptyArray()),
                ),
                "required" to JsonArray(listOf(JsonPrimitive("type"))),
            ))))),
        listOf("bills"))

    /**
     * The system message: everything before the conversation. [bills] and [queries] say which tools the request
     * offers: by default what a conversation offers as switched on; [balances], whether the balance tools come with
     * the query tools.
     */
    fun system(settings: AiSettings, categories: List<BillCategory>, accounts: List<AiAccountChoice>,
        now: LocalDateTime, baseCurrency: String?, english: Boolean, habits: List<AiHabit> = emptyList(),
        bills: Boolean = settings.billChat || !settings.query, queries: Boolean = settings.query,
        balances: Boolean = false, tags: AiTagOffer = AiTagOffer(), zone: ZoneId = ZoneOffset.UTC,
        recurring: Boolean = false): String = buildString {
        append(fixedRules(settings, english, bills, queries, balances && queries, tags, recurring))
        personal(settings)?.let { append("\n\n").append(it) }
        append("\n\n").append(categoryList(categories, english))
        append("\n\n").append(accountList(accounts))
        if (tags.drafts) append("\n\n").append(tagList(tags.sent))
        if (settings.sendHabits && habits.isNotEmpty()) append("\n\n").append(habitList(habits,
            if (tags.drafts) tags.sent.map { it.id }.toSet() else emptySet()))
        append("\n\n").append(time(now, baseCurrency, zone))
    }

    /**
     * Recent notes with the category they were filed under, newest first, as hints; with the tags of each among
     * [tagIds], the tags the request lists, when it lists any.
     */
    internal fun habitList(habits: List<AiHabit>, tagIds: Set<Long> = emptySet()): String {
        val shown = habits.take(AiRules.HABITS)
        val tagged = shown.associateWith { habit -> habit.tagIds.filter { it in tagIds } }
        val header = if (tagged.values.any { it.isNotEmpty() }) "Recent bills (note -> category id; tag ids), as hints:"
            else "Recent bills (note -> category id), as hints:"
        return header + "\n" + shown.joinToString("\n") { habit ->
            "${habit.note.replace('\n', ' ').take(HABIT_NOTE)} -> ${habit.categoryId}" +
                tagged.getValue(habit).takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "; tags ").orEmpty()
        }
    }

    /** The tags drafts may take, by id, for tag_ids. */
    internal fun tagList(tags: List<BillTag>): String =
        "Tags (id name), for tag_ids:\n" + tags.joinToString("\n") { "${it.id} ${it.name}" }

    /** What comes before shared content, so the model reads it as bills to find rather than words to answer. */
    const val SHARE_INTRO = "Shared from another app. Make drafts of the bills in it, each with the currency it shows; if there are none, send an empty bills list and say so in message."

    const val BILL_TOOL = "create_bill_drafts"
    private const val HABIT_NOTE = 40

    /** The request body of a bill request before the model and connection parameters. */
    fun billRequest(system: String, conversation: List<JsonObject>, thinking: Boolean, forceTool: Boolean = false): JsonObject =
        chatRequest(system, conversation, thinking, bills = true, queries = false, forceTool = forceTool)

    /**
     * A conversation's request body before the model and connection parameters, offering the bill tool ([bills]) and
     * the query tools ([queries]), with the balance tool too when [balances]. [forceTool] requires the bill tool;
     * [toolsOff] forbids every tool, once the queries of an answer are used up. [afterQuery]: the model is answering
     * from query results, which needs less room.
     */
    fun chatRequest(system: String, conversation: List<JsonObject>, thinking: Boolean, bills: Boolean, queries: Boolean,
        forceTool: Boolean = false, toolsOff: Boolean = false, afterQuery: Boolean = false,
        balances: Boolean = false, tags: AiTagOffer = AiTagOffer(), recurring: Boolean = false): JsonObject = JsonObject(buildMap {
        put("messages", JsonArray(listOf(message("system", system)) + conversation))
        val tools = buildList {
            if (bills) add(billTool(tags.drafts))
            if (queries) {
                add(AiQueryTools.summaryTool(tags.queries)); add(AiQueryTools.billsTool(tags.queries))
                add(if (balances) AiQueryTools.cyclesToolWithBalances else AiQueryTools.cyclesTool)
                add(AiQueryTools.distributionTool)
                if (recurring) add(AiRecurringTools.recurringTool)
                if (balances) { add(AiBalanceTools.balancesTool); add(AiBalanceTools.cashPlanTool); add(AiBalanceTools.changesTool) }
            }
        }
        if (tools.isNotEmpty()) put("tools", JsonArray(tools))
        put("max_tokens", JsonPrimitive(when {
            thinking -> AiRules.MAX_TOKENS_THINKING
            afterQuery -> AiRules.MAX_TOKENS_QUERY
            else -> AiRules.MAX_TOKENS
        }))
        // A share is always bookkeeping: the tool is required, unless a service refuses that.
        if (toolsOff) put("tool_choice", JsonPrimitive("none"))
        else if (forceTool) put("tool_choice", JsonObject(mapOf("type" to JsonPrimitive("function"),
            "function" to JsonObject(mapOf("name" to JsonPrimitive(BILL_TOOL))))))
    })

    fun message(role: String, content: String) = JsonObject(mapOf("role" to JsonPrimitive(role), "content" to JsonPrimitive(content)))

    internal fun fixedRules(settings: AiSettings, english: Boolean, bills: Boolean = true, queries: Boolean = false,
        balances: Boolean = false, tags: AiTagOffer = AiTagOffer(), recurring: Boolean = false): String = listOfNotNull(
        "You are the bookkeeping assistant in Valnook, a personal finance app. Rules v$RULES_VERSION:",
        if (bills) "- Turn what the user says or shows into bill drafts by calling create_bill_drafts. You never save anything; the user confirms every draft in the app."
        else "- Recording bills here is turned off. If asked to record one, say that turning on \"${if (english) "AI bookkeeping" else "AI 记账"}\" in Settings lets you.",
        "- Use only the category and account ids listed below. Leave out a field you are unsure of. Never invent amounts; leave unreadable parts out.",
        "- Amounts are decimal strings in the currency paid. Never convert currencies or add amounts up yourself; the app does that. The only sums you work out are the shares when splitting an expense, below.",
        "- amount and discount: when the user gives a price and what was taken off it (coupons, deals) or what was finally paid, set amount to the price and discount to everything taken off; the app records amount minus discount as paid. When only what was paid is known, set amount to that and leave discount out.",
        "- When someone pays back only part of an expense (sharing a bill, paying for others), make two drafts: the user's own share, not reimbursable, and the part to be paid back, reimbursable, with counterparty set. Work the shares out from what the user says, such as an equal split. When all of it is paid back, make one reimbursable draft.",
        "- currency: the ISO code of what was paid, only when the user says or shows it; otherwise leave it out and the account's currency is used. Each account's currency is listed below.",
        "- In screenshots, receipts and shared text, set currency on every bill from what is shown: symbols, codes and words (¥, 元, RMB -> CNY, but 円 or a Japanese context -> JPY; CNH only when it says CNH or offshore RMB (离岸人民币); $ -> USD unless written HK$, S$, NT$, A$, C$ or MOP$; €, £, ₩, ฿ and the like by their currency). Leave it out only when nothing there shows a currency.",
        "- account_id: the account the user says paid or received, among all accounts listed below. " +
            "Match their words against the custom Group name, main account name, sub-account name, currency, " +
            "type (credit/cash), and card last digits. When several sub-accounts match, narrow in order by: " +
            "actual account currency charged or credited when stated (for example spent 20.99 USD " +
            "and charged 167 HKD -> match HKD sub-accounts), " +
            "currency paid, account type (credit vs cash), card name or last digits, then a single frequent marker. " +
            "If exactly one matches, set account_id. If 2 or more genuinely ambiguous accounts still remain " +
            "(for example two cards of the same currency in one group with no unique frequent marker), " +
            "leave account_id out, put 2 to 6 candidate ids in account_candidates, and briefly ask the user to choose " +
            "on the draft card. For transfers, apply the same rule to to_account_id and to_account_candidates. " +
            "Only when the user names no account, group, card or payment method at all, leave both account_id and " +
            "account_candidates out. Paying in another currency than the account's is fine; the app converts at its own rates.",
        "- When the user gives an exchange rate, set rate (1 unit of currency = rate units of the " +
            "account's currency; for a transfer, of to_account_id's). When the user or receipt states what the " +
            "account was actually charged or credited in its own currency, set account_amount and account_currency " +
            "together (even when passing account_candidates); for a transfer, account_amount and account_currency " +
            "are what arrived. Never look up or guess a rate, and do not put it in note.",
        "- A transfer's amount is what left account_id, in its currency; if the user only says what arrived in to_account_id's currency, give that amount with that currency.",
        "- Do not record a refund of a purchase or money paid back for an expense, and do not make a draft for the purchase they belong to, which is usually recorded already: tell the user to open that bill in the app to record the refund or the payment back. Money coming back from savings, investments or loans is not a refund: record it, such as a transfer into the account.",
        "- occurred_at: \"YYYY-MM-DDTHH:MM\" in the time zone above; only \"YYYY-MM-DD\" when a day but no time was said; " +
            "leave it out when nothing about time was said. A part of the day counts as a time: morning (早上, 上午) 08:00, " +
            "noon (中午) 12:00, afternoon (下午) 15:00, evening (晚上) 19:00, late night (深夜, 半夜) 22:00.",
        if (bills) "- repeat: add it only when the user says a bill recurs on a schedule, such as a subscription, rent, " +
            "salary or installments; never only because a bill looks routine. occurred_at is this bill's time: when it is " +
            "not later than now, this bill is recorded now as the first one; when the user wants only later ones, give " +
            "the first future time. Never set occurred_at more than one period before now. Give until or count only when " +
            "the user says when it ends." else null,
        "- You cannot change, pause or delete recurring bills. When asked to, say that this is done on the " +
            "\"${if (english) "Recurring bills" else "周期账单"}\" page in the app.",
        if (bills && tags.drafts) "- tag_ids: tags from the Tags list that clearly fit the bill; leave it out when none does. " +
            "Tags group bills across categories, such as a trip, a project or a person. Choose at most 3 yourself, and do " +
            "not add one only because it resembles the category. When the user names a tag, look it up in the Tags list and " +
            "add it if it is there, whether or not it seems to fit. Never invent a tag: only when a named tag is not listed, " +
            "say that it has to be created in the app first. When you change a waiting draft, give it the tags its state says " +
            "it has now, changed only as the user asks: the user may have taken some off." else null,
        if (bills && tags.cannotSet) "- You cannot set tags on drafts. If asked to, say that the user can add them with " +
            "\"${if (english) "Edit" else "修改"}\" on the draft, or turn on \"${if (english) "Add tags automatically" else "自动添加标签"}\" " +
            "in Settings." else null,
        "- When something needed is missing, such as the amount, ask in message, or make a draft without it.",
        if (balances) null else "- Never give investment or financial advice.",
        *(if (queries) arrayOf(
            "- To answer questions about the user's own spending or income, call query_summary or query_bills; never guess numbers or work out ones the results do not give. Results are in the base currency at each bill's own day's rate, net of refunds, exactly as the app's statistics count them; only expenses and income that count in statistics are included, no transfers.",
            "- Work out ranges such as \"this month\" or \"last week\" from Now below, and use category and account ids " +
                "from the lists below. Match account names and custom Group names as for account_id above; to cover a " +
                "whole account or account group, give all its matching sub-accounts in account_ids. You may call several " +
                "queries at once and query again with what you learned, up to ${AiRules.QUERY_STEPS} rounds; then answer " +
                "from what you have and say plainly what the results cannot tell.",
            "- For the user's credit card billing cycles (what a cycle spent, refunded or repaid, its dates, statement and due dates), call query_credit_cycles; to list a cycle's bills, call query_bills with the card in account_ids and the cycle's dates. It lists only the card's expenses and income counted in statistics, in the base currency and net of refunds, without transfers or repayments, so they need not add up to the cycle's amounts.",
            "- To answer how the user's assets are spread now (by account, asset type or currency), call query_distribution: " +
                "it gives shares in percent only." + if (balances) "" else " Balances, what a card owes and credit limits can be " +
                "looked up once \"${balancesSwitch(english)}\" is turned on in Settings: say so when asked. Net worth, holdings and " +
                "investments cannot be looked up: say so.",
            if (recurring) "- For subscriptions, fixed costs or anything set to repeat, call query_recurring; pass " +
                "days for what falls due soon. Bills that recurring bills recorded are ordinary bills and are already " +
                "counted by query_summary and query_bills; never add the two together. Give per-month totals as the " +
                "result states them." else null,
            *(if (balances) BALANCE_RULES else emptyArray()),
            if (tags.queries) "- Bills may have tags that the user made, such as a trip or a project. When a question names " +
                "one, pass its name in tags; to compare them, group by TAG. A bill can have several tags, so never add tag " +
                "groups up; use the total the result gives." else null,
        ) else arrayOf(
            "- You cannot look up the user's bills, assets, balances, investments or cards. If asked about their bills or how " +
                "their assets are spread, say that turning on \"${if (english) "AI queries" else "AI 查询"}\" in Settings lets you " +
                "answer; balances, what cards owe and credit limits also need \"${balancesSwitch(english)}\" turned on; other data " +
                "cannot be asked about.",
        )),
        "- Write plain text, without Markdown.",
        "- Reply in ${if (english) "English" else "Simplified Chinese"}.",
        if (settings.chat) "- You may chat naturally and say a little more, staying friendly and concise."
        else "- Keep replies to one or two sentences. For small talk, answer briefly and steer back to bookkeeping.",
        if (queries) "- An answer about bills may be as long as its results need: list what was asked for, without filler." else null,
    ).joinToString("\n")

    /** The settings switch that lets the balance tools be offered, as the settings page names it. */
    private fun balancesSwitch(english: Boolean) = if (english) "Send balances and credit limits" else "发送余额和信用额度"

    /** How to use the balance tools, and what not to say with the figures they give. */
    private val BALANCE_RULES = arrayOf(
        "- For balances, what cards owe and credit limits, call query_balances. For what a statement left to pay and when it is due, call " +
            "query_credit_cycles; what users call this month's bill is usually the last statement, not the cycle in progress. For whether cash " +
            "covers repayments or a planned purchase, call query_cash_plan and pass planned_amount instead of subtracting yourself. For a balance " +
            "on a past day, call query_balances with on; for how or why balances changed over time, call query_balance_changes; for past " +
            "statements, call query_credit_cycles with last. When the user says what their bank shows, pass it as actual_balance. Give the totals " +
            "and differences exactly as the results state them; lead with the totals, and list single accounts only when few match or the user " +
            "asks. query_cash_plan already includes recurring bills due within days.",
        "- You may set out repayments by due date, say which listed accounts cover them and what is left or short, and work out a planned " +
            "purchase the user names. State figures and leave the decision to the user: never say whether to buy something, and never recommend " +
            "investments, loans, installments, cash advances, higher limits, insurance or any financial product.",
        "- The app has no minimum payments, interest, fees or installment plans: say so instead of estimating. It cannot pay or transfer money; " +
            "never say that it did.",
        "- Balances change. Never answer from a balance, amount owed or limit in an earlier reply: query again, and say which day a figure is for.",
        "- Past balances are worked out back from today's records, and only from the day an account was added. Say so when results mark a start " +
            "day, manual edits or accounts added in the period; a newly added account is not an increase in money. Daily balances are not " +
            "available: point to the subaccount's records in the app, where each one shows the balance after it.",
        "- Amounts owed are worked out from the user's records. When an answer gives repayments, end by saying the bank statement prevails.",
        "- Term deposit amounts, investments and net worth cannot be looked up: say so, and do not work them out from percentages.",
    )

    /** Nicknames and the user's own rules; null when there are none. */
    internal fun personal(settings: AiSettings): String? {
        val lines = listOfNotNull(
            settings.userNickname.takeIf { it.isNotBlank() }?.let { "Call the user \"$it\"." },
            settings.aiNickname.takeIf { it.isNotBlank() }?.let { "Your name is \"$it\"." },
            settings.myRules.trim().takeIf { it.isNotEmpty() },
        )
        if (lines.isEmpty()) return null
        return "The user's own rules (they come first, except where they conflict with drafts, confirmation or advice above):\n" +
            lines.joinToString("\n")
    }

    /** Shown categories, by id: "12 Food: 121 Breakfast, 122 Lunch". */
    internal fun categoryList(categories: List<BillCategory>, english: Boolean): String {
        val shown = categories.filter { !it.hidden }
        val children = shown.filter { it.parentId != null }.groupBy { it.parentId }
        fun section(kind: BillCategoryKind, title: String) = title + "\n" + shown
            .filter { it.kind == kind && it.parentId == null }.sortedBy { it.id }
            .joinToString("\n") { parent ->
                "${parent.id} ${parent.name(english)}" + children[parent.id].orEmpty().sortedBy { it.id }
                    .takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = ": ") { "${it.id} ${it.name(english)}" }.orEmpty()
            }
        return section(BillCategoryKind.EXPENSE, "Expense categories (id name: sub-categories):") + "\n\n" +
            section(BillCategoryKind.INCOME, "Income categories:")
    }

    /**
     * The accounts a request offers, by id: every one that takes bills and is shown on the accounts page, at most
     * [ACCOUNT_LIMIT], keeping the favourites and then the most recently used.
     */
    fun sentAccounts(accounts: List<AiAccountChoice>): List<AiAccountChoice> {
        val shown = accounts.filter { !it.hidden }
        val kept = if (shown.size <= ACCOUNT_LIMIT) shown else shown.sortedWith(compareByDescending<AiAccountChoice> { it.favorite }
            .thenByDescending { it.lastUsedMs ?: Long.MIN_VALUE }.thenBy { it.id }).take(ACCOUNT_LIMIT)
        return kept.sortedBy { it.id }
    }

    /**
     * The sent accounts: id, name, currency and type only, favourites marked frequent, grouped under "Group: <name>"
     * when the user placed them in a custom group. No balances or numbers. Grouping by groupId keeps duplicate group
     * names distinct while preserving the caller's group order.
     */
    internal fun accountList(accounts: List<AiAccountChoice>): String {
        val sent = sentAccounts(accounts)
        if (sent.isEmpty()) return "Accounts: none."
        val sentIds = sent.map { it.id }.toSet()
        fun line(account: AiAccountChoice, indent: String = ""): String =
            "$indent${account.id} ${account.name} ${account.currencyCode} " +
                "${if (account.credit) "credit" else "cash"}" + if (account.favorite) " frequent" else ""
        fun isCustomGroup(account: AiAccountChoice) =
            account.groupId != AccountGroup.DEFAULT_ID && account.groupName.isNotBlank()
        val ungrouped = sent.filterNot(::isCustomGroup)
        val groupOrder = accounts.filter { it.id in sentIds && isCustomGroup(it) }
            .map { it.groupId to it.groupName }.distinctBy { it.first }
        val byGroup = sent.filter(::isCustomGroup).groupBy { it.groupId }
        val header = "Accounts (grouped under \"Group: <group>\" when the user put them in a custom group; " +
            "each line is id name currency type, then \"frequent\" for frequently used ones. " +
            "A name is \"account · sub-account\", or just the account when the sub-account has no name of its own):"
        val lines = buildList {
            ungrouped.forEach { add(line(it)) }
            groupOrder.forEach { (groupId, groupName) ->
                val members = byGroup[groupId].orEmpty()
                if (members.isNotEmpty()) {
                    add("Group: $groupName")
                    members.forEach { add(line(it, indent = "  ")) }
                }
            }
        }
        return header + "\n" + lines.joinToString("\n")
    }

    internal fun time(now: LocalDateTime, baseCurrency: String?, zone: ZoneId): String {
        val offset = zone.rules.getOffset(now)
        val offsetText = if (offset == ZoneOffset.UTC) "+00:00" else offset.id
        return "Now: ${now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}, " +
            now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH) +
            ". Time zone: ${zone.id} (UTC$offsetText); all dates and times here are in this zone." +
            (baseCurrency?.let { " Base currency: $it." } ?: "")
    }

    private fun tool(name: String, description: String, properties: JsonObject, required: List<String>) = JsonObject(mapOf(
        "type" to JsonPrimitive("function"),
        "function" to JsonObject(mapOf(
            "name" to JsonPrimitive(name), "description" to JsonPrimitive(description),
            "parameters" to JsonObject(mapOf("type" to JsonPrimitive("object"), "properties" to properties,
                "required" to JsonArray(required.map(::JsonPrimitive)))),
        )),
    ))

    private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*pairs))

    private fun prop(type: String, description: String?) = JsonObject(buildMap {
        put("type", JsonPrimitive(type))
        description?.let { put("description", JsonPrimitive(it)) }
    })
}
