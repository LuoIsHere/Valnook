package dev.valnook.feature.ai

import dev.valnook.designsystem.SecondaryButton
import dev.valnook.designsystem.PrimaryButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import android.graphics.BitmapFactory
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.GlassSurface
import dev.valnook.designsystem.Space
import dev.valnook.designsystem.BillImageThumb
import dev.valnook.designsystem.BillImageViewer
import dev.valnook.designsystem.CategoryIcon
import dev.valnook.designsystem.ChoicePill
import dev.valnook.designsystem.FaIcon
import dev.valnook.designsystem.FaIcons
import dev.valnook.designsystem.RemovableTagPill
import dev.valnook.designsystem.TagPill
import dev.valnook.designsystem.categoryName
import dev.valnook.domain.ai.AiBillDraft
import dev.valnook.domain.ai.AiDraftCard
import dev.valnook.domain.ai.AiDraftFlag
import dev.valnook.domain.ai.AiDraftState
import dev.valnook.domain.ai.AiRepeatDraft
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillImage
import dev.valnook.domain.model.BillRateSource
import dev.valnook.domain.model.BillTag
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import dev.valnook.domain.model.shortRate
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.BillAccountChoice
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle

/** What a draft card can do; the share page and the chat page each wire their own. */
class AiDraftActions(
    val onConfirm: (AiDraftCard) -> Unit,
    val onEdit: (AiDraftCard) -> Unit,
    val onDiscard: (AiDraftCard) -> Unit,
    val onUndo: (AiDraftCard) -> Unit,
    /** Null where a saved bill cannot be opened (the share page). */
    val onOpenBill: ((Long) -> Unit)?,
    val onKeepImages: (AiDraftCard, Boolean) -> Unit,
    /** Opens the exchange rate settings, for a draft across currencies without a rate. */
    val onRates: (() -> Unit)? = null,
    /** Opens a saved card's bill in the bill page, to change it again; null where that is not offered. */
    val onEditBill: ((AiDraftCard) -> Unit)? = null,
    /** Takes a tag off a waiting card. */
    val onRemoveTag: (AiDraftCard, Long) -> Unit = { _, _ -> },
    /** Picks a candidate account on a waiting card; [isDestination] is true for transfer destination. */
    val onPickAccount: (AiDraftCard, Long, Boolean) -> Unit = { _, _, _ -> },
    /** Removes the repeat rule from a waiting card so it saves only this bill. */
    val onRemoveRepeat: (AiDraftCard) -> Unit = {},
    /** Opens a created recurring bill detail page. */
    val onOpenRecurring: ((Long) -> Unit)? = null,
)

/**
 * One draft: type, amount and currency, category, account, time and note, with what the checks filled in. A waiting
 * draft can be confirmed (or, without an amount, completed in the bill page), edited or discarded; a saved one is
 * changed again in the bill page (unless [billGone]), opens its bill or is taken back.
 */
@Composable
fun AiDraftCardView(card: AiDraftCard, categories: Map<Long, BillCategory>, accounts: Map<Long, BillAccountChoice>,
    busy: Boolean, actions: AiDraftActions, modifier: Modifier = Modifier, money: AiDraftMoney? = null,
    billGone: Boolean = false, thumbnails: Map<String, ByteArray> = emptyMap(), lostPictures: Set<String> = emptySet(),
    tags: Map<Long, BillTag> = emptyMap()) {
    val draft = card.draft
    val colors = MaterialTheme.colorScheme
    val faded = card.state == AiDraftState.DISCARDED || card.state == AiDraftState.REPLACED
    GlassSurface(modifier.fillMaxWidth().testTag("ai-draft-${card.label}-${card.state.name.lowercase()}"),
        RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(Space.md).then(if (faded) Modifier.alpha(0.5f) else Modifier),
            verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            DraftHeadline(draft, categories, accounts, money)
            if (card.state == AiDraftState.PENDING) Conversion(card, money, actions)
            DraftDetails(draft, accounts)
            if (draft.repeat != null) DraftRepeatRow(card, draft.repeat!!, busy, actions)
            if (card.state == AiDraftState.PENDING) AccountCandidates(card, accounts, busy, actions)
            NoteAndTags(card, tags, busy, actions)
            DraftFlags(draft)
            // A discarded or replaced card let its pictures go; the message it came from still shows them.
            if (card.images.isNotEmpty() && (card.state == AiDraftState.PENDING || card.state == AiDraftState.CONFIRMED))
                DraftPictures(card, actions, thumbnails, lostPictures)
            when (card.state) {
                AiDraftState.PENDING -> PendingButtons(card, busy, actions, money?.missingRate == true)
                AiDraftState.CONFIRMED -> {
                    val savedText = when {
                        card.recurringId != null && card.billId != null -> stringResource(R.string.ai_draft_saved_recurring)
                        card.recurringId != null -> stringResource(
                            R.string.ai_draft_saved_recurring_future,
                            draft.occurredAt.toLocalDate().toString(),
                        )
                        else -> stringResource(R.string.ai_draft_saved)
                    }
                    Text(savedText, color = colors.primary, style = MaterialTheme.typography.labelLarge)
                    // On a line of their own, so three buttons never squeeze the words on a narrow screen.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.xs, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically) {
                        val edit = actions.onEditBill
                        if (edit != null && card.billId != null && !billGone) SecondaryButton(stringResource(R.string.ai_draft_edit),
                            { edit(card) }, Modifier.testTag("ai-draft-${card.label}-edit-bill"), enabled = !busy)
                        val open = actions.onOpenBill
                        if (open != null) card.billId?.let { id -> SecondaryButton(stringResource(R.string.ai_chat_view_bill), { open(id) },
                            Modifier.testTag("ai-draft-${card.label}-view")) }
                        val openRecurring = actions.onOpenRecurring
                        if (openRecurring != null && card.billId == null) card.recurringId?.let { id ->
                            SecondaryButton(stringResource(R.string.ai_chat_view_bill), { openRecurring(id) },
                                Modifier.testTag("ai-draft-${card.label}-view-recurring"))
                        }
                        SecondaryButton(stringResource(R.string.ai_draft_undo), { actions.onUndo(card) },
                            Modifier.testTag("ai-draft-${card.label}-undo"), enabled = !busy)
                    }
                }
                AiDraftState.DISCARDED -> Text(stringResource(R.string.ai_draft_discarded), style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant)
                AiDraftState.REPLACED -> Text(stringResource(R.string.ai_draft_replaced), style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant)
            }
        }
    }
}

/**
 * The note and the tags in one wrapping run: short notes keep the tags on their line, long ones push them below, and
 * without a note they have a line of their own. Every tag shows; on a waiting card each can be taken off. Tags deleted
 * since the draft was made are not shown, and are not saved.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteAndTags(card: AiDraftCard, tags: Map<Long, BillTag>, busy: Boolean, actions: AiDraftActions) {
    val draft = card.draft
    val shown = draft.tagIds.mapNotNull(tags::get)
    if (draft.note.isBlank() && shown.isEmpty()) return
    FlowRow(Modifier.fillMaxWidth().testTag("ai-draft-${card.label}-note"), horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs), itemVerticalAlignment = Alignment.CenterVertically) {
        if (draft.note.isNotBlank()) Text(draft.note, style = MaterialTheme.typography.bodyMedium, maxLines = 3,
            overflow = TextOverflow.Ellipsis)
        shown.forEach { tag ->
            val tagModifier = Modifier.testTag("ai-draft-${card.label}-tag-${tag.id}")
            if (card.state == AiDraftState.PENDING && !busy) RemovableTagPill(tag.name, tag.colorKey,
                stringResource(R.string.ai_draft_remove_tag, tag.name), { actions.onRemoveTag(card, tag.id) }, tagModifier,
                Modifier.testTag("ai-draft-${card.label}-tag-${tag.id}-remove"))
            else TagPill(tag.name, tag.colorKey, tagModifier)
        }
    }
}

@Composable
private fun DraftHeadline(draft: AiBillDraft, categories: Map<Long, BillCategory>, accounts: Map<Long, BillAccountChoice>,
    money: AiDraftMoney?) {
    val category = (draft.subCategoryId ?: draft.categoryId)?.let(categories::get)
    val parent = draft.categoryId?.let(categories::get)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        if (draft.type != BillType.TRANSFER && category != null) CategoryIcon(category.iconKey, category.colorKey, size = 32.dp)
        val title = when {
            draft.type == BillType.TRANSFER -> stringResource(R.string.ai_draft_transfer)
            parent == null -> stringResource(R.string.ai_draft_no_category)
            draft.subCategoryId != null && category != null && category.id != parent.id -> categoryName(parent) + " · " + categoryName(category)
            else -> categoryName(parent)
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(amountText(draft, money), style = MaterialTheme.typography.titleMedium, color = when (draft.type) {
            BillType.INCOME -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurface
        })
    }
}

/** "−68.00 CNY", "+100.00 USD", or a dash while the amount is missing; a transfer said by what arrived shows what left. */
@Composable
private fun amountText(draft: AiBillDraft, money: AiDraftMoney?): String {
    if (draft.amountMinor == null && draft.toAmountMinor != null)
        return money?.fromMinor?.let { "≈ " + DecimalRules.format_display(it, money.fromDigits) + " " + money.from }
            ?: "—"
    val minor = draft.amountMinor ?: return "—"
    val digits = runCatching { Currency.of(draft.currencyCode).fraction_digits }.getOrDefault(2)
    val sign = when (draft.type) { BillType.EXPENSE -> "−"; BillType.INCOME -> "+"; else -> "" }
    return "$sign${DecimalRules.format_display(minor - draft.discountMinor, digits)} ${draft.currencyCode}"
}

/**
 * Across currencies: what the account moves at the rate the bill would get, what arrives in a transfer, or that no
 * rate is there yet, with the way to the rate settings.
 */
@Composable
private fun Conversion(card: AiDraftCard, money: AiDraftMoney?, actions: AiDraftActions) {
    val draft = card.draft
    if (money == null) {
        val pendingSide = draft.cashAccountId == null || (draft.type == BillType.TRANSFER && draft.toCashAccountId == null)
        val statedAmount = draft.statedAccountAmount
        val statedCurrency = draft.statedAccountCurrency
        if (pendingSide && statedAmount != null && statedCurrency != null) {
            val formatted = runCatching {
                val cur = Currency.of(statedCurrency)
                val dec = statedAmount.toBigDecimal()
                val minor = dec.setScale(cur.fraction_digits, java.math.RoundingMode.HALF_UP)
                    .movePointRight(cur.fraction_digits).longValueExact()
                "${DecimalRules.format_display(minor, cur.fraction_digits)} $statedCurrency"
            }.getOrDefault("$statedAmount $statedCurrency")
            val res = if (draft.type == BillType.TRANSFER) R.string.ai_draft_received else R.string.ai_draft_charged_given
            Text(
                stringResource(res, formatted),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("ai-draft-${card.label}-converted"),
            )
        }
        return
    }
    if (money.missingRate) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("ai-draft-${card.label}-no-rate")) {
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.errorContainer) {
                Text(stringResource(R.string.ai_draft_no_rate, money.from, money.to),
                    Modifier.padding(horizontal = Space.sm, vertical = 2.dp), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer)
            }
            actions.onRates?.let { open ->
                SecondaryButton(stringResource(R.string.ai_draft_rate_settings), open,
                    Modifier.padding(start = Space.xs).testTag("ai-draft-${card.label}-rates"))
            }
        }
        return
    }
    val to = money.toMinor?.let { DecimalRules.format_display(it, money.toDigits) + " " + money.to } ?: return
    val transfer = draft.type == BillType.TRANSFER
    // An amount that was said is shown as it is; anything worked out at a rate is marked as about, and a rate the
    // user gave says so.
    val text = when {
        transfer && draft.toAmountMinor != null -> stringResource(R.string.ai_draft_received, to)
        draft.accountAmountMinor != null -> stringResource(R.string.ai_draft_charged_given, to)
        money.given && money.source == BillRateSource.ONE_TIME && money.rate != null -> stringResource(
            if (transfer) R.string.ai_draft_received_rate else R.string.ai_draft_charged_rate, "≈ $to", shortRate(money.rate))
        else -> stringResource(if (transfer) R.string.ai_draft_received else R.string.ai_draft_charged, "≈ $to")
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("ai-draft-${card.label}-converted"))
    if (money.given && money.farOff) Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.testTag("ai-draft-${card.label}-rate-far")) {
        Text(stringResource(R.string.ai_draft_rate_far), Modifier.padding(horizontal = Space.sm, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onTertiaryContainer)
    }
}

@Composable
private fun DraftDetails(draft: AiBillDraft, accounts: Map<Long, BillAccountChoice>) {
    val locale = LocalConfiguration.current.locales[0]
    val none = stringResource(R.string.ai_draft_no_account)
    val outside = stringResource(R.string.ai_draft_outside)
    val account = if (draft.type == BillType.TRANSFER) {
        val from = draft.cashAccountId?.let(accounts::get)?.labelWithGroup() ?: if (draft.toCashAccountId != null) outside else none
        val to = draft.toCashAccountId?.let(accounts::get)?.labelWithGroup() ?: if (draft.cashAccountId != null) outside else none
        "$from → $to"
    } else draft.cashAccountId?.let(accounts::get)?.labelWithGroup() ?: none
    val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
    val localTime = draft.occurredAtMs?.let { java.time.Instant.ofEpochMilli(it).atZone(ledgerZone).toLocalDateTime() }
        ?: draft.occurredAt
    val time = localTime.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale))
    // The currency paid, by name and code, first: a share's currency is read off it and worth checking.
    val currency = runCatching { Currency.of(draft.currencyCode) }.getOrNull()
        ?.let { "${it.display_name(locale.language)} ${it.code}" } ?: draft.currencyCode
    val extras = buildList {
        if (draft.type != BillType.TRANSFER) add(currency)
        add(account)
        add(time)
        if (draft.discountMinor > 0) add(stringResource(R.string.ai_draft_discount, DecimalRules.format_display(
            draft.discountMinor, runCatching { Currency.of(draft.currencyCode).fraction_digits }.getOrDefault(2))))
        if (draft.reimbursable) add(stringResource(R.string.ai_draft_reimbursable) +
            draft.counterparty.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty())
        else if (draft.type == BillType.TRANSFER && draft.counterparty.isNotBlank()) add(draft.counterparty)
    }
    Text(extras.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("ai-draft-details"))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountCandidates(card: AiDraftCard, accounts: Map<Long, BillAccountChoice>, busy: Boolean, actions: AiDraftActions) {
    val draft = card.draft
    val fromOptions = draft.accountCandidates.mapNotNull(accounts::get)
    val toOptions = if (draft.type == BillType.TRANSFER) draft.toAccountCandidates.mapNotNull(accounts::get) else emptyList()
    val showFrom = fromOptions.size >= 2
    val showTo = toOptions.size >= 2
    if (!showFrom && !showTo) return
    val transferLabels = draft.type == BillType.TRANSFER
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        if (showFrom) {
            CandidateGroup(
                card = card,
                title = stringResource(if (transferLabels) R.string.ai_draft_pick_from_account else R.string.ai_draft_pick_account),
                options = fromOptions,
                selectedId = draft.cashAccountId,
                isDestination = false,
                busy = busy,
                actions = actions,
            )
        }
        if (showTo) {
            CandidateGroup(
                card = card,
                title = stringResource(R.string.ai_draft_pick_to_account),
                options = toOptions,
                selectedId = draft.toCashAccountId,
                isDestination = true,
                busy = busy,
                actions = actions,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CandidateGroup(card: AiDraftCard, title: String, options: List<BillAccountChoice>,
    selectedId: Long?, isDestination: Boolean, busy: Boolean, actions: AiDraftActions) {
    val sameGroup = options.map { it.groupId }.distinct().size == 1
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            options.forEach { choice ->
                val tag = if (isDestination) "ai-draft-pick-to-account-${card.id}-${choice.cashAccountId}"
                    else "ai-draft-pick-account-${card.id}-${choice.cashAccountId}"
                ChoicePill(
                    text = if (sameGroup) choice.label() else choice.labelWithGroup(),
                    selected = choice.cashAccountId == selectedId,
                    onClick = { if (!busy) actions.onPickAccount(card, choice.cashAccountId, isDestination) },
                    modifier = Modifier.testTag(tag),
                )
            }
        }
    }
}

@Composable
private fun DraftRepeatRow(card: AiDraftCard, repeat: AiRepeatDraft, busy: Boolean, actions: AiDraftActions) {
    val locale = LocalConfiguration.current.locales[0]
    val zone = dev.valnook.designsystem.LocalLedgerZone.current
    val localTime = card.draft.occurredAtMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() }
        ?: card.draft.occurredAt
    val anchor = localTime.toLocalDate()
    val rule = RepeatRule(repeat.unit, repeat.every, anchor.toEpochDay(), repeat.monthEnd,
        localTime.hour * 60 + localTime.minute, repeat.endEpochDay, repeat.endCount)
    val nowMs = System.currentTimeMillis()
    val occurredMs = card.draft.occurredAtMs ?: localTime.atZone(zone).toInstant().toEpochMilli()
    val nextOcc = RecurringSchedule.occurrenceAt(rule, if (occurredMs > nowMs) 0 else 1)
    val label = stringResource(R.string.ai_draft_repeat, aiRepeatRuleText(repeat, anchor, locale))
    val nextText = nextOcc?.let { stringResource(R.string.ai_draft_repeat_next, LocalDate.ofEpochDay(it.epochDay).toString()) }
    Row(Modifier.fillMaxWidth().testTag("ai-draft-${card.label}-repeat"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
        FaIcon(FaIcons.repeat, null, Modifier.size(12.dp), MaterialTheme.colorScheme.primary)
        Text(listOfNotNull(label, nextText).joinToString(" · "), Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (card.state == AiDraftState.PENDING && !busy) {
            IconButton(onClick = { actions.onRemoveRepeat(card) },
                modifier = Modifier.size(28.dp).testTag("ai-draft-${card.label}-repeat-remove")) {
                FaIcon(FaIcons.xmark,
                    contentDescription = stringResource(R.string.ai_draft_repeat_remove),
                    modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun aiRepeatRuleText(repeat: AiRepeatDraft, anchor: java.time.LocalDate, locale: java.util.Locale): String {
    val zh = locale.language == "zh"
    val weekday = anchor.dayOfWeek.getDisplayName(if (zh) TextStyle.SHORT else TextStyle.FULL, locale)
    val monthLabel = if (zh) "${anchor.monthValue} 月" else anchor.month.getDisplayName(TextStyle.FULL, locale)
    val monthDay = if (zh) "${anchor.monthValue} 月 ${anchor.dayOfMonth} 日"
        else "${anchor.month.getDisplayName(TextStyle.SHORT, locale)} ${anchor.dayOfMonth}"
    val base = when (repeat.unit) {
        RepeatUnit.DAY -> if (repeat.every == 1) stringResource(R.string.ai_repeat_daily)
            else pluralStringResource(R.plurals.ai_repeat_every_days, repeat.every, repeat.every)
        RepeatUnit.WEEK -> if (repeat.every == 1) stringResource(R.string.ai_repeat_weekly, weekday)
            else pluralStringResource(R.plurals.ai_repeat_every_weeks, repeat.every, repeat.every, weekday)
        RepeatUnit.MONTH -> when {
            repeat.monthEnd && repeat.every == 1 -> stringResource(R.string.ai_repeat_monthly_last)
            repeat.monthEnd -> pluralStringResource(R.plurals.ai_repeat_every_months_last, repeat.every, repeat.every)
            repeat.every == 1 -> stringResource(R.string.ai_repeat_monthly_day, anchor.dayOfMonth)
            else -> pluralStringResource(R.plurals.ai_repeat_every_months_day, repeat.every, repeat.every, anchor.dayOfMonth)
        }
        RepeatUnit.YEAR -> when {
            repeat.monthEnd && repeat.every == 1 -> stringResource(R.string.ai_repeat_yearly_last, monthLabel)
            repeat.monthEnd -> pluralStringResource(R.plurals.ai_repeat_every_years_last, repeat.every, repeat.every, monthLabel)
            repeat.every == 1 -> stringResource(R.string.ai_repeat_yearly_day, monthDay)
            else -> pluralStringResource(R.plurals.ai_repeat_every_years_day, repeat.every, repeat.every, monthDay)
        }
    }
    val end = when {
        repeat.endEpochDay != null -> stringResource(R.string.ai_repeat_until, LocalDate.ofEpochDay(repeat.endEpochDay!!).toString())
        repeat.endCount != null -> pluralStringResource(R.plurals.ai_repeat_count, repeat.endCount!!, repeat.endCount!!)
        else -> null
    }
    return listOfNotNull(base, end).joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DraftFlags(draft: AiBillDraft) {
    if (draft.flags.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        listOf(AiDraftFlag.AMOUNT, AiDraftFlag.CURRENCY, AiDraftFlag.CATEGORY, AiDraftFlag.ACCOUNT,
            AiDraftFlag.TIME, AiDraftFlag.REPEAT, AiDraftFlag.REPEAT_EARLY)
            .filter { it in draft.flags }.forEach { flag ->
            Surface(shape = RoundedCornerShape(8.dp), color = if (flag == AiDraftFlag.AMOUNT) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.testTag("ai-draft-flag-${flag.name.lowercase()}")) {
                Text(stringResource(when (flag) {
                    AiDraftFlag.AMOUNT -> R.string.ai_draft_flag_amount
                    AiDraftFlag.CATEGORY -> R.string.ai_draft_flag_category
                    AiDraftFlag.ACCOUNT -> R.string.ai_draft_flag_account
                    AiDraftFlag.TIME -> R.string.ai_draft_flag_time
                    AiDraftFlag.CURRENCY -> R.string.ai_draft_flag_currency
                    AiDraftFlag.REPEAT -> R.string.ai_draft_flag_repeat
                    AiDraftFlag.REPEAT_EARLY -> R.string.ai_draft_flag_repeat_early
                }), Modifier.padding(horizontal = Space.sm, vertical = 2.dp), style = MaterialTheme.typography.labelSmall,
                    color = if (flag == AiDraftFlag.AMOUNT) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onTertiaryContainer)
            }
        }
    }
}

/**
 * A card's pictures. Those still on the device show as on a bill and open full size; those let go (saved without
 * them, or gone since) show the conversation's small copy, marked as not saved, and do not open.
 */
@Composable
private fun DraftPictures(card: AiDraftCard, actions: AiDraftActions, thumbnails: Map<String, ByteArray>,
    lostPictures: Set<String>) {
    var viewing by remember { mutableStateOf<Int?>(null) }
    val dropped = if (card.state == AiDraftState.CONFIRMED && !card.keepImages) card.images.map(BillImage::key).toSet()
        else card.images.map(BillImage::key).filter { it in lostPictures }.toSet()
    val kept = card.images.map(BillImage::key).filter { it !in dropped }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
        itemsIndexed(kept) { index, key -> BillImageThumb(key, 56.dp, { viewing = index }) }
        items(dropped.toList()) { key -> DroppedPicture(thumbnails[key]) }
    }
    if (dropped.isNotEmpty()) Text(stringResource(R.string.ai_draft_images_dropped), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("ai-draft-${card.label}-images-dropped"))
    // With every picture let go there is nothing left to keep.
    if (card.state == AiDraftState.PENDING) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(card.keepImages && kept.isNotEmpty(), { actions.onKeepImages(card, it) },
            Modifier.testTag("ai-draft-${card.label}-keep-images"), enabled = kept.isNotEmpty())
        Text(stringResource(R.string.ai_draft_keep_images), style = MaterialTheme.typography.bodyMedium,
            color = if (kept.isNotEmpty()) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
    }
    // Under the label: a checkbox takes a 48dp touch target, its label starts there.
    if (card.state == AiDraftState.PENDING && kept.isNotEmpty()) Text(stringResource(R.string.ai_draft_keep_images_hint),
        Modifier.padding(start = 48.dp).testTag("ai-draft-${card.label}-keep-images-hint"),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    viewing?.let { BillImageViewer(kept, it) { viewing = null } }
}

/** A picture not kept: the conversation's small copy, or a plain tile when there is none. */
@Composable
private fun DroppedPicture(bytes: ByteArray?) {
    val image = remember(bytes) {
        bytes?.takeIf { it.isNotEmpty() }?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .testTag("ai-draft-picture-dropped")) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun PendingButtons(card: AiDraftCard, busy: Boolean, actions: AiDraftActions, missingRate: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.xs, Alignment.End),
        verticalAlignment = Alignment.CenterVertically) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        SecondaryButton(stringResource(R.string.ai_draft_discard), { actions.onDiscard(card) },
            Modifier.testTag("ai-draft-${card.label}-discard"), enabled = !busy)
        SecondaryButton(stringResource(R.string.ai_draft_edit), { actions.onEdit(card) },
            Modifier.testTag("ai-draft-${card.label}-edit"), enabled = !busy)
        val missing = !card.draft.hasAmount
        val needsAccount = card.draft.needsAccountPick
        // Without an amount or a rate the bill page finishes it; a rate typed there is for this bill only.
        PrimaryButton(stringResource(when {
            missing -> R.string.ai_draft_add_amount
            missingRate -> R.string.ai_draft_add_rate
            else -> R.string.ai_draft_confirm
        }), { if (missing || missingRate) actions.onEdit(card) else actions.onConfirm(card) },
            Modifier.testTag("ai-draft-${card.label}-confirm"), enabled = !busy && (missing || missingRate || !needsAccount))
    }
}
