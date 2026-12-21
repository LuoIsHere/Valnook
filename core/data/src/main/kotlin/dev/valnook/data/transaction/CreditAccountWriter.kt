package dev.valnook.data.transaction

import dev.valnook.data.database.CreditAccountProfileEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.*

internal class CreditAccountWriter(private val db: ValnookDatabase) {
    suspend fun validateAndBuild(
        accountId: Long,
        currencyCode: String,
        type: BalanceAccountType,
        input: CreditAccountInput?,
        existingAccount: Boolean
    ): CreditAccountProfileEntity? {
        val old = db.credit().profile(accountId)
        if (existingAccount && ((old == null) != (type == BalanceAccountType.SAVINGS))) {
            throw DomainException(ErrorCode.INVALID_ACCOUNT_TYPE)
        }
        if (type == BalanceAccountType.SAVINGS) {
            if (input != null) throw DomainException(ErrorCode.INVALID_ACCOUNT_TYPE)
            return null
        }
        val credit = input ?: throw DomainException(ErrorCode.INVALID_ACCOUNT_TYPE)
        if (credit.statementDay !in 1..31) throw DomainException(ErrorCode.INVALID_STATEMENT_DAY)
        val (dueType, dueValue) = when (val rule = credit.dueRule) {
            is CreditDueRule.AfterStatementDays -> {
                if (rule.days !in 1..MAX_CREDIT_DUE_OFFSET_DAYS) throw DomainException(ErrorCode.INVALID_DUE_RULE)
                "AFTER_STATEMENT_DAYS" to rule.days
            }
            is CreditDueRule.FixedDayOfMonth -> {
                if (rule.day !in 1..31) throw DomainException(ErrorCode.INVALID_DUE_RULE)
                "FIXED_DAY_OF_MONTH" to rule.day
            }
        }
        val sourceId = credit.limitSourceAccountId
        val localLimit = credit.creditLimitMinor
        // A ratio left out keeps the stored one while the source stays; any other is checked against the currencies.
        val ratio = credit.limitRatioE8
            ?: old?.limit_ratio_e8?.takeIf { sourceId != null && sourceId == old.limit_source_account_id }
        if (sourceId == null) {
            if (localLimit == null || localLimit < 0) {
                throw DomainException(ErrorCode.INVALID_CREDIT_LIMIT)
            }
            if (ratio != null) throw DomainException(ErrorCode.CREDIT_SOURCE_CURRENCY)
        } else {
            if (localLimit != null) throw DomainException(ErrorCode.INVALID_CREDIT_LIMIT)
            if (sourceId == accountId) throw DomainException(ErrorCode.CREDIT_SOURCE_CYCLE)
            if (db.credit().dependents(accountId).isNotEmpty()) throw DomainException(ErrorCode.CREDIT_LIMIT_IN_USE)
            val sourceAccount = db.cash().cashAccount(sourceId)
                ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
            val source = db.credit().profile(sourceId)
                ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
            if (source.limit_source_account_id != null) throw DomainException(ErrorCode.CREDIT_SOURCE_CHAIN)
            if (source.credit_limit_minor == null || source.credit_limit_minor < 0) {
                throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
            }
            // The source may be in any main account; another currency needs the fixed ratio between the two.
            CreditLimitRatio.check(Currency.of(sourceAccount.currency_code), Currency.of(currencyCode), ratio)
        }
        val tempDelta = credit.tempLimitDeltaMinor
        val tempEnd = credit.tempLimitEndEpochDay
        if ((tempDelta == null) != (tempEnd == null)) {
            throw DomainException(ErrorCode.INVALID_CREDIT_LIMIT)
        }
        if (tempDelta != null && tempEnd != null) {
            if (sourceId != null || tempDelta <= 0L || tempEnd !in 0L..MAX_EPOCH_DAY) {
                throw DomainException(ErrorCode.INVALID_CREDIT_LIMIT)
            }
            val rootLimit = requireNotNull(localLimit)
            try {
                Math.addExact(rootLimit, tempDelta)
            } catch (_: ArithmeticException) {
                throw DomainException(ErrorCode.OVERFLOW)
            }
        }
        return CreditAccountProfileEntity(accountId, localLimit, credit.statementDay,
            dueType, dueValue, sourceId, credit.statementDayIncluded, ratio, tempDelta, tempEnd)
    }

    suspend fun save(value: CreditAccountProfileEntity?) {
        if (value != null) db.credit().upsert(value)
    }

    private companion object {
        const val MAX_EPOCH_DAY = 3_652_424L
    }
}
