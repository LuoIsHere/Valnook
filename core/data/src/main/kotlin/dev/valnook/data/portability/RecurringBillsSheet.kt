package dev.valnook.data.portability

import dev.valnook.data.database.RecurringBillEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.BillCategoryPresets
import dev.valnook.domain.model.Currency
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.Locale

internal data class RecurringSheetRow(
    val id: Long,
    val name: String,
    val state: String,
    val type: String,
    val amountMinor: Long,
    val currency: Currency,
    val fromAccount: String,
    val toAccount: String,
    val category: String,
    val subcategory: String,
    val counterparty: String,
    val reimbursable: String,
    val counted: String,
    val note: String,
    val tags: String,
    val repeat: String,
    val firstDate: String,
    val time: String,
    val ends: String,
    val recorded: Long,
    val nextDate: String,
    val pauseReason: String,
)

/**
 * Loads recurring bills through Room DAOs (no raw SQLite handle) and formats their display strings for Excel.
 */
internal object RecurringBillsSheet {
    suspend fun load(db: ValnookDatabase, english: Boolean): List<RecurringSheetRow> {
        val deleted = label(english, "已删除的账户", "Deleted account")
        val outside = label(english, "外部账户", "Outside account")
        val noAccount = label(english, "不计入账户", "No account")
        val separator = label(english, "、", ", ")

        val accounts = db.overview().allAccounts().associate { it.id to it.name }
        val cashRows = db.overview().allCash().associateBy { it.id }
        val categories = db.bills().categories().associateBy { it.id }
        val tags = db.recurring().tagNamesByRecurring().groupBy({ it.recurring_id }, { it.name })

        fun accName(cashId: Long?, external: Boolean): String {
            if (external) return outside
            val cash = cashId?.let(cashRows::get) ?: return deleted
            val main = accounts[cash.savings_account_id]
            return if (main == null || main == cash.name) cash.name else "$main · ${cash.name}"
        }

        fun catName(catId: Long?): String {
            val row = catId?.let(categories::get) ?: return ""
            return row.custom_name ?: BillCategoryPresets.name(row.builtin_key, english).orEmpty()
        }

        return db.recurring().all().map { row ->
            val r: RecurringBillEntity = row.recurring
            val transferred = r.type == "TRANSFER"
            val fromAccount = if (!transferred && r.cash_account_id == null) noAccount
            else accName(r.cash_account_id, r.transfer_kind == "FROM_EXTERNAL")
            val toAccount = if (!transferred) ""
            else accName(r.to_cash_account_id, r.transfer_kind == "TO_EXTERNAL")
            val hh = (r.time_minutes / 60).toString().padStart(2, '0')
            val mm = (r.time_minutes % 60).toString().padStart(2, '0')
            RecurringSheetRow(
                id = r.id,
                name = r.name,
                state = stateText(r.state, english),
                type = typeText(r.type, english),
                amountMinor = r.amount_minor,
                currency = Currency.of(r.currency_code),
                fromAccount = fromAccount,
                toAccount = toAccount,
                category = if (transferred) "" else catName(r.category_id),
                subcategory = if (transferred) "" else catName(r.sub_category_id),
                counterparty = r.counterparty,
                reimbursable = if (r.type != "EXPENSE") "" else boolText(r.reimbursable, english),
                counted = if (transferred) "" else boolText(r.count_in_stats, english),
                note = r.note,
                tags = tags[r.id]?.joinToString(separator).orEmpty(),
                repeat = formatRepeat(r.repeat_unit, r.repeat_every, r.anchor_epoch_day, r.month_end, english),
                firstDate = LocalDate.ofEpochDay(r.anchor_epoch_day).toString(),
                time = "$hh:$mm",
                ends = formatEnd(r.end_epoch_day, r.end_count, english),
                recorded = row.recorded_count,
                nextDate = r.next_due_epoch_day?.let { LocalDate.ofEpochDay(it).toString() }.orEmpty(),
                pauseReason = pauseText(r.pause_reason, english),
            )
        }
    }

    fun headers(english: Boolean): List<String> = listOf(
        "ID" to "ID", "名称" to "Name", "状态" to "State", "类型" to "Type",
        "金额" to "Amount", "币种" to "Currency", "账户" to "Account", "转入账户" to "To account",
        "分类" to "Category", "子分类" to "Subcategory", "对方" to "Counterparty",
        "需要报销" to "To be paid back", "计入收支" to "Counted", "备注" to "Note", "标签" to "Tags",
        "重复" to "Repeat", "首次日期" to "First date", "记账时间" to "Time", "结束" to "Ends",
        "已记录笔数" to "Recorded", "下次日期" to "Next date", "暂停原因" to "Pause reason",
    ).map { (zh, en) -> label(english, zh, en) }

    private fun stateText(state: String, english: Boolean): String = when (state) {
        "ACTIVE" -> label(english, "进行中", "Active")
        "PAUSED" -> label(english, "已暂停", "Paused")
        else -> label(english, "已结束", "Ended")
    }

    private fun typeText(type: String, english: Boolean): String = when (type) {
        "EXPENSE" -> label(english, "支出", "Expense")
        "INCOME" -> label(english, "收入", "Income")
        else -> label(english, "转账", "Transfer")
    }

    private fun pauseText(reason: String?, english: Boolean): String = when (reason) {
        "USER" -> label(english, "已暂停", "Paused")
        "ACCOUNT_DELETED" -> label(english, "账户已删除", "Account deleted")
        "CATEGORY_DELETED" -> label(english, "分类已删除", "Category deleted")
        "FAILED" -> label(english, "记账失败", "Failed to record")
        else -> ""
    }

    private fun boolText(value: Boolean, english: Boolean): String =
        label(english, if (value) "是" else "否", if (value) "Yes" else "No")

    private fun formatEnd(endDay: Long?, endCount: Int?, english: Boolean): String = when {
        endDay != null -> {
            val d = LocalDate.ofEpochDay(endDay)
            if (english) "Until $d" else "到 $d 为止"
        }
        endCount != null -> if (english) if (endCount == 1) "1 time" else "$endCount times" else "共 $endCount 次"
        else -> label(english, "不结束", "No end")
    }

    private fun formatRepeat(
        unit: String,
        every: Int,
        anchorDay: Long,
        monthEnd: Boolean,
        english: Boolean,
    ): String {
        val date = LocalDate.ofEpochDay(anchorDay)
        val enMonth = date.month.name.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
        return when (unit) {
            "DAY" -> if (every == 1) label(english, "每天", "Daily")
            else label(english, "每 $every 天", "Every $every days")
            "WEEK" -> if (every == 1) label(english, "每周${zhWeekday(date)}", "Weekly on ${enWeekday(date)}")
            else label(english, "每 $every 周的${zhWeekday(date)}", "Every $every weeks on ${enWeekday(date)}")
            "MONTH" -> when {
                monthEnd && every == 1 -> label(english, "每月最后一天", "Monthly on the last day")
                monthEnd -> label(
                    english,
                    "每 $every 个月的最后一天",
                    "Every $every months on the last day",
                )
                every == 1 -> label(
                    english,
                    "每月 ${date.dayOfMonth} 日",
                    "Monthly on day ${date.dayOfMonth}",
                )
                else -> label(
                    english,
                    "每 $every 个月的 ${date.dayOfMonth} 日",
                    "Every $every months on day ${date.dayOfMonth}",
                )
            }
            else -> when {
                monthEnd && every == 1 -> label(
                    english,
                    "每年 ${date.monthValue} 月最后一天",
                    "Yearly on the last day of $enMonth",
                )
                monthEnd -> label(
                    english,
                    "每 $every 年的 ${date.monthValue} 月最后一天",
                    "Every $every years on the last day of $enMonth",
                )
                every == 1 -> label(
                    english,
                    "每年 ${date.monthValue} 月 ${date.dayOfMonth} 日",
                    "Yearly on ${date.monthValue}/${date.dayOfMonth}",
                )
                else -> label(
                    english,
                    "每 $every 年的 ${date.monthValue} 月 ${date.dayOfMonth} 日",
                    "Every $every years on ${date.monthValue}/${date.dayOfMonth}",
                )
            }
        }
    }

    private fun zhWeekday(date: LocalDate): String = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }

    private fun enWeekday(date: LocalDate): String =
        date.dayOfWeek.name.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }

    private fun label(english: Boolean, zh: String, en: String) = if (english) en else zh
}
