package dev.valnook.data.recurring

import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.repository.fxContext
import dev.valnook.data.repository.settingsModel
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.BillDraft
import dev.valnook.domain.model.BillRateSource
import dev.valnook.domain.model.BillRates
import dev.valnook.domain.model.BillRules
import dev.valnook.domain.model.BillType
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.RecurringBill
import dev.valnook.domain.model.RecurringBillRules
import dev.valnook.domain.model.RecurringPauseReason
import dev.valnook.domain.model.RecurringSchedule
import dev.valnook.domain.model.RecurringState
import dev.valnook.domain.model.TransferKind
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.repository.CommandSource
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.RunRecurringBill
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

data class RecurringRunResult(
    val recordedCount: Int,
    val hasMore: Boolean,
    val waitingForRateCount: Int,
    val failedCount: Int,
)

/**
 * Finds due active recurring bills and submits idempotent [RunRecurringBill] commands (source SYSTEM).
 * Missing exchange rates keep the item ACTIVE so it retries on future runs; any other domain error pauses it.
 */
class RecurringBillRunner(
    private val db: ValnookDatabase,
    private val clock: Clock,
    private val execute: suspend (FinancialCommand, CommandSource) -> OperationResult,
) {
    suspend fun runDue(maxBatch: Int = RecurringBillRules.MAX_BATCH_PER_RUN): RecurringRunResult {
        val nowMs = clock.millis()
        val zone = clock.zone
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toEpochDay()
        val (settingsRow, rateRows) = db.overview().settingsSnapshot()
        val settings = settingsModel(settingsRow, rateRows)
        val fx = db.fxContext(settings.baseCurrency?.code)

        val dueItems = db.recurring().due(today)
        var recorded = 0
        var waiting = 0
        var failed = 0
        var hasMore = false

        for (row in dueItems) {
            if (recorded >= maxBatch) {
                hasMore = true
                break
            }
            var entity = row.recurring
            while (entity.state == RecurringState.ACTIVE.name) {
                val dueDay = entity.next_due_epoch_day ?: break
                if (dueDay > today) break
                val dueAtMs = occurrenceTimeMs(dueDay, entity.time_minutes, zone)
                if (dueAtMs > nowMs) break
                if (recorded >= maxBatch) {
                    hasMore = true
                    break
                }
                val draft = try {
                    buildBillDraft(entity, dueDay, dueAtMs, settings, fx)
                } catch (error: DomainException) {
                    db.recurring().pauseWithError(
                        id = entity.id,
                        revision = entity.revision,
                        reason = RecurringPauseReason.FAILED.name,
                        error = error.code.name,
                        now = clock.millis(),
                    )
                    failed++
                    break
                }
                if (draft == null) {
                    waiting++
                    break
                }
                val opId = operationId(entity.uid, entity.next_index)
                val beforeIndex = entity.next_index
                try {
                    execute(
                        RunRecurringBill(
                            operation_id = opId,
                            recurringId = entity.id,
                            expectedIndex = beforeIndex,
                            expectedRevision = entity.revision,
                            billDraft = draft,
                        ),
                        CommandSource.SYSTEM,
                    )
                } catch (error: DomainException) {
                    db.recurring().pauseWithError(
                        id = entity.id,
                        revision = entity.revision,
                        reason = RecurringPauseReason.FAILED.name,
                        error = error.code.name,
                        now = clock.millis(),
                    )
                    failed++
                    break
                }
                entity = db.recurring().get(entity.id) ?: break
                if (entity.next_index <= beforeIndex) break
                recorded++
            }
        }
        return RecurringRunResult(
            recordedCount = recorded,
            hasMore = hasMore,
            waitingForRateCount = waiting,
            failedCount = failed,
        )
    }

    /** Earliest upcoming due timestamp (epoch millis) among ACTIVE recurring bills, or null if none exist. */
    suspend fun nextDueAtMs(): Long? {
        val next = db.recurring().nextDue()?.recurring ?: return null
        val day = next.next_due_epoch_day ?: return null
        return occurrenceTimeMs(day, next.time_minutes, clock.zone)
    }

    private suspend fun buildBillDraft(
        entity: dev.valnook.data.database.RecurringBillEntity,
        dueDay: Long,
        dueAtMs: Long,
        settings: AppSettings,
        fx: FxContext,
    ): BillDraft? {
        val type = BillType.valueOf(entity.type)
        val currency = Currency.of(entity.currency_code)
        return when (type) {
            BillType.EXPENSE, BillType.INCOME -> buildSpendingDraft(entity, type, currency, dueDay, dueAtMs, settings, fx)
            BillType.TRANSFER -> buildTransferDraft(entity, currency, dueDay, dueAtMs, settings, fx)
            else -> throw DomainException(dev.valnook.domain.model.ErrorCode.FORMAT)
        }
    }

    private suspend fun buildSpendingDraft(
        entity: dev.valnook.data.database.RecurringBillEntity,
        type: BillType,
        currency: Currency,
        dueDay: Long,
        dueAtMs: Long,
        settings: AppSettings,
        fx: FxContext,
    ): BillDraft? {
        val account = entity.cash_account_id?.let { id -> db.cash().cashAccount(id) }
        val accountCurrency = account?.let { Currency.of(it.currency_code) } ?: currency
        val suggestion = if (account == null || currency == accountCurrency) {
            BillRates.Suggestion(BigDecimal.ONE, BillRateSource.SAME)
        } else {
            suggestDayRate(currency, accountCurrency, dueDay, settings, fx)
        } ?: return null
        val accountMinor = if (currency == accountCurrency) {
            entity.amount_minor
        } else {
            BillRules.convert(entity.amount_minor, currency, accountCurrency, suggestion.rate)
        }
        return BillDraft(
            type = type,
            occurredAtMs = dueAtMs,
            amountMinor = entity.amount_minor,
            currencyCode = currency.code,
            discountMinor = 0,
            cashAccountId = entity.cash_account_id,
            accountAmountMinor = accountMinor,
            rate = suggestion.rate,
            rateSource = suggestion.source,
            counterparty = entity.counterparty,
            categoryId = entity.category_id,
            subCategoryId = entity.sub_category_id,
            countInStats = entity.count_in_stats,
            note = entity.note,
            reimbursable = entity.reimbursable,
        )
    }

    private suspend fun buildTransferDraft(
        entity: dev.valnook.data.database.RecurringBillEntity,
        currency: Currency,
        dueDay: Long,
        dueAtMs: Long,
        settings: AppSettings,
        fx: FxContext,
    ): BillDraft? {
        val kind = entity.transfer_kind?.let(TransferKind::valueOf)
            ?: throw DomainException(dev.valnook.domain.model.ErrorCode.FORMAT)
        return when (kind) {
            TransferKind.INTERNAL -> {
                val fromId = entity.cash_account_id
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                val toId = entity.to_cash_account_id
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                val from = db.cash().cashAccount(fromId)
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                val to = db.cash().cashAccount(toId)
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                val fromCurrency = Currency.of(from.currency_code)
                val toCurrency = Currency.of(to.currency_code)
                val suggestion = if (fromCurrency == toCurrency) {
                    BillRates.Suggestion(BigDecimal.ONE, BillRateSource.SAME)
                } else {
                    suggestDayRate(fromCurrency, toCurrency, dueDay, settings, fx)
                } ?: return null
                val toMinor = if (fromCurrency == toCurrency) {
                    entity.amount_minor
                } else {
                    BillRules.convert(entity.amount_minor, fromCurrency, toCurrency, suggestion.rate)
                }
                BillDraft(
                    type = BillType.TRANSFER,
                    occurredAtMs = dueAtMs,
                    amountMinor = entity.amount_minor,
                    currencyCode = fromCurrency.code,
                    cashAccountId = fromId,
                    accountAmountMinor = entity.amount_minor,
                    rate = suggestion.rate,
                    rateSource = suggestion.source,
                    transferKind = kind,
                    toCashAccountId = toId,
                    toAmountMinor = toMinor,
                    countInStats = false,
                    note = entity.note,
                )
            }
            TransferKind.TO_EXTERNAL -> {
                val fromId = entity.cash_account_id
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                BillDraft(
                    type = BillType.TRANSFER,
                    occurredAtMs = dueAtMs,
                    amountMinor = entity.amount_minor,
                    currencyCode = currency.code,
                    cashAccountId = fromId,
                    accountAmountMinor = entity.amount_minor,
                    rate = BigDecimal.ONE,
                    rateSource = BillRateSource.SAME,
                    transferKind = kind,
                    counterparty = entity.counterparty,
                    countInStats = false,
                    note = entity.note,
                )
            }
            TransferKind.FROM_EXTERNAL -> {
                val toId = entity.to_cash_account_id
                    ?: throw DomainException(dev.valnook.domain.model.ErrorCode.WRONG_CASH_ACCOUNT)
                BillDraft(
                    type = BillType.TRANSFER,
                    occurredAtMs = dueAtMs,
                    amountMinor = entity.amount_minor,
                    currencyCode = currency.code,
                    cashAccountId = null,
                    accountAmountMinor = entity.amount_minor,
                    rate = BigDecimal.ONE,
                    rateSource = BillRateSource.SAME,
                    transferKind = kind,
                    toCashAccountId = toId,
                    toAmountMinor = entity.amount_minor,
                    counterparty = entity.counterparty,
                    countInStats = false,
                    note = entity.note,
                )
            }
        }
    }

    private suspend fun suggestDayRate(
        from: Currency,
        to: Currency,
        dueDay: Long,
        settings: AppSettings,
        fx: FxContext,
    ): BillRates.Suggestion? {
        val base = settings.baseCurrency?.code
        val dayRates = if (base == null) emptyMap() else {
            db.fx().historyOn(base, dueDay).associate { it.quote_currency to it.rate.toBigDecimal() }
        }
        return BillRates.suggest(from, to, settings, fx, dayRates)
    }

    companion object {
        fun operationId(uid: String, index: Int): String =
            UUID.nameUUIDFromBytes("recurring:$uid/$index".toByteArray(Charsets.UTF_8)).toString()

        fun occurrenceTimeMs(epochDay: Long, timeMinutes: Int, zone: ZoneId): Long =
            LocalDate.ofEpochDay(epochDay)
                .atTime(LocalTime.of(timeMinutes / 60, timeMinutes % 60))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()

        /** Count of ACTIVE items currently waiting on an exchange rate as of [todayEpochDay]. */
        fun waitingRateCount(items: List<RecurringBill>, todayEpochDay: Long): Int =
            items.count { it.waitingCount(todayEpochDay) > 0 }

        /** Count of items paused due to errors/deletions OR waiting on an exchange rate. */
        fun issueCount(items: List<RecurringBill>, todayEpochDay: Long): Int =
            items.count {
                (it.state == RecurringState.PAUSED && it.pauseReason != RecurringPauseReason.USER) ||
                    it.waitingCount(todayEpochDay) > 0
            }

        /** Next scheduled occurrence timestamp for [item] in [zone], or null when not ACTIVE. */
        fun nextDueAtMs(item: RecurringBill, zone: ZoneId): Long? {
            if (item.state != RecurringState.ACTIVE) return null
            val day = item.nextDueEpochDay ?: RecurringSchedule.occurrenceAt(item.rule, item.nextIndex)?.epochDay
                ?: return null
            return occurrenceTimeMs(day, item.rule.timeMinutes, zone)
        }
    }
}
