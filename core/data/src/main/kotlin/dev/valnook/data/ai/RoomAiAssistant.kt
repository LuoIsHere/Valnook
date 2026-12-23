package dev.valnook.data.ai

import androidx.room.withTransaction
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.ai.*
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.util.UUID

/** Sent pictures, read from the bill picture library. */
interface AiPictureSource {
    /** The picture as the model gets it: a JPEG no larger than [AiRules.IMAGE_EDGE], without metadata; null when gone. */
    suspend fun forModel(key: String): ByteArray?
    /** A small copy kept with the conversation; null when the picture cannot be read. */
    suspend fun thumbnail(key: String): ByteArray?
}

/** Keeps pictures of waiting drafts in the library, which otherwise deletes pictures no bill holds. */
interface AiPicturePins {
    fun pin(keys: Collection<String>)
    /** Lets go of [keys]; those no bill or form holds any more are deleted. */
    suspend fun release(keys: Collection<String>)
}

/**
 * Conversations and shares against the saved connection. Requests use the same beginning as the prompt preview; every
 * call's tokens are added to the month's usage, whether the round ends in drafts, an error or a cancel. With
 * [queries], a conversation can also look up bills to answer questions, in up to [AiRules.QUERY_STEPS] steps.
 */
class RoomAiAssistant(
    private val db: ValnookDatabase,
    private val chatDb: AiChatDatabase,
    private val service: AiService,
    private val keys: AiKeyStore,
    private val clock: Clock,
    private val english: () -> Boolean,
    private val pictures: AiPictureSource,
    private val pins: AiPicturePins,
    private val client: AiClient = AiClient(),
    private val queries: AiBillQueries? = null,
    private val deviceZone: () -> java.time.ZoneId = { dev.valnook.data.time.deviceZoneId() },
) : AiAssistant {
    private val dao = chatDb.chat()
    private val querying = MutableStateFlow<AiQueryProgress?>(null)

    override fun observeQuerying(): Flow<AiQueryProgress?> = querying

    override fun observeConversations(): Flow<List<AiConversation>> = combine(dao.observeConversations(),
        dao.observePendingConversations(), service.observeFeatures(), service.observeSettings()) { list, pending, features, settings ->
        val counts = pending.groupingBy { it }.eachCount()
        list.map {
            AiConversation(it.id, it.title, it.created_at_ms, it.last_at_ms, it.tokens, counts[it.id] ?: 0,
                AiReadOnly.of(it.balance_address, features.balances, settings.connection.baseUrl))
        }
    }

    override fun observeMessages(conversationId: Long): Flow<List<AiChatMessage>> = combine(
        dao.observeMessages(conversationId), dao.observePictures(conversationId), dao.observeDrafts(conversationId),
        dao.observeQuerySteps(conversationId),
    ) { messages, pictureRows, drafts, steps ->
        val pictureBy = pictureRows.groupBy { it.message_id }
        val draftsBy = drafts.groupBy { it.message_id }
        val stepsBy = steps.groupBy { it.message_id }
        messages.map { m ->
            AiChatMessage(m.id, AiMessageKind.valueOf(m.kind), m.text,
                pictureBy[m.id].orEmpty().sortedBy { it.position }.map { AiThumbnail(it.thumb) },
                m.reasoning, m.thinking_ms,
                if (m.kind == AiMessageKind.USER.name) null
                else AiTurnUsage(m.input_tokens, m.output_tokens, m.total_tokens, m.cached_tokens, m.calls),
                m.problem?.let { name -> AiProblem.entries.firstOrNull { it.name == name } },
                m.no_drafts, draftsBy[m.id].orEmpty().mapNotNull { it.card() },
                AiConversations.decodeIds(m.confirmed_bills), m.created_at_ms, m.shared,
                pictureBy[m.id].orEmpty().sortedBy { it.position }.mapNotNull { row ->
                    (runCatching { AiJson.format.parseToJsonElement(row.image) }.getOrNull() as? JsonObject)
                        ?.let(AiConversations::decodeImage)
                }, AiConversations.queryRecords(stepsBy[m.id].orEmpty()))
        }
    }

    override fun observePendingDrafts(): Flow<Boolean> = dao.observeAnyPending()

    override fun observeUsage(): Flow<AiUsageSummary> {
        val zone = deviceZone()
        val monthStart = Instant.ofEpochMilli(clock.millis()).atZone(zone).toLocalDate()
            .withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return dao.observeUsageSince(monthStart)
            .map { AiUsageSummary(it.requests, it.tokens, it.input, it.output) }
    }

    override suspend fun conversationToContinue(): Long? {
        val latest = dao.latestConversation() ?: return null
        if (clock.millis() - latest.last_at_ms >= AiRules.CONVERSATION_IDLE_MS) return null
        return latest.id.takeIf { readOnly(it) == null }
    }

    /** Why [conversationId] cannot go on, as of now; null when it can or does not exist. */
    private suspend fun readOnly(conversationId: Long): AiReadOnly? {
        val address = dao.conversation(conversationId)?.balance_address ?: return null
        return AiReadOnly.of(address, service.observeFeatures().first().balances,
            service.observeSettings().first().connection.baseUrl)
    }

    override suspend fun send(conversationId: Long?, text: String, pictures: List<BillImage>, thinking: Boolean?,
        allowQueries: Boolean, onStored: (Long, Long) -> Unit): Long {
        check(service.observeFeatures().first().chatEntry)
        return sendMessage(conversationId, text, pictures, shared = false, thinking, allowQueries, onStored)
    }

    override suspend fun sendShared(conversationId: Long?, text: String, pictures: List<BillImage>,
        onStored: (Long, Long) -> Unit): Long {
        check(service.observeFeatures().first().shareAllows(pictures.isNotEmpty()))
        return sendMessage(conversationId, text, pictures, shared = true, null, allowQueries = false, onStored)
    }

    /** Whether AI reads this kind of share: text by one switch, pictures by the other. */
    private fun AiFeatures.shareAllows(pictures: Boolean) = enabled && (if (pictures) shareImage else shareText)

    /** Stores the message first, so the page has it at once; what the request is built from is read after. */
    private suspend fun sendMessage(conversationId: Long?, text: String, pictures: List<BillImage>, shared: Boolean,
        thinking: Boolean?, allowQueries: Boolean, onStored: (Long, Long) -> Unit): Long {
        // Its earlier replies may hold balances that must not be sent again.
        if (conversationId != null) check(readOnly(conversationId) == null)
        val now = clock.millis()
        val thumbs = pictures.map { this.pictures.thumbnail(it.key) ?: ByteArray(0) }
        val (id, messageId) = chatDb.withTransaction {
            val id = conversationId?.takeIf { dao.conversation(it) != null }
                ?: dao.insertConversation(AiConversationEntity(title = AiConversations.title(text, pictures.size, english()),
                    created_at_ms = now, last_at_ms = now, tokens = 0))
            val messageId = dao.insertMessage(message(id, AiMessageKind.USER, text.trim(), now).copy(shared = shared))
            if (pictures.isNotEmpty()) dao.insertPictures(pictures.mapIndexed { index, image ->
                AiPictureEntity(messageId, index, image.key, AiConversations.encodeImage(image).toString(), thumbs[index])
            })
            dao.touch(id, now, 0)
            id to messageId
        }
        onStored(id, messageId)
        answer(id, context(now), thinking, allowQueries)
        return id
    }

    override suspend fun retry(conversationId: Long, thinking: Boolean?, allowQueries: Boolean) {
        check(readOnly(conversationId) == null)
        val messages = dao.messages(conversationId)
        val last = messages.lastOrNull { it.kind == AiMessageKind.USER.name } ?: return
        // Only an unanswered message is sent again: everything after it is an error or a cancel.
        val after = messages.filter { it.id > last.id }
        if (after.any { it.kind == AiMessageKind.ASSISTANT.name }) return
        // Read as when it was sent: "yesterday" or a bill without a time must not move with the retry.
        val context = context(last.created_at_ms)
        check(if (last.shared) context.features.shareAllows(dao.pictures(last.id).isNotEmpty()) else context.features.chatEntry)
        dao.deleteMessages(after.map { it.id })
        answer(conversationId, context, thinking, allowQueries)
    }

    /**
     * Asks about the conversation's last message and stores what came back; [asked] as for [send]'s thinking,
     * [allowQueries] as for [send]. A share never queries.
     *
     * Every round ends in a stored reply or a stored error, so the page always shows an outcome and the message can be
     * sent again; only a cancel is thrown on. An error row is written even while cancelling.
     */
    private suspend fun answer(conversationId: Long, context: Context, asked: Boolean?, allowQueries: Boolean) {
        try { ask(conversationId, context, asked, allowQueries) }
        catch (cancelled: CancellationException) { throw cancelled }
        // Failed before any request went out (reading the conversation or its pictures), so no usage to record.
        catch (_: Exception) { withContext(NonCancellable) { storeError(conversationId, AiProblem.INTERNAL, Round(), "CHAT") } }
    }

    private suspend fun ask(conversationId: Long, context: Context, asked: Boolean?, allowQueries: Boolean) {
        val messages = dao.messages(conversationId)
        val user = messages.last { it.kind == AiMessageKind.USER.name }
        val drafts = dao.drafts(conversationId)
        val counts = messages.filter { it.kind == AiMessageKind.USER.name && it.id != user.id }
            .associate { it.id to dao.pictures(it.id).size }
        val images = dao.pictures(user.id).mapNotNull { row ->
            (runCatching { AiJson.format.parseToJsonElement(row.image) }.getOrNull() as? JsonObject)?.let(AiConversations::decodeImage)
        }
        val jpegs = images.mapNotNull { pictures.forModel(it.key) }
        // A share is always bookkeeping: thinking off and the draft tool required, as before it joined the chat.
        val shared = user.shared
        val thinking = !shared && context.features.thinkingAvailable && (asked ?: context.features.thinking)
        val bills = shared || context.features.billChat
        // One switch for both: the request offers no query tools, and a query asked for anyway is not run.
        val asks = !shared && allowQueries && context.features.query && queries != null
        val balances = asks && context.features.balances
        val tags = context.tags(bills, asks)
        val history = AiConversations.history(messages.filter { it.id < user.id }, drafts, counts, dao.querySteps(conversationId),
            tags = tags.drafts, zone = clock.zone)
        val words = (if (shared) AiPrompt.SHARE_INTRO + "\n\n" else "") + AiConversations.userText(user.text, jpegs.size, earlier = false)
        val sent = (history + AiConversations.userMessage(words, jpegs)).toMutableList()
        val system = context.system(english(), bills, asks, balances, tags)
        val timeout = when { thinking -> AiRules.TIMEOUT_THINKING_MS; jpegs.isNotEmpty() -> AiRules.TIMEOUT_IMAGE_MS; else -> AiRules.TIMEOUT_TEXT_MS }
        val source = if (shared) "SHARE" else "CHAT"
        val round = Round()
        var force = shared
        val steps = mutableListOf<AiQueryStepEntity>()
        val made = mutableListOf<AiDraftCall>()
        var lastCalls = emptyList<AiDraftCall>()
        // Some query of this answer gave balances, amounts owed or limits: the conversation is marked when it is stored.
        var touchedBalances = false
        try {
            var reply: AiReply
            while (true) {
                if (steps.isNotEmpty()) checkBalances(context)
                // Queries used up: one more request without tools, to answer from what was found.
                val toolsOff = asks && steps.size >= AiRules.QUERY_STEPS
                fun body() = AiPrompt.chatRequest(system, sent, thinking, bills, asks, force, toolsOff,
                    afterQuery = steps.isNotEmpty(), balances = balances, tags = tags, recurring = context.hasRecurring)
                // Pictures and shares are read for the currency they show.
                val (next, calls) = askForDrafts(context, round, currencyExpected = shared || jpegs.isNotEmpty(), tags) { key ->
                    try { client.chat(context.settings.connection, key, body(), thinking, timeout) }
                    catch (error: AiException) {
                        // Some services refuse a required tool; asking without that is the next best thing.
                        if (!force || error.problem != AiProblem.REJECTED) throw error
                        round.calls++
                        force = false
                        client.chat(context.settings.connection, key, body(), thinking, timeout)
                    }
                }
                reply = next
                made += calls
                lastCalls = calls
                val asked = if (asks && !toolsOff) reply.toolCalls.filter { it.name in AiQueryTools.names } else emptyList()
                if (asked.isEmpty()) break
                checkBalances(context)
                val step = steps.size + 1
                val ran = asked.withIndex().associate { (index, call) -> call.id to runQuery(conversationId, context, call, step, index) }
                if (ran.values.any { (stored, _) -> stored.record?.takeIf { !it.error }?.call?.touchesBalances(balances) == true }) {
                    touchedBalances = true
                }
                // The reply goes back as received, each of its calls followed by its result: a query's in full.
                sent += reply.message
                sent += reply.toolCalls.map { call ->
                    AiConversations.toolResult(call.id, ran[call.id]?.second ?: if (call.name == AiPrompt.BILL_TOOL) DRAFTS_MADE else "Unknown tool.")
                }
                steps += AiQueryStepEntity(0, step, AiJson.format.encodeToString(JsonObject.serializer(), reply.message),
                    AiConversations.encodeStepCalls(reply.toolCalls.map { call -> ran[call.id]?.first ?: AiStepCall(call.id, call.name) }))
            }
            // An answer whose last reply says nothing and made no drafts is no answer.
            if (reply.content.isBlank() && made.none { it.drafts.isNotEmpty() || it.message.isNotBlank() }) throw AiException(AiProblem.EMPTY_REPLY)
            // An answer written after queries says what its earlier drafts were itself; their own words would repeat it.
            val words = (if (reply.content.isBlank()) made else lastCalls).map { it.message }
            store(conversationId, reply, made, round, images, drafts, source, context.settings.defaultKeepImages, steps, words,
                balanceAddress = context.settings.connection.baseUrl.takeIf { touchedBalances }, tagsSet = tags.drafts)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { storeError(conversationId, null, round, source) }
            throw cancelled
        } catch (error: AiException) {
            withContext(NonCancellable) { storeError(conversationId, error.problem, round, source) }
        } catch (_: BalancesTurnedOff) {
            // As if the user had cancelled: nothing found is sent on, and the round ends without an answer.
            withContext(NonCancellable) { storeError(conversationId, null, round, source) }
        } catch (_: Exception) {
            // A failing query, database or the like: the user still sees that this round went wrong.
            withContext(NonCancellable) { storeError(conversationId, AiProblem.INTERNAL, round, source) }
        } finally {
            querying.value = null
        }
    }

    /**
     * Throws [BalancesTurnedOff] when the answer began with balances available and sending them is off now: no more
     * queries are run and no more requests sent for it. Checked before each step's queries and the request after them.
     */
    private suspend fun checkBalances(context: Context) {
        if (context.features.balances && !service.observeFeatures().first().balances) throw BalancesTurnedOff()
    }

    private class BalancesTurnedOff : Exception()

    /**
     * Runs the [index]th query call of [step]: its stored form and what goes back to the model now. A call past
     * [AiRules.QUERY_CALLS], or one whose arguments do not hold up, is not run; the model is told why.
     */
    private suspend fun runQuery(conversationId: Long, context: Context, call: AiToolCall, step: Int,
        index: Int): Pair<AiStepCall, String> {
        fun refused(reason: String) = AiStepCall(call.id, call.name, reason, AiQueryRecord(step, null, 0, true)) to reason
        if (index >= AiRules.QUERY_CALLS) return refused("Not run: at most ${AiRules.QUERY_CALLS} queries run from one reply. Ask again for the rest.")
        val checked = try { context.queryReader().read(call.name, call.arguments) }
            catch (error: AiQueryError) { return refused("Error: ${error.message} Correct it and call again.") }
        querying.value = AiQueryProgress(conversationId, checked)
        val result = withContext(Dispatchers.IO) { requireNotNull(queries).run(checked, context.queryRunner(english())) }
        // Later rounds get only this; one holding balances says when, as they may have changed by then.
        val summary = when {
            checked.touchesBalances(context.features.balances) -> "Gave ${result.rows} row(s) at " +
                AiBalanceText.time(LocalDateTime.now(clock)) + "; not repeated here, and balances may have changed since."
            result.rows == 0 -> "Gave no rows; not repeated here."
            else -> "Gave ${result.rows} row(s); not repeated here."
        }
        return AiStepCall(call.id, call.name, summary, AiQueryRecord(step, checked, result.rows, false)) to result.text
    }

    /**
     * Calls the model until its drafts can be read, asking once more when they cannot ([AiRules.FORMAT_RETRIES]).
     * Returns the reply and its readable draft calls. A reply the output limit cut short is not asked for again, as
     * the same limit would cut it again; one with neither words nor drafts is an error, not an answer.
     */
    private suspend fun askForDrafts(context: Context, round: Round, currencyExpected: Boolean, tags: AiTagOffer,
        call: suspend (String?) -> AiReply): Pair<AiReply, List<AiDraftCall>> {
        val key = savedKey()
        val reader = context.reader(currencyExpected, tags)
        repeat(AiRules.FORMAT_RETRIES + 1) {
            val started = clock.millis()
            val reply = call(key)
            round.calls++
            round.add(reply.usage)
            round.thinkingMs = if (reply.reasoning != null) clock.millis() - started else null
            if (reply.finishReason == "length") throw AiException(AiProblem.TRUNCATED)
            val calls = reply.toolCalls.filter { it.name == AiPrompt.BILL_TOOL }
            if (reply.toolCalls.isEmpty() && reply.content.isBlank()) throw AiException(AiProblem.EMPTY_REPLY)
            val read = calls.map { runCatching { reader.read(it.arguments) }.getOrNull() }
            if (read.none { it == null }) return reply to read.filterNotNull()
        }
        throw AiException(AiProblem.UNREADABLE_DRAFTS)
    }

    /**
     * [keepImages]: whether a new card starts with its pictures kept; one taking over a waiting card's keeps its choice.
     * [balanceAddress]: the base URL the answer looked up balances through, which marks the conversation.
     * [tagsSet]: the model could set tags; when it could not, a draft taking over a waiting card keeps that card's.
     */
    private suspend fun store(conversationId: Long, reply: AiReply, calls: List<AiDraftCall>, round: Round,
        images: List<BillImage>, before: List<AiDraftEntity>, source: String, keepImages: Boolean,
        steps: List<AiQueryStepEntity> = emptyList(), words: List<String> = calls.map { it.message },
        balanceAddress: String? = null, tagsSet: Boolean = false) {
        val now = clock.millis()
        val latest = before.groupBy { it.label }.mapValues { (_, rows) -> rows.maxBy { it.id } }
        val proposed = calls.flatMap { it.drafts }
        val assigned = AiConversations.assignPictures(images, proposed.size)
        val pinned = mutableListOf<String>()
        val released = mutableListOf<String>()
        chatDb.withTransaction {
            val confirmed = mutableListOf<Long>()
            val messageId = dao.insertMessage(AiMessageEntity(conversation_id = conversationId, kind = AiMessageKind.ASSISTANT.name,
                text = AiConversations.replyText(reply.content, words),
                raw = AiJson.format.encodeToString(JsonObject.serializer(), reply.message),
                reasoning = reply.reasoning, thinking_ms = round.thinkingMs, input_tokens = round.input, output_tokens = round.output,
                total_tokens = round.total, cached_tokens = round.cached, calls = round.calls, problem = null,
                no_drafts = proposed.isEmpty(), confirmed_bills = "[]", created_at_ms = now))
            if (steps.isNotEmpty()) dao.insertQuerySteps(steps.map { it.copy(message_id = messageId) })
            var fresh = 0
            proposed.forEachIndexed { index, (label, draft) ->
                val old = label?.let(latest::get)
                if (old?.state == AiDraftState.CONFIRMED.name) { old.bill_id?.let(confirmed::add); return@forEachIndexed }
                val ownPictures = assigned.getOrElse(index) { emptyList() }
                val oldPictures = old?.takeIf { it.state == AiDraftState.PENDING.name }?.let { AiConversations.decodeImages(it.images) }.orEmpty()
                val cardPictures = ownPictures.ifEmpty { oldPictures }
                val keeps = if (ownPictures.isEmpty() && old?.state == AiDraftState.PENDING.name) old.keep_images else keepImages
                val waiting = old?.takeIf { it.state == AiDraftState.PENDING.name }
                val stored = if (tagsSet || waiting == null) draft
                    else draft.copy(tagIds = AiConversations.decodeDraft(waiting.payload, clock.zone)?.tagIds.orEmpty())
                val newLabel = if (old?.state == AiDraftState.PENDING.name) {
                    dao.setDraftState(old.id, AiDraftState.REPLACED.name, null, null, old.operation_id)
                    released += oldPictures.map { it.key }
                    old.label
                } else AiConversations.nextLabel(before, fresh++)
                dao.insertDraft(AiDraftEntity(conversation_id = conversationId, message_id = messageId, label = newLabel,
                    payload = AiConversations.encodeDraft(stored, clock.zone), state = AiDraftState.PENDING.name, bill_id = null,
                    operation_id = UUID.randomUUID().toString(), images = AiConversations.encodeImages(cardPictures),
                    keep_images = keeps))
                pinned += cardPictures.map { it.key }
            }
            if (confirmed.isNotEmpty()) dao.setConfirmedBills(messageId, AiConversations.encodeIds(confirmed))
            balanceAddress?.let { dao.setBalanceAddress(conversationId, it) }
            dao.touch(conversationId, now, round.total ?: 0)
        }
        // Pinned before letting go, so a picture moving from a replaced card to its successor is never unheld.
        pins.pin(pinned)
        pins.release(released)
        recordUsage(source, round)
    }

    private suspend fun storeError(conversationId: Long, problem: AiProblem?, round: Round, source: String) {
        val now = clock.millis()
        dao.insertMessage(message(conversationId, AiMessageKind.ERROR, "", now).copy(problem = problem?.name,
            input_tokens = round.input, output_tokens = round.output, total_tokens = round.total,
            cached_tokens = round.cached, calls = round.calls))
        dao.touch(conversationId, now, round.total ?: 0)
        recordUsage(source, round)
    }

    private suspend fun recordUsage(source: String, round: Round) {
        if (round.calls == 0) return
        dao.insertUsage(AiUsageEntity(at_ms = clock.millis(), source = source, input_tokens = round.input ?: 0,
            output_tokens = round.output ?: 0, total_tokens = round.total ?: ((round.input ?: 0) + (round.output ?: 0)),
            calls = round.calls))
    }

    override suspend fun confirmed(cardId: Long, billId: Long?, recurringId: Long?) =
        changeState(cardId, AiDraftState.CONFIRMED, billId, recurringId)

    override suspend fun discard(cardId: Long) = changeState(cardId, AiDraftState.DISCARDED, null, null)

    override suspend fun undone(cardId: Long) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.CONFIRMED.name) return
        // Held again before the bill goes, which would otherwise delete the pictures no one else holds.
        pins.pin(AiConversations.decodeImages(card.images).map { it.key })
        dao.setDraftState(cardId, AiDraftState.PENDING.name, null, null, UUID.randomUUID().toString())
    }

    private suspend fun changeState(cardId: Long, state: AiDraftState, billId: Long?, recurringId: Long?) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.PENDING.name) return
        dao.setDraftState(cardId, state.name, billId, recurringId, card.operation_id)
        // A saved bill holds the pictures it kept; the rest are let go.
        pins.release(AiConversations.decodeImages(card.images).map { it.key })
    }

    override suspend fun setKeepImages(cardId: Long, keep: Boolean) = dao.setKeepImages(cardId, keep)

    override suspend fun setDraftTags(cardId: Long, tagIds: List<Long>) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.PENDING.name) return
        val draft = AiConversations.decodeDraft(card.payload, clock.zone) ?: return
        dao.setDraftContent(cardId, AiConversations.encodeDraft(draft.copy(tagIds = tagIds.distinct()), clock.zone,
            repeatCleared = AiConversations.isRepeatCleared(card.payload)), card.images)
    }

    override suspend fun clearDraftRepeat(cardId: Long) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.PENDING.name) return
        val draft = AiConversations.decodeDraft(card.payload, clock.zone) ?: return
        val updated = draft.copy(repeat = null, flags = draft.flags - AiDraftFlag.REPEAT_EARLY)
        dao.setDraftContent(cardId, AiConversations.encodeDraft(updated, clock.zone, repeatCleared = true), card.images)
    }

    override suspend fun setDraftAccounts(cardId: Long, cashAccountId: Long?, toCashAccountId: Long?) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.PENDING.name) return
        val draft = AiConversations.decodeDraft(card.payload, clock.zone) ?: return
        if (draft.type == BillType.TRANSFER && cashAccountId != null && cashAccountId == toCashAccountId) return
        val fromCurrency = cashAccountId?.let { db.cash().cashAccount(it)?.currency_code }
        val toCurrency = toCashAccountId?.let { db.cash().cashAccount(it)?.currency_code }
        val hasStated = draft.statedAccountAmount != null || draft.statedRate != null
        val updatedBase = if (draft.type == BillType.TRANSFER) {
            val nextCurrency = if (draft.cashAccountId == null && fromCurrency != null) fromCurrency else draft.currencyCode
            val effectiveFrom = fromCurrency ?: nextCurrency
            val (nextToMinor, nextRate) = if (!hasStated) {
                draft.toAmountMinor to draft.rate
            } else {
                val crossing = fromCurrency != null && toCurrency != null && effectiveFrom != toCurrency
                val compatible = draft.statedAccountCurrency == null || draft.statedAccountCurrency == toCurrency
                val statedDec = AiDraftReader.decimalOf(draft.statedAccountAmount)
                when {
                    crossing && compatible && statedDec != null && draft.amountMinor != null ->
                        AiDraftReader.minorOf(statedDec, toCurrency!!) to null
                    crossing && compatible && draft.statedRate != null ->
                        null to draft.statedRate!!.toBigDecimalOrNull()
                    else -> null to null
                }
            }
            draft.copy(
                currencyCode = nextCurrency,
                cashAccountId = cashAccountId,
                toCashAccountId = toCashAccountId,
                toAmountMinor = nextToMinor,
                rate = nextRate,
            )
        } else {
            val (nextAccountMinor, nextRate) = if (!hasStated) {
                draft.accountAmountMinor to draft.rate
            } else {
                val crossing = fromCurrency != null && fromCurrency != draft.currencyCode
                val compatible = draft.statedAccountCurrency == null || draft.statedAccountCurrency == fromCurrency
                val statedDec = AiDraftReader.decimalOf(draft.statedAccountAmount)
                when {
                    crossing && compatible && statedDec != null && draft.amountMinor != null ->
                        AiDraftReader.minorOf(statedDec, fromCurrency!!) to null
                    crossing && compatible && draft.statedRate != null ->
                        null to draft.statedRate!!.toBigDecimalOrNull()
                    else -> null to null
                }
            }
            draft.copy(
                cashAccountId = cashAccountId,
                toCashAccountId = toCashAccountId,
                accountAmountMinor = nextAccountMinor,
                rate = nextRate,
            )
        }
        val flags = if (updatedBase.needsAccountPick) updatedBase.flags + AiDraftFlag.ACCOUNT
            else updatedBase.flags - AiDraftFlag.ACCOUNT
        val updated = updatedBase.copy(flags = flags)
        dao.setDraftContent(
            cardId,
            AiConversations.encodeDraft(updated, clock.zone, repeatCleared = AiConversations.isRepeatCleared(card.payload)),
            card.images,
        )
    }

    override suspend fun matchBill(cardId: Long, draft: AiBillDraft, images: List<BillImage>?) {
        val card = dao.draft(cardId) ?: return
        if (card.state != AiDraftState.CONFIRMED.name) return
        // A saved card holds no pins (its bill holds its pictures), so its pictures change without pinning.
        dao.setDraftContent(cardId, AiConversations.encodeDraft(draft, clock.zone),
            images?.let(AiConversations::encodeImages) ?: card.images)
    }

    override suspend fun deleteConversation(id: Long) {
        val held = dao.pendingDraftsIn(listOf(id)).flatMap { AiConversations.decodeImages(it.images) }.map { it.key }
        dao.deleteConversation(id)
        pins.release(held)
    }

    override suspend fun clearConversations() {
        val held = dao.pendingDrafts().flatMap { AiConversations.decodeImages(it.images) }.map { it.key }
        dao.clearConversations()
        dao.clearUsage()
        pins.release(held)
    }

    override suspend fun expire() {
        val now = clock.millis()
        val old = dao.conversationsBefore(now - AiRules.KEEP_DAYS * DAY_MS)
        if (old.isNotEmpty()) {
            val held = dao.pendingDraftsIn(old).flatMap { AiConversations.decodeImages(it.images) }.map { it.key }
            old.forEach { dao.deleteConversation(it) }
            pins.release(held)
        }
        dao.deleteUsageBefore(now - USAGE_DAYS * DAY_MS)
    }

    /** Pins the pictures of every waiting draft; run when the app starts, before the library is swept. */
    suspend fun restorePins() {
        pins.pin(dao.pendingDrafts().flatMap { AiConversations.decodeImages(it.images) }.map { it.key })
    }

    /** Forgets every conversation and the usage, for clearing all data. */
    suspend fun clearAll() = withContext(Dispatchers.IO) { chatDb.clearAllTables() }

    private fun AiDraftEntity.card(): AiDraftCard? = AiConversations.decodeDraft(payload, clock.zone)?.let { draft ->
        AiDraftCard(id, label, draft, AiDraftState.valueOf(state), bill_id, operation_id,
            AiConversations.decodeImages(images), keep_images, recurring_id)
    }

    private fun message(conversationId: Long, kind: AiMessageKind, text: String, at: Long) = AiMessageEntity(
        conversation_id = conversationId, kind = kind.name, text = text, raw = null, reasoning = null, thinking_ms = null,
        input_tokens = null, output_tokens = null, total_tokens = null, cached_tokens = null, calls = 0, problem = null,
        no_drafts = false, confirmed_bills = "[]", created_at_ms = at)

    private suspend fun savedKey(): String? = withContext(Dispatchers.IO) {
        try { keys.read() } catch (_: Exception) { throw AiException(AiProblem.NO_KEY_STORAGE) }
    }

    /** [sentAtMs]: when the user's message was stored; the prompt's Now and the drafts' times follow it. */
    private suspend fun context(sentAtMs: Long): Context {
        val settings = service.observeSettings().first()
        val choices = db.withAccountUse(service.observeChoices().first())
        val hasRecurring = db.recurring().count() > 0
        return Context(settings, service.observeFeatures().first(), choices, db.overview().settings()?.base_currency,
            db.aiHabits(settings), db.tagLastUse(settings, choices),
            Instant.ofEpochMilli(sentAtMs).atZone(clock.zone).toLocalDateTime().withSecond(0).withNano(0), clock.zone,
            hasRecurring)
    }

    /** Everything one request is built from, read once so the prompt and the checks of its reply agree. */
    private class Context(val settings: AiSettings, val features: AiFeatures, val choices: AiChoices, val base: String?,
        val habits: List<AiHabit>, val tagUse: Map<Long, Long>, val now: LocalDateTime, val zone: java.time.ZoneId,
        val hasRecurring: Boolean = false) {
        fun tags(bills: Boolean, queries: Boolean) = AiPrompt.tagOffer(settings, choices.tags, tagUse, bills, queries)
        fun system(english: Boolean, bills: Boolean, queries: Boolean, balances: Boolean, tags: AiTagOffer) =
            AiPrompt.system(settings, choices.categories, choices.accounts, now, base, english, habits, bills, queries, balances,
                tags, zone, recurring = hasRecurring)
        fun queryReader() = AiQueryReader(choices.categories, AiPrompt.sentAccounts(choices.accounts), now.toLocalDate(),
            features.balances, base, choices.tags)
        fun queryRunner(english: Boolean) =
            AiQueryRunner(choices.categories, AiPrompt.sentAccounts(choices.accounts), english, features.balances, choices.tags)
        fun reader(currencyExpected: Boolean, tags: AiTagOffer) = AiDraftReader(settings, choices.categories,
            AiPrompt.sentAccounts(choices.accounts), choices.accounts, now, base, currencyExpected, tags.sent.map { it.id }.toSet(), zone)
    }

    /** Tokens and calls of one round so far. */
    private class Round {
        var calls = 0
        var input: Long? = null
        var output: Long? = null
        var total: Long? = null
        var cached: Long? = null
        var thinkingMs: Long? = null
        fun add(usage: AiUsage?) {
            if (usage == null) return
            fun plus(a: Long?, b: Long?) = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)
            input = plus(input, usage.input); output = plus(output, usage.output)
            total = plus(total, usage.total); cached = plus(cached, usage.cached)
        }
        fun usage() = AiTurnUsage(input, output, total, cached, calls)
    }

    private companion object {
        /** What a bill call made before more queries hears; the drafts wait for the user. */
        const val DRAFTS_MADE = "Drafts made; the user confirms them in the app. Do not make them again."
        const val DAY_MS = 24 * 60 * 60 * 1000L
        /** Usage is shown by month; a little over a year is kept. */
        const val USAGE_DAYS = 400L
    }
}
