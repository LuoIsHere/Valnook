package dev.valnook.feature.bills

import dev.valnook.domain.repository.BillAccountChoice
import java.util.Locale

/**
 * The note a transfer to a credit card gets while it has none, in the app's language (the process locale follows the
 * language chosen in the app). Kept in code rather than a string resource because forms are also filled where there is
 * no screen to read one from: a draft saved straight from an AI reply.
 */
internal fun creditRepaymentNote(locale: Locale = Locale.getDefault()): String =
    if (locale.language == "zh") "信用卡还款" else "Credit card repayment"

/**
 * Writes [creditRepaymentNote] into an empty note while this form is a transfer to a credit card, and once it no longer
 * is (another receiving account, or another tab) takes that note out again if it still reads as written. A note the
 * user wrote or changed, or one the bill already had when an edit began, is left alone.
 */
internal fun BillForm.withRepaymentNote(accounts: List<BillAccountChoice>): BillForm {
    val credit = tab == BillTab.TRANSFER && !toExternal &&
        accounts.firstOrNull { it.cashAccountId == toCashAccountId }?.isCredit == true
    return when {
        credit && autoNote == null && note.isEmpty() -> creditRepaymentNote().let { copy(note = it, autoNote = it) }
        !credit && autoNote != null -> copy(note = if (note == autoNote) "" else note, autoNote = null)
        else -> this
    }
}
