package dev.valnook.feature.bills

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.valnook.designsystem.*
import dev.valnook.domain.model.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import dev.valnook.domain.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class BillDetailState(
    val loaded: Boolean = false,
    val bill: Bill? = null,
    /** An expense's refunds and reimbursements; a refund's or reimbursement's own bill in [parent]. */
    val children: List<Bill> = emptyList(),
    val parent: Bill? = null,
    val categories: Map<Long, BillCategory> = emptyMap(),
    val accounts: Map<Long, BillAccountChoice> = emptyMap(),
    val deleting: Boolean = false,
    val deleted: Boolean = false,
    val error: ErrorCode? = null,
    val images: List<BillImage> = emptyList(),
    /** What the account paid in the base currency, when neither the bill's nor the account's currency is it. */
    val inBase: BillInBase? = null,
    /** The bill's tags (its own bill's, for a refund or reimbursement), in the tags' order. */
    val tags: List<BillTag> = emptyList(),
)

/** [value] in [base], at the rate stored for [day], or at today's rate when [day] is null. */
data class BillInBase(val value: java.math.BigDecimal, val base: Currency, val day: java.time.LocalDate?)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BillDetailViewModel(billId: Long, bills: BillRepository, private val commands: FinancialCommands,
    counter: BillCounter? = null) : ViewModel() {
    private val action = MutableStateFlow(Triple(false, false, null as ErrorCode?))
    private val bill = bills.observeBill(billId)
    private val pictures = bills.observeImages(billId)
    private val related = bill.flatMapLatest { b ->
        when {
            b == null -> flowOf(emptyList<Bill>() to null)
            b.parentId != null -> bills.observeBill(b.parentId!!).map { emptyList<Bill>() to it }
            b.type == BillType.EXPENSE -> bills.observeChildren(b.id).map { it to null }
            else -> flowOf(emptyList<Bill>() to null)
        }
    }
    /**
     * Worked out when shown, never stored: what the account paid, as statistics count it (that day's rate, else
     * today's), but before any refund or reimbursement.
     */
    private val inBase = bill.flatMapLatest { b ->
        if (b == null || counter == null || (b.type != BillType.EXPENSE && b.type != BillType.INCOME)) flowOf(null)
        else counter.observe(listOf(b)).map { counting ->
            val base = counting.base ?: return@map null
            if (b.currency == base || b.accountCurrency == base) return@map null
            counting.rates.on(b.accountCurrency.code, counting.dateOf(b))?.let { rate ->
                BillInBase(java.math.BigDecimal.valueOf(b.accountAmountMinor, b.accountCurrency.fraction_digits)
                    .multiply(rate.rate), base, rate.day)
            }
        }
    }
    val state: StateFlow<BillDetailState> = combine(combine(bill, pictures, inBase) { b, p, x -> Triple(b, p, x) }, related,
        combine(bills.observeCategories(), bills.observeTags(), ::Pair), bills.observeAccountChoices(), action) {
        (b, images, converted), (children, parent), (categories, tags), accounts, (deleting, deleted, error) ->
        BillDetailState(true, b, children, parent, categories.associateBy { it.id }, accounts.associateBy { it.cashAccountId },
            deleting, deleted, error, images, converted, b?.let { billTags(it, tags.associateBy(BillTag::id)) }.orEmpty())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BillDetailState())

    private fun run(command: FinancialCommand, leaves: Boolean) {
        if (action.value.first) return
        action.value = Triple(true, false, null)
        viewModelScope.launch {
            try {
                commands.execute(command)
                action.value = Triple(false, leaves, null)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: DomainException) { action.value = Triple(false, false, error.code) }
            catch (_: Exception) { action.value = Triple(false, false, ErrorCode.FORMAT) }
        }
    }

    /** Deletes the bill, with its refunds and reimbursements; its accounts move back by what it moved them. */
    fun delete() { val b = state.value.bill ?: return; run(DeleteBill(UUID.randomUUID().toString(), b.id, b.revision), leaves = true) }

    /** Undoes one refund or reimbursement of this bill; the money it brought goes back out. */
    fun undo(child: Bill) = run(DeleteBill(UUID.randomUUID().toString(), child.id, child.revision), leaves = false)

    /** Gives up on what is left to be paid back, or takes that back. */
    fun waive(waived: Boolean) {
        val b = state.value.bill ?: return
        run(WaiveReimbursement(UUID.randomUUID().toString(), b.id, b.revision, waived), leaves = false)
    }
}

/** [onTag] opens a tag's page from the bill's tags; null leaves them as they are. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun BillDetailScreen(vm: BillDetailViewModel, onEdit: (Long) -> Unit, onCopy: (Long) -> Unit, onDeleted: () -> Unit,
    onOpen: (Long) -> Unit = {}, onSettle: (Long, BillType) -> Unit = { _, _ -> }, onTag: ((Long) -> Unit)? = null,
    onOpenRecurring: (Long) -> Unit = {}, onMakeRecurring: (Long) -> Unit = {}) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.deleted) { if (state.deleted) onDeleted() }
    if (!state.loaded) { PageLoading(); return }
    val bill = state.bill
    if (bill == null) { if (!state.deleted) PageMessage(stringResource(R.string.bill_unavailable)); return }
    var confirming by remember { mutableStateOf(false) }
    var undoing by remember { mutableStateOf<Bill?>(null) }
    val rows = detailRows(bill, state)
    val title = when {
        bill.type == BillType.TRANSFER -> transferTitle(bill, state.accounts, showGroup = true)
        bill.isSettlement -> stringResource(R.string.bill_settlement_title, stringResource(typeLabel(bill.type)),
            state.parent?.let { billName(it, state.categories) } ?: bill.parentNote.orEmpty())
        else -> categoryName((bill.subCategoryId ?: bill.categoryId)?.let(state.categories::get))
    }
    val owed = bill.reimburseState == ReimburseState.PENDING || bill.reimburseState == ReimburseState.PARTIAL
    // Merge the recurring source row (if any) and tag row inside RecordDetailLayout's single extra slot.
    val recId = bill.recurringId
    val recName = bill.recurringName
    val recIndex = bill.recurringIndex
    val hasSource = recId != null && recName != null && recIndex != null
    val extraSlot: (@Composable () -> Unit)? = if (!hasSource && state.tags.isEmpty()) null else ({
        Column {
            if (hasSource) {
                DetailRow(stringResource(R.string.recurring_title),
                    Modifier.clickable { onOpenRecurring(recId!!) }.testTag("bill-detail-recurring")) {
                    Text(stringResource(R.string.bill_recurring_source, recName!!, recIndex!! + 1),
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            if (state.tags.isNotEmpty()) {
                DetailRow(stringResource(R.string.bill_tags), Modifier.testTag("bill-detail-tags")) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        state.tags.forEach { tag ->
                            TagPill(tag.name, tag.colorKey, Modifier.testTag("bill-detail-tag-${tag.id}"),
                                onClick = onTag?.let { open -> { open(tag.id) } })
                        }
                    }
                }
            }
        }
    })
    RecordDetailLayout(title, rows, extraSlot) {
        if (state.images.isNotEmpty()) BillImageStrip(state.images.map { it.key }, Modifier.fillMaxWidth())
        if (state.children.isNotEmpty()) SettlementList(state.children, state, onOpen) { undoing = it }
        ErrorMessage(state.error?.name)
        if (bill.isSettlement) {
            bill.parentId?.let { parentId ->
                SecondaryButton(stringResource(R.string.bill_open_parent), { onOpen(parentId) }, Modifier.fillMaxWidth().testTag("bill-open-parent"))
            }
            DangerButton(stringResource(R.string.bill_undo), { confirming = true }, Modifier.fillMaxWidth().testTag("bill-delete"), enabled = !state.deleting)
        } else {
            SecondaryButton(stringResource(R.string.bill_edit), { onEdit(bill.id) }, Modifier.fillMaxWidth().testTag("bill-edit"))
            if (bill.type == BillType.EXPENSE && bill.remainingMinor > 0) {
                SecondaryButton(stringResource(R.string.bill_refund), { onSettle(bill.id, BillType.REFUND) }, Modifier.fillMaxWidth().testTag("bill-refund"))
                if (owed) SecondaryButton(stringResource(R.string.bill_reimbursement), { onSettle(bill.id, BillType.REIMBURSEMENT) },
                    Modifier.fillMaxWidth().testTag("bill-reimburse"))
            }
            if (owed) SecondaryButton(stringResource(R.string.bill_waive), { vm.waive(true) }, Modifier.fillMaxWidth().testTag("bill-waive"),
                enabled = !state.deleting)
            if (bill.reimburseState == ReimburseState.WAIVED) SecondaryButton(stringResource(R.string.bill_unwaive), { vm.waive(false) },
                Modifier.fillMaxWidth().testTag("bill-unwaive"), enabled = !state.deleting)
            SecondaryButton(stringResource(R.string.bill_copy), { onCopy(bill.id) }, Modifier.fillMaxWidth().testTag("bill-copy"))
            if (bill.recurringId == null) {
                SecondaryButton(stringResource(R.string.bill_make_recurring), { onMakeRecurring(bill.id) },
                    Modifier.fillMaxWidth().testTag("bill-make-recurring"))
            }
            DangerButton(stringResource(R.string.bill_delete), { confirming = true }, Modifier.fillMaxWidth().testTag("bill-delete"),
                enabled = !state.deleting)
        }
    }
    if (confirming) ValnookDialog({ confirming = false },
        confirmButton = { TextButton({ confirming = false; vm.delete() }, Modifier.testTag("bill-delete-confirm")) {
            Text(stringResource(if (bill.isSettlement) R.string.bill_undo else R.string.bill_delete)) } },
        dismissButton = { TextButton({ confirming = false }) { Text(stringResource(R.string.bill_cancel)) } },
        title = { Text(stringResource(if (bill.isSettlement) R.string.bill_undo_title else R.string.bill_delete_title)) },
        text = { Text(when {
            bill.isSettlement -> stringResource(R.string.bill_undo_message)
            state.children.isNotEmpty() && bill.recurringId != null ->
                pluralStringResource(R.plurals.bill_delete_recurring_with_children, state.children.size, state.children.size)
            state.children.isNotEmpty() ->
                pluralStringResource(R.plurals.bill_delete_with_children, state.children.size, state.children.size)
            bill.recurringId != null -> stringResource(R.string.bill_delete_recurring_message)
            else -> stringResource(R.string.bill_delete_message)
        }) })
    undoing?.let { child ->
        ValnookDialog({ undoing = null },
            confirmButton = { TextButton({ undoing = null; vm.undo(child) }, Modifier.testTag("bill-undo-confirm")) {
                Text(stringResource(R.string.bill_undo)) } },
            dismissButton = { TextButton({ undoing = null }) { Text(stringResource(R.string.bill_cancel)) } },
            title = { Text(stringResource(R.string.bill_undo_title)) },
            text = { Text(stringResource(R.string.bill_undo_message)) })
    }
}

/** A bill's own name as the bills page shows it: its note, else "category-subcategory". */
@Composable internal fun billName(bill: Bill, categories: Map<Long, BillCategory>): String {
    bill.note.takeIf { it.isNotBlank() }?.let { return it }
    val category = bill.categoryId?.let(categories::get)
    val sub = bill.subCategoryId?.let(categories::get)
    return if (category != null && sub != null) categoryName(category) + "-" + categoryName(sub) else categoryName(sub ?: category)
}

/** The refunds and reimbursements of an expense: each opens on a tap and can be undone. */
@Composable private fun SettlementList(children: List<Bill>, state: BillDetailState, onOpen: (Long) -> Unit, onUndo: (Bill) -> Unit) {
    val colors = MaterialTheme.colorScheme
    GlassCard(Modifier.testTag("bill-settlements")) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(stringResource(R.string.bill_settlements), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleSmall)
            val ledgerZone = dev.valnook.designsystem.LocalLedgerZone.current
            children.forEachIndexed { index, child ->
                val time = Instant.ofEpochMilli(child.occurredAtMs).atZone(ledgerZone)
                Row(Modifier.fillMaxWidth().clickable { onOpen(child.id) }.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                    .testTag("bill-settlement-${child.id}"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(typeLabel(child.type)) + " " + plainAmount(child.amountMinor, child.currency.fraction_digits) +
                            " " + child.currency.code,
                            color = LocalTagPalette.current.positive.content)
                        Text(listOf(time.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE) + " " + time.toLocalTime().format(rememberClockFormatter()),
                            sideName(child.cashAccountId, state.accounts, false, "", child.accountDeleted, showGroup = true)).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    TextButton({ onUndo(child) }, Modifier.testTag("bill-undo-${child.id}"), enabled = !state.deleting) {
                        Text(stringResource(R.string.bill_undo), color = colors.error) }
                }
                if (index < children.lastIndex) FormDivider()
            }
        }
    }
}

@Composable private fun detailRows(bill: Bill, state: BillDetailState): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    val time = Instant.ofEpochMilli(bill.occurredAtMs).atZone(dev.valnook.designsystem.LocalLedgerZone.current)
    val money = { minor: Long, currency: Currency -> "${plainAmount(minor, currency.fraction_digits)} ${currency.code}" }
    rows += stringResource(R.string.bill_type) to stringResource(typeLabel(bill.type))
    if (bill.isSettlement) {
        state.parent?.let { rows += stringResource(R.string.bill_parent) to billName(it, state.categories) }
        rows += stringResource(R.string.bill_amount) to money(bill.amountMinor, bill.currency)
        rows += stringResource(R.string.bill_settle_account) to sideName(bill.cashAccountId, state.accounts, false, "", bill.accountDeleted,
            showGroup = true)
    } else if (bill.type == BillType.TRANSFER) {
        val from = sideName(bill.cashAccountId, state.accounts, bill.transferKind == TransferKind.FROM_EXTERNAL, bill.counterparty,
            showGroup = true)
        val to = sideName(bill.toCashAccountId, state.accounts, bill.transferKind == TransferKind.TO_EXTERNAL, bill.counterparty,
            showGroup = true)
        rows += stringResource(R.string.bill_transfer_from) to from
        rows += stringResource(R.string.bill_transfer_to) to to
        if (bill.transferKind == TransferKind.FROM_EXTERNAL) rows += stringResource(R.string.bill_amount) to money(bill.toAmountMinor ?: bill.amountMinor, bill.toCurrency ?: bill.currency)
        else {
            rows += stringResource(R.string.bill_transfer_out_amount) to money(bill.amountMinor, bill.accountCurrency)
            val received = bill.toAmountMinor
            val receivedCurrency = bill.toCurrency
            if (bill.transferKind == TransferKind.INTERNAL && receivedCurrency != null && received != null)
                rows += stringResource(R.string.bill_transfer_in_amount) to money(received, receivedCurrency)
            // A negative fee (a discount on the transfer) reads with the keypad's minus.
            if (bill.feeMinor != 0L) rows += stringResource(R.string.bill_fee) to
                ((if (bill.feeMinor < 0) "−" else "") + money(kotlin.math.abs(bill.feeMinor), bill.accountCurrency))
        }
    } else {
        rows += stringResource(R.string.bill_amount) to money(bill.amountMinor, bill.currency)
        if (bill.discountMinor > 0) {
            rows += stringResource(R.string.bill_discount) to money(bill.discountMinor, bill.currency)
            rows += stringResource(R.string.bill_paid) to money(bill.paidMinor, bill.currency)
        }
        rows += stringResource(R.string.bill_account) to sideName(bill.cashAccountId, state.accounts, false, "", bill.accountDeleted,
            showGroup = true)
        val category = bill.categoryId?.let(state.categories::get)
        val sub = bill.subCategoryId?.let(state.categories::get)
        rows += stringResource(R.string.bill_category) to (categoryName(category) + (sub?.let { " › " + categoryName(it) } ?: ""))
        rows += stringResource(R.string.bill_count_in_stats) to stringResource(when {
            bill.countInStats -> R.string.bill_yes
            // Not marked to count, but paying it back was given up: what was not paid back is the user's own.
            bill.counted -> R.string.bill_counted_unpaid_part
            else -> R.string.bill_no
        })
        if (bill.type == BillType.EXPENSE) {
            if (bill.refundedMinor > 0) rows += stringResource(R.string.bill_refunded) to money(bill.refundedMinor, bill.currency)
            if (bill.reimbursable) {
                rows += stringResource(R.string.bill_reimbursable) to stringResource(when (bill.reimburseState) {
                    ReimburseState.PARTIAL -> R.string.bill_state_partial
                    ReimburseState.DONE -> R.string.bill_state_done
                    ReimburseState.WAIVED -> R.string.bill_state_waived
                    else -> R.string.bill_state_pending
                })
                if (bill.counterparty.isNotBlank()) rows += stringResource(R.string.bill_payer) to bill.counterparty
                rows += stringResource(R.string.bill_reimbursed) to money(bill.reimbursedMinor, bill.currency)
            }
            // Reimbursements that went beyond what it paid leave nothing, and say by how much they went beyond.
            if (bill.refundedMinor + bill.reimbursedMinor > 0) rows += if (bill.reimbursedBeyondMinor > 0)
                stringResource(R.string.bill_beyond) to money(bill.reimbursedBeyondMinor, bill.currency)
                else stringResource(R.string.bill_left) to money(bill.remainingMinor, bill.currency)
        }
    }
    val crossed = bill.rateSource != BillRateSource.SAME
    if (crossed) {
        val pairTo = if (bill.type == BillType.TRANSFER) bill.toCurrency ?: bill.accountCurrency else bill.accountCurrency
        val pairFrom = if (bill.type == BillType.TRANSFER) bill.accountCurrency else bill.currency
        rows += stringResource(R.string.bill_rate) to "1 ${pairFrom.code} = ${shortRate(bill.rate)} ${pairTo.code}" +
            rateSourceLabel(bill.rateSource)?.let { " · $it" }.orEmpty()
        if (bill.type != BillType.TRANSFER) rows += stringResource(R.string.bill_account_amount, bill.accountCurrency.code) to
            money(bill.accountAmountMinor, bill.accountCurrency)
    }
    state.inBase?.let { converted ->
        val digits = converted.base.fraction_digits
        val minor = converted.value.movePointRight(digits).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
        val source = converted.day?.let { stringResource(R.string.bill_in_base_day, it.format(DateTimeFormatter.ofPattern("MM-dd"))) }
            ?: stringResource(R.string.bill_in_base_today)
        rows += stringResource(R.string.bill_in_base, converted.base.code) to "${money(minor, converted.base)} · $source"
    }
    rows += stringResource(R.string.bill_time) to time.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE) + " " +
        time.toLocalTime().format(rememberClockFormatter())
    rows += stringResource(R.string.bill_note) to bill.note.ifBlank { stringResource(R.string.bill_no_note) }
    return rows
}
