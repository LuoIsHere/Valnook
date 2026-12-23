package dev.valnook.data.transaction

import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import java.security.MessageDigest

internal object CommandFingerprint {
    fun fingerprint(command: FinancialCommand): Pair<String,String> {
        val fields: List<Any?> = when(command) {
            is SaveAssetType -> listOf("TYPE_SAVE", command.typeId, command.name.trim())
            is DeleteAssetType -> listOf("TYPE_DELETE", command.typeId)
            is SaveAccount -> listOf("ACCOUNT_SAVE", command.accountId, command.expectedRevision,
                command.name.trim(), command.note) + command.cashChanges.sortedWith(compareBy({ it.cashAccountId ?: Long.MAX_VALUE }, { it.name }))
                    .flatMap { listOf(it.cashAccountId, it.name.trim(), it.note, Currency.of(it.currencyCode).code,
                        it.balanceMinor, it.expectedRevision, it.type.name, it.credit?.creditLimitMinor,
                        it.credit?.statementDay, it.credit?.dueRule?.javaClass?.simpleName,
                        it.credit?.dueRule?.value, it.credit?.limitSourceAccountId) } +
                // Preserve old fingerprints for commands that do not request presentation changes.
                (if (command.cashChanges.any { it.displayOrder != null })
                    listOf("DISPLAY_ORDER") + command.cashChanges.flatMap { listOf(it.cashAccountId, it.name.trim(), it.displayOrder) }
                else emptyList()) + (command.iconChange?.let {
                    listOf("ACCOUNT_ICON", it.icon.type.name, it.icon.value, it.image?.let(AccountIconImages::digest))
                } ?: emptyList()) + (if (command.showDepositSummary != null || command.showInvestmentSummary != null ||
                    command.cashChanges.any { it.includeInAvailableCash != null || it.showOnAccountsPage != null })
                    listOf("ACCOUNT_PRESENTATION", command.showDepositSummary, command.showInvestmentSummary) +
                        command.cashChanges.sortedBy { it.cashAccountId ?: Long.MAX_VALUE }.flatMap {
                            listOf(it.cashAccountId, it.name.trim(), it.includeInAvailableCash, it.showOnAccountsPage)
                        } else emptyList()) +
                // Only a card whose statement-day spending goes on the next statement adds to the fingerprint.
                (if (command.cashChanges.any { it.credit?.statementDayIncluded == false })
                    listOf("STATEMENT_DAY_NEXT") + command.cashChanges.sortedBy { it.cashAccountId ?: Long.MAX_VALUE }.flatMap {
                        listOf(it.cashAccountId, it.name.trim(), it.credit?.statementDayIncluded)
                    } else emptyList()) +
                // Only a save that names a group adds it, so earlier saves keep their fingerprints.
                (command.groupId?.let { listOf("ACCOUNT_GROUP", it) } ?: emptyList()) +
                // Only a card given a limit ratio adds to the fingerprint.
                (if (command.cashChanges.any { it.credit?.limitRatioE8 != null })
                    listOf("LIMIT_RATIO") + command.cashChanges.sortedBy { it.cashAccountId ?: Long.MAX_VALUE }.flatMap {
                        listOf(it.cashAccountId, it.name.trim(), it.credit?.limitRatioE8)
                    } else emptyList())
            is DeleteBalanceAccount -> listOf("BALANCE_ACCOUNT_DELETE", command.accountId,
                command.balanceAccountId, command.expectedRevision, command.confirmation?.ticket, command.confirmation?.code)
            is DeleteAccount -> listOf("ACCOUNT_DELETE", command.accountId, command.expectedRevision,
                command.confirmation.ticket, command.confirmation.code)
            is DeleteInstrument -> listOf("INSTRUMENT_DELETE", command.instrumentId, command.expectedRevision,
                command.confirmation?.ticket, command.confirmation?.code)
            is SaveInstrument -> listOf("INSTRUMENT_SAVE", command.instrumentId, command.expectedRevision,
                command.name.trim(), command.symbol.trim(), command.typeId, Currency.of(command.currencyCode).code,
                command.currentPriceE5, command.currencyPriceConfirmed)
            is UpdateInstrumentPrices -> listOf("INSTRUMENT_PRICES_UPDATE") + command.changes
                .sortedBy { it.instrumentId }.flatMap { listOf(it.instrumentId, it.expectedRevision, it.priceE5) } +
                // Only when set, so a request recorded before the flag existed keeps its fingerprint.
                (if (command.recordUnchanged) listOf("RECORD_UNCHANGED") else emptyList())
            is SetInstrumentQuoteLink -> listOf("INSTRUMENT_QUOTE_LINK", command.instrumentId, command.expectedRevision,
                command.link?.eodhdSymbol, command.link?.finnhubSymbol, command.link?.autoUpdate) +
                // Only when known, so a request recorded before it was kept keeps its fingerprint.
                listOfNotNull(command.link?.eodhdCurrency)
            is ApplyQuotedCloses -> listOf("INSTRUMENT_QUOTED_CLOSES", command.instrumentId, command.expectedRevision,
                command.provider.name, command.replaceFrom) + command.closes.flatMap { listOf(it.epochDay, it.priceE5) }
            is CreateInvestmentPosition -> listOf("POSITION_CREATE", command.accountId, command.instrumentId)
            is SetCashBalance -> listOf("CASH_SET",command.account_id,Currency.of(command.currency_code).code,
                command.balance_minor,command.expected_revision,command.cashAccountId,command.name.trim(),command.note) +
                (if(command.entryNote.isBlank()) emptyList() else listOf("ENTRY_NOTE",command.entryNote.trim()))
            is OpenTermDeposit -> listOf("TERM_OPEN",command.account_id,Currency.of(command.currency_code).code,command.principal_minor,
                command.annual_rate_percent_e8,command.start_epoch_day,command.end_epoch_day,command.cash_linked,
                command.cashAccountId)
            is CloseTermDeposit -> listOf("TERM_CLOSE",command.deposit_id,command.cash_linked,command.cashAccountId)
            is EditTermDeposit -> listOf("TERM_EDIT",command.deposit_id,command.expected_revision,command.principal_minor,
                command.annual_rate_percent_e8,command.start_epoch_day,command.end_epoch_day,command.open_cash_linked,
                command.close_cash_linked,command.openCashAccountId,command.closeCashAccountId)
            is DeleteTermDeposit -> listOf("TERM_DELETE",command.deposit_id,command.expected_revision)
            is RecordInvestmentTrade -> listOf(command.direction.name,command.investment_id,command.quantity_e8,
                command.execution_price_e8,command.occurred_at_ms,command.cash_linked,command.cashAccountId,
                command.fee_minor) + (if (command.investment_id == 0L) listOf(command.accountId, command.instrumentId) else emptyList()) +
                (if (command.setAsCurrentPrice) listOf("SET_CURRENT_PRICE") else emptyList())
            is RecordDividend -> listOf("DIVIDEND",command.investment_id,command.amount_minor,command.occurred_at_ms,
                command.cash_linked,command.cashAccountId)
            is EditDividend -> listOf("DIVIDEND_EDIT",command.trade_id,command.expected_revision,command.amount_minor,
                command.occurred_at_ms,command.cash_linked,command.cashAccountId)
            is EditInvestmentTrade -> listOf("TRADE_EDIT",command.trade_id,command.expected_revision,command.direction,
                command.quantity_e8,command.execution_price_e8,command.occurred_at_ms,command.cash_linked,
                command.cashAccountId,command.fee_minor)
            is DeleteInvestmentTrade -> listOf("TRADE_DELETE",command.trade_id,command.expected_revision)
            is SaveAccountGroup -> listOf("GROUP_SAVE", command.groupId, command.name.trim())
            is DeleteAccountGroup -> listOf("GROUP_DELETE", command.groupId)
            is ReorderAccountGroups -> listOf("GROUP_ORDER") + command.orderedIds
            is MoveAccountsToGroup -> listOf("GROUP_MOVE", command.groupId) + command.accountIds
            is ReorderGroupAccounts -> listOf("GROUP_ACCOUNT_ORDER", command.groupId) + command.orderedIds
            is EditCashEntry -> listOf("CASH_EDIT",command.entry_id,command.expected_revision,command.delta_minor,
                command.occurred_at_ms,command.note.trim())
            is DeleteCashEntry -> listOf("CASH_DELETE",command.entry_id,command.expected_revision)
            is SaveBill -> command.draft.let { d -> listOf("BILL_SAVE", command.billId, command.expectedRevision,
                d.type.name, d.occurredAtMs, d.amountMinor, d.currencyCode, d.discountMinor, d.cashAccountId,
                d.accountAmountMinor, d.rate.stripTrailingZeros().toPlainString(), d.rateSource.name, d.transferKind?.name,
                d.toCashAccountId, d.toAmountMinor, d.feeMinor, d.counterparty.trim(), d.categoryId, d.subCategoryId,
                d.countInStats, d.note.trim(), d.reimbursable) +
                // Left out when the save keeps the pictures, so earlier saves keep their fingerprints.
                (d.images?.let { images -> listOf("IMAGES") + images.map { it.key } } ?: emptyList()) +
                (d.tagIds?.let { ids -> listOf("TAGS") + ids.sorted() } ?: emptyList()) }
            is DeleteBill -> listOf("BILL_DELETE", command.billId, command.expectedRevision)
            is SaveBillCategory -> listOf("BILL_CATEGORY_SAVE", command.categoryId, command.expectedRevision,
                command.kind.name, command.parentId, command.name?.trim(), command.iconKey, command.colorKey)
            is SetBillCategoryHidden -> listOf("BILL_CATEGORY_HIDE", command.categoryId, command.expectedRevision, command.hidden)
            is ReorderBillCategories -> listOf("BILL_CATEGORY_ORDER", command.kind.name, command.parentId) + command.orderedIds
            is DeleteBillCategory -> listOf("BILL_CATEGORY_DELETE", command.categoryId, command.expectedRevision,
                command.moveToCategoryId, command.deleteBills, command.billTitle)
            is SaveBillFavorites -> listOf("BILL_FAVORITES") + command.orderedCashAccountIds
            is SaveBillTag -> listOf("BILL_TAG_SAVE", command.tagId, command.expectedRevision, command.name.trim(),
                command.colorKey)
            is SetBillTagHidden -> listOf("BILL_TAG_HIDE", command.tagId, command.expectedRevision, command.hidden)
            is ReorderBillTags -> listOf("BILL_TAG_ORDER") + command.orderedIds
            is DeleteBillTag -> listOf("BILL_TAG_DELETE", command.tagId, command.expectedRevision)
            is MergeBillTag -> listOf("BILL_TAG_MERGE", command.tagId, command.expectedRevision, command.intoTagId)
            is SettleBill -> command.draft.let { d -> listOf("BILL_SETTLE", command.parentId, command.parentRevision,
                command.type.name, d.occurredAtMs, d.amountMinor, d.cashAccountId, d.accountAmountMinor,
                d.rate.stripTrailingZeros().toPlainString(), d.rateSource.name, d.note.trim()) }
            is SettleBills -> listOf("BILL_SETTLE_BATCH", command.cashAccountId, command.occurredAtMs) + command.items.flatMap {
                listOf(it.parentId, it.parentRevision, it.amountMinor, it.accountAmountMinor,
                    it.rate.stripTrailingZeros().toPlainString(), it.rateSource.name) }
            is WaiveReimbursement -> listOf("BILL_WAIVE", command.billId, command.expectedRevision, command.waived)
            is SaveRecurringBill -> command.draft.let { d -> listOf("RECURRING_SAVE", command.recurringId,
                command.expectedRevision, command.todayEpochDay, d.name.trim(), d.type.name, d.amountMinor,
                d.currencyCode, d.cashAccountId, d.toCashAccountId, d.transferKind?.name, d.counterparty.trim(),
                d.categoryId, d.subCategoryId, d.note.trim(), d.countInStats, d.reimbursable,
                d.rule.unit.name, d.rule.every, d.rule.anchorEpochDay, d.rule.monthEnd, d.rule.timeMinutes,
                d.rule.endEpochDay, d.rule.endCount, d.backfill, d.startFromBillId, command.resumeAfterSave) +
                (d.tagIds?.let { ids -> listOf("TAGS") + ids.sorted() } ?: emptyList()) }
            is SetRecurringBillState -> listOf("RECURRING_STATE", command.recurringId, command.expectedRevision,
                command.action.name, command.todayEpochDay)
            is DeleteRecurringBill -> listOf("RECURRING_DELETE", command.recurringId, command.expectedRevision)
            is RunRecurringBill -> command.billDraft.let { d -> listOf("RECURRING_RUN", command.recurringId,
                command.expectedIndex, command.expectedRevision, d.type.name, d.occurredAtMs, d.amountMinor,
                d.currencyCode, d.cashAccountId, d.accountAmountMinor, d.rate.stripTrailingZeros().toPlainString(),
                d.rateSource.name, d.transferKind?.name, d.toCashAccountId, d.toAmountMinor) }
        }
        val canonical = fields.joinToString("") { field -> val s=field?.toString() ?: "<null>"
            "${s.length}:$s" }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return fields.first().toString() to digest
    }
}
