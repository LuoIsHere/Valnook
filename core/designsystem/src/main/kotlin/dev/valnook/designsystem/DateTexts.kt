package dev.valnook.designsystem

import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Dates as the app shows them in short form. New screens format dates here instead of building their own
 * formatters, so one place decides how a date reads and later ports have one file to replace.
 */

/** "10月3日" or "Oct 3": the day [atMs] falls on in [zone], month and day in the words and order of [locale]. */
fun shortDateText(atMs: Long, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String =
    monthDayText(dayOf(atMs, zone), locale, bestMonthDay(locale))

/**
 * The same text for a calendar day counted from 1970-01-01, such as a market's trading day. A day has no time zone:
 * the 11th is shown as the 11th wherever the device is.
 */
fun shortDayText(epochDay: Long, locale: Locale): String =
    monthDayText(LocalDate.ofEpochDay(epochDay), locale, bestMonthDay(locale))

/**
 * Two calendar days as a range reads: month and day, with the years as well when the range crosses one, so a year
 * back from October does not read "Oct 3 to Oct 2".
 */
fun dayRangeTexts(first: Long, last: Long, locale: Locale): Pair<String, String> {
    val from = LocalDate.ofEpochDay(first)
    val to = LocalDate.ofEpochDay(last)
    val pattern = rangePattern(from, to, locale)
    return monthDayText(from, locale, pattern) to monthDayText(to, locale, pattern)
}

/**
 * How any moment from [firstMs] to [lastMs] reads, such as the dates on one chart: by the same rule as
 * [dayRangeTexts], so when the range crosses a year every date names its year, not only the ends.
 */
fun rangeDateText(firstMs: Long, lastMs: Long, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): (Long) -> String {
    val pattern = rangePattern(dayOf(firstMs, zone), dayOf(lastMs, zone), locale)
    return { atMs -> monthDayText(dayOf(atMs, zone), locale, pattern) }
}

private fun rangePattern(from: LocalDate, to: LocalDate, locale: Locale): String =
    if (from.year == to.year) bestMonthDay(locale) else DateFormat.getBestDateTimePattern(locale, "yMMMd")

/** The calendar day [atMs] falls on in [zone]. */
internal fun dayOf(atMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()

/** [pattern] comes from the system's best pattern for the locale; a parameter so JVM tests can pass one. */
internal fun monthDayText(date: LocalDate, locale: Locale, pattern: String): String =
    date.format(DateTimeFormatter.ofPattern(pattern, locale))

private fun bestMonthDay(locale: Locale): String = DateFormat.getBestDateTimePattern(locale, "MMMd")
