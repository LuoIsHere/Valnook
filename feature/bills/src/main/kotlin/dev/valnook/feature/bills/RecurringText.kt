package dev.valnook.feature.bills

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.RepeatRule
import dev.valnook.domain.model.RepeatUnit
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

fun formatRecurringTime(timeMinutes: Int): String {
    val h = (timeMinutes / 60).toString().padStart(2, '0')
    val m = (timeMinutes % 60).toString().padStart(2, '0')
    return "$h:$m"
}

fun formatRecurringDate(epochDay: Long, @Suppress("UNUSED_PARAMETER") locale: Locale): String =
    LocalDate.ofEpochDay(epochDay).toString()

@Composable
fun repeatRuleText(rule: RepeatRule, locale: Locale): String {
    val anchor = LocalDate.ofEpochDay(rule.anchorEpochDay)
    val weekday = anchor.dayOfWeek.getDisplayName(
        if (locale.language == "zh") TextStyle.SHORT else TextStyle.FULL,
        locale,
    )
    val monthName = anchor.month.getDisplayName(TextStyle.FULL, locale)
    val monthDay = if (locale.language == "zh") {
        "${anchor.monthValue} 月 ${anchor.dayOfMonth} 日"
    } else {
        "${anchor.month.getDisplayName(TextStyle.SHORT, locale)} ${anchor.dayOfMonth}"
    }
    return when (rule.unit) {
        RepeatUnit.DAY -> if (rule.every == 1) stringResource(R.string.recurring_daily)
        else pluralStringResource(R.plurals.recurring_every_days, rule.every, rule.every)
        RepeatUnit.WEEK -> if (rule.every == 1) stringResource(R.string.recurring_weekly, weekday)
        else pluralStringResource(R.plurals.recurring_every_weeks, rule.every, rule.every, weekday)
        RepeatUnit.MONTH -> when {
            rule.monthEnd && rule.every == 1 -> stringResource(R.string.recurring_monthly_last)
            rule.monthEnd -> pluralStringResource(R.plurals.recurring_every_months_last, rule.every, rule.every)
            rule.every == 1 -> stringResource(R.string.recurring_monthly_day, anchor.dayOfMonth)
            else -> pluralStringResource(R.plurals.recurring_every_months_day, rule.every, rule.every, anchor.dayOfMonth)
        }
        RepeatUnit.YEAR -> when {
            rule.monthEnd && rule.every == 1 -> {
                val label = if (locale.language == "zh") "${anchor.monthValue} 月" else monthName
                stringResource(R.string.recurring_yearly_last, label)
            }
            rule.monthEnd -> {
                val label = if (locale.language == "zh") "${anchor.monthValue} 月" else monthName
                pluralStringResource(R.plurals.recurring_every_years_last, rule.every, rule.every, label)
            }
            rule.every == 1 -> stringResource(R.string.recurring_yearly_day, monthDay)
            else -> pluralStringResource(R.plurals.recurring_every_years_day, rule.every, rule.every, monthDay)
        }
    }
}

@Composable
fun repeatEndText(rule: RepeatRule, locale: Locale): String = when {
    rule.endEpochDay != null -> stringResource(R.string.recurring_end_date, formatRecurringDate(rule.endEpochDay!!, locale))
    rule.endCount != null -> pluralStringResource(R.plurals.recurring_end_count, rule.endCount!!, rule.endCount!!)
    else -> stringResource(R.string.recurring_end_never)
}

@Composable
fun recurringReasonText(
    item: RecurringBill,
    categories: Map<Long, BillCategory>,
    accountCurrencyCode: String?,
    todayEpochDay: Long,
): String {
    val waiting = item.waitingCount(todayEpochDay)
    return when {
        item.state == RecurringState.ENDED -> stringResource(R.string.recurring_state_ended)
        item.state == RecurringState.PAUSED -> when (item.pauseReason) {
            RecurringPauseReason.ACCOUNT_DELETED -> stringResource(R.string.recurring_reason_account_deleted)
            RecurringPauseReason.CATEGORY_DELETED -> {
                val english = LocalConfiguration.current.locales[0].language != "zh"
                val cat = (item.subCategoryId ?: item.categoryId)?.let(categories::get)
                stringResource(R.string.recurring_reason_category_deleted, cat?.name(english).orEmpty())
            }
            RecurringPauseReason.FAILED -> stringResource(R.string.recurring_reason_failed)
            else -> stringResource(R.string.recurring_state_paused)
        }
        waiting > 0 -> pluralStringResource(
            R.plurals.recurring_reason_missing_rate,
            waiting,
            item.currency.code,
            accountCurrencyCode ?: item.currency.code,
            waiting,
        )
        else -> ""
    }
}
