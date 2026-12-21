package dev.valnook.feature.accounts

import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules

internal fun validateAccountForm(state: AccountEditUiState): Map<String, ErrorCode> = linkedMapOf<String, ErrorCode>().apply {
    fun name(key: String, text: String) { if (text.trim().isEmpty() || text.trim().length > 200) put(key, ErrorCode.NAME) }
    fun note(key: String, text: String) { if (text.length > 2000) put(key, ErrorCode.FORMAT) }
    fun parse(key: String, block: () -> Unit) {
        try { block() } catch (error: DomainException) { put(key, error.code) }
    }
    name("name", state.name)
    note("note", state.note)
    state.rows.forEach { row ->
        name("${row.key}:name", row.nameInput)
        note("${row.key}:note", row.noteInput)
        parse("${row.key}:balance") { DecimalRules.parse_signed_minor(row.balanceInput, row.currency) }
        if (row.type == BalanceAccountType.CREDIT) {
            if (row.limitSourceAccountId == null) {
                parse("${row.key}:limit") {
                    DecimalRules.parse_minor(row.creditLimitInput, row.currency)
                }
                val hasDelta = row.tempLimitDeltaInput.isNotBlank()
                val hasEnd = row.tempLimitEndEpochDay != null
                if (hasDelta != hasEnd) {
                    if (!hasDelta) put("${row.key}:tempLimit", ErrorCode.INVALID_CREDIT_LIMIT)
                    if (!hasEnd) put("${row.key}:tempLimitEnd", ErrorCode.INVALID_CREDIT_LIMIT)
                } else if (hasDelta) {
                    parse("${row.key}:tempLimit") {
                        DecimalRules.parse_minor(row.tempLimitDeltaInput, row.currency, positive = true)
                    }
                }
            }
            // A source in another currency needs a ratio; the input says why it gives none.
            val source = state.creditSources.firstOrNull { it.id == row.limitSourceAccountId }
            if (source != null && source.currency.code != row.currency.code && row.limitRatioE8 == null) {
                parse("${row.key}:ratio") {
                    typedRatio(row, source)
                    throw DomainException(ErrorCode.CREDIT_SOURCE_CURRENCY)
                }
            }
            if (row.statementDayInput.toIntOrNull() !in 1..31) put("${row.key}:statement", ErrorCode.INVALID_STATEMENT_DAY)
            val range = if (row.dueRuleType == "FIXED_DAY_OF_MONTH") 1..31 else 1..MAX_CREDIT_DUE_OFFSET_DAYS
            if (row.dueRuleValueInput.toIntOrNull() !in range) put("${row.key}:due", ErrorCode.INVALID_DUE_RULE)
        }
    }
}
