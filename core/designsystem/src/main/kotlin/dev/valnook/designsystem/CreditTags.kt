package dev.valnook.designsystem

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.valnook.core.designsystem.R
import dev.valnook.domain.calculation.CreditCycle
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What a credit account's balance means: owed below zero, a credit balance above it, nothing owed at zero. */
@Composable fun creditBalanceText(balanceMinor: Long): String = stringResource(when {
    balanceMinor < 0 -> R.string.credit_owed
    balanceMinor > 0 -> R.string.credit_overpaid
    else -> R.string.credit_no_debt
})

/** [creditBalanceText] as a tag, red when owed and green for a credit balance. */
@Composable fun CreditBalanceTag(balanceMinor: Long, modifier: Modifier = Modifier) =
    StatusTag(creditBalanceText(balanceMinor), when {
        balanceMinor < 0 -> TagTone.NEGATIVE
        balanceMinor > 0 -> TagTone.POSITIVE
        else -> TagTone.NEUTRAL
    }, modifier)

/** The next statement date, or the payment due date when [dueNext]: today, or in so many days. */
@Composable fun creditBillingText(daysRemaining: Long, dueNext: Boolean): String {
    val days = daysRemaining.toInt()
    return when {
        days == 0 && dueNext -> stringResource(R.string.credit_due_today)
        days == 0 -> stringResource(R.string.credit_statement_today)
        dueNext -> pluralStringResource(R.plurals.credit_due_in, days, days)
        else -> pluralStringResource(R.plurals.credit_statement_in, days, days)
    }
}

/** A billing cycle's days, "11/13–12/12", with the years when the cycle is not in [today]'s year. */
fun cycleRangeLabel(cycle: CreditCycle, locale: Locale, today: LocalDate = LocalDate.now()): String {
    val skeleton = if (cycle.start.year == today.year && cycle.end.year == today.year) "Md" else "yMd"
    val format = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
    return "${cycle.start.format(format)}–${cycle.end.format(format)}"
}
