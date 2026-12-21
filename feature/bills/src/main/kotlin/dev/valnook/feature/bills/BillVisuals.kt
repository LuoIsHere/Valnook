package dev.valnook.feature.bills

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.valnook.domain.model.Bill
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.BillAccountChoice

/** A signed amount as the list shows it: "−35.00" for money out, "+12.00" for money in. */
fun signedAmount(minor: Long, fractionDigits: Int, out: Boolean): String =
    (if (out) "−" else "+") + DecimalRules.format_display(minor, fractionDigits)

fun plainAmount(minor: Long, fractionDigits: Int): String = DecimalRules.format_display(minor, fractionDigits)

/** Whether a bill takes money out of the user's own accounts in the list's eyes. */
val Bill.isOutflow: Boolean get() = when (type) {
    BillType.EXPENSE -> true
    BillType.TRANSFER -> transferKind == TransferKind.TO_EXTERNAL
    else -> false
}

/** The amount a list row shows, in the account's currency: what the account moved. */
val Bill.shownMinor: Long get() = when {
    type == BillType.TRANSFER && transferKind == TransferKind.FROM_EXTERNAL -> toAmountMinor ?: accountAmountMinor
    type == BillType.TRANSFER -> accountAmountMinor + feeMinor
    else -> accountAmountMinor
}

val Bill.shownFractionDigits: Int get() =
    if (type == BillType.TRANSFER && transferKind == TransferKind.FROM_EXTERNAL) (toCurrency ?: accountCurrency).fraction_digits
    else accountCurrency.fraction_digits

val Bill.shownCurrencyCode: String get() =
    if (type == BillType.TRANSFER && transferKind == TransferKind.FROM_EXTERNAL) (toCurrency ?: accountCurrency).code
    else accountCurrency.code

/**
 * The name of one side of a bill: its sub-account, the outside party, or no account, which is either a deleted one
 * ([deleted]) or none at all.
 */
@Composable internal fun sideName(cashAccountId: Long?, accounts: Map<Long, BillAccountChoice>, external: Boolean,
    counterparty: String, deleted: Boolean = true, showGroup: Boolean = false): String = when {
    external -> counterparty.ifBlank { stringResource(R.string.bill_external_account) }
    cashAccountId == null -> stringResource(if (deleted) R.string.bill_deleted_account else R.string.bill_no_account)
    else -> accounts[cashAccountId]?.let { if (showGroup) it.labelWithGroup() else it.label() }
        ?: stringResource(R.string.bill_deleted_account)
}

/** A transfer as "from → to". */
@Composable internal fun transferTitle(bill: Bill, accounts: Map<Long, BillAccountChoice>, showGroup: Boolean = false): String {
    val from = sideName(bill.cashAccountId, accounts, bill.transferKind == TransferKind.FROM_EXTERNAL, bill.counterparty,
        showGroup = showGroup)
    val to = sideName(bill.toCashAccountId, accounts, bill.transferKind == TransferKind.TO_EXTERNAL, bill.counterparty,
        showGroup = showGroup)
    return "$from → $to"
}
