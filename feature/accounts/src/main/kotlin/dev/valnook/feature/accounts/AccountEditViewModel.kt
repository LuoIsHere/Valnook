package dev.valnook.feature.accounts

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.command.SubmissionPhase
import dev.valnook.domain.command.SubmissionSession
import dev.valnook.domain.model.AccountGroup
import dev.valnook.domain.model.AccountIcon
import dev.valnook.domain.model.AccountIconChange
import dev.valnook.domain.model.AccountIconType
import dev.valnook.domain.model.AccountSymbols
import dev.valnook.domain.model.Currency
import dev.valnook.domain.model.BalanceAccountType
import dev.valnook.domain.model.CreditAccountInput
import dev.valnook.domain.model.CreditDueRule
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.AccountGroupWriter
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.AssetSnapshot
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.DeleteBalanceAccount
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.OverviewRepository
import dev.valnook.domain.repository.SaveAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

data class CashAccountRowDraft(
    val key: String,
    val cashAccountId: Long?,
    val nameInput: String,
    val noteInput: String,
    val currency: Currency,
    val balanceInput: String,
    val savedBalanceMinor: Long? = null,
    val expectedRevision: Long? = null,
    val type: BalanceAccountType = BalanceAccountType.SAVINGS,
    val creditLimitInput: String = "",
    val statementDayInput: String = "12",
    val dueRuleType: String = "AFTER_STATEMENT_DAYS",
    val dueRuleValueInput: String = "20",
    val limitSourceAccountId: Long? = null,
    val includeInAvailableCash: Boolean = true, val showOnAccountsPage: Boolean = true,
    val statementDayIncluded: Boolean = true,
    /** The statement day the saved credit sub-account has; null for a new or non-credit one. */
    val savedStatementDay: Int? = null,
    /** Sharing a source in another currency: whether the ratio is typed as this card's limit or as the ratio. */
    val ratioMode: String = RATIO_BY_LIMIT,
    val ratioLimitInput: String = "",
    val ratioInput: String = "",
    /** The ratio the inputs give, or the stored one until they change; null while they give none. */
    val limitRatioE8: Long? = null,
    /** Optional temporary limit increase for independent root credit cards; cleared when sharing another card's limit. */
    val tempLimitDeltaInput: String = "",
    val tempLimitEndEpochDay: Long? = null
) {
    val currencyLocked: Boolean get() = cashAccountId != null

    /** A saved card given another valid statement day: its past cycles will be split by the new day too. */
    val statementDayChanged: Boolean get() =
        savedStatementDay != null && statementDayInput.toIntOrNull()?.takeIf { it in 1..31 }?.let { it != savedStatementDay } == true
}

/** A card with its own limit, in any main account; [sameAccount] when it is in the account being edited. */
data class CreditSourceOption(val id: Long, val label: String, val currency: Currency, val limitMinor: Long? = null,
    val sameAccount: Boolean = true)

/** How the ratio to a source in another currency is typed: this card's limit, or the ratio itself. */
const val RATIO_BY_LIMIT = "LIMIT"
const val RATIO_BY_RATIO = "RATIO"

data class AccountEditUiState(
    val name: String = "",
    val note: String = "",
    val rows: List<CashAccountRowDraft> = emptyList(),
    val expectedRevision: Long? = null,
    val creditSources: List<CreditSourceOption> = emptyList(),
    val loaded: Boolean = false,
    val loadError: Boolean = false,
    val icon: AccountIcon = AccountIcon(),
    val iconImage: ByteArray? = null,
    val iconChanged: Boolean = false,
    val showDepositSummary: Boolean = true, val showInvestmentSummary: Boolean = true,
    val fieldErrors: Map<String, ErrorCode> = emptyMap(),
    /** The group chosen on the form; [savedGroupId] is the edited account's group when the form opened. */
    val groupId: Long = AccountGroup.DEFAULT_ID,
    val savedGroupId: Long? = null,
    /** The groups to choose from, in display order; read again when a saved draft comes back. */
    val groups: List<AccountGroup> = emptyList(),
    /** Limit sources in other currencies than a card's are listed only with this on. */
    val showOtherCurrencies: Boolean = false
)

class AccountEditViewModel(
    private val accountId: Long?,
    private val repository: OverviewRepository,
    private val commands: FinancialCommands,
    private val saved: SavedStateHandle,
    private val groupWriter: AccountGroupWriter? = null
) : ViewModel() {
    val operationId: String = saved.get<String>("operationId") ?: UUID.randomUUID().toString().also {
        saved["operationId"] = it
    }
    /** The save, then unfolding the group it named; done before the save counts as finished and the page leaves. */
    private val saving = object : FinancialCommands by commands {
        override suspend fun execute(command: FinancialCommand): OperationResult =
            commands.execute(command).also { unfoldChosenGroup(command) }
        override suspend fun operationResult(operationId: String): OperationResult? =
            commands.operationResult(operationId)?.also { unfoldChosenGroup(null) }
    }
    private val session = SubmissionSession(saving, viewModelScope,
        saved.get<String>("submission")?.let(SubmissionPhase::valueOf) ?: SubmissionPhase.IDLE) {
        saved["submission"] = it.name
    }
    val submission = session.state
    private val mutable = MutableStateFlow(restore())
    val state = mutable.asStateFlow()

    init {
        if (!state.value.loaded) reload() else refreshChoices()
    }

    private fun restore(): AccountEditUiState {
        if (saved.get<Boolean>("loaded") != true) return AccountEditUiState()
        val keys = saved.get<ArrayList<String>>("rowKeys").orEmpty()
        return AccountEditUiState(name = saved["name"] ?: "", note = saved["note"] ?: "", rows = keys.map { key ->
            CashAccountRowDraft(key, saved["cashId-$key"], saved["cashName-$key"] ?: "",
                saved["cashNote-$key"] ?: "", Currency.of(requireNotNull(saved["currency-$key"])),
                saved["balance-$key"] ?: "", saved["before-$key"], saved["revision-$key"],
                BalanceAccountType.valueOf(saved["type-$key"] ?: BalanceAccountType.SAVINGS.name),
                saved["limit-$key"] ?: "", saved["statement-$key"] ?: "12",
                saved["dueType-$key"] ?: "AFTER_STATEMENT_DAYS", saved["dueValue-$key"] ?: "20",
                saved["source-$key"], saved["available-$key"] ?: true, saved["visible-$key"] ?: true,
                saved["included-$key"] ?: true, saved["savedStatement-$key"], saved["ratioMode-$key"] ?: RATIO_BY_LIMIT,
                saved["ratioLimit-$key"] ?: "", saved["ratioText-$key"] ?: "", saved["ratio-$key"],
                saved["tempLimitDelta-$key"] ?: "", saved["tempLimitEnd-$key"])
        }, expectedRevision = saved["accountRevision"], loaded = true,
            showOtherCurrencies = saved["otherCurrencies"] ?: false,
            icon = AccountIcon(AccountIconType.valueOf(saved["iconType"] ?: "SYMBOL"), saved["iconValue"] ?: "account_balance"),
            iconImage = saved["iconImage"], iconChanged = saved["iconChanged"] ?: false,
            showDepositSummary = saved["showDeposits"] ?: true, showInvestmentSummary = saved["showInvestments"] ?: true,
            groupId = saved["groupId"] ?: AccountGroup.DEFAULT_ID, savedGroupId = saved["savedGroupId"])
    }

    private fun persist(value: AccountEditUiState) {
        val activeKeys = value.rows.map { it.key }.toSet()
        state.value.rows.filter { it.key !in activeKeys }.forEach { row ->
            listOf("cashId", "cashName", "cashNote", "currency", "balance", "before", "revision", "type",
                "limit", "statement", "dueType", "dueValue", "source", "available", "visible", "included",
                "savedStatement").forEach {
                prefix -> saved.remove<Any>("$prefix-${row.key}")
            }
            listOf("ratioMode", "ratioLimit", "ratioText", "ratio", "tempLimitDelta", "tempLimitEnd")
                .forEach { saved.remove<Any>("$it-${row.key}") }
        }
        mutable.value = if (saved.get<Boolean>("validate") == true) value.copy(fieldErrors = validateAccountForm(value)) else value
        saved["loaded"] = value.loaded
        saved["name"] = value.name
        saved["note"] = value.note
        saved["showDeposits"] = value.showDepositSummary
        saved["showInvestments"] = value.showInvestmentSummary
        saved["iconType"] = value.icon.type.name
        saved["iconValue"] = value.icon.value
        saved["iconImage"] = value.iconImage
        saved["iconChanged"] = value.iconChanged
        saved["accountRevision"] = value.expectedRevision
        saved["groupId"] = value.groupId
        saved["savedGroupId"] = value.savedGroupId
        saved["otherCurrencies"] = value.showOtherCurrencies
        saved["rowKeys"] = ArrayList(value.rows.map { it.key })
        value.rows.forEach { row ->
            saved["cashId-${row.key}"] = row.cashAccountId
            saved["cashName-${row.key}"] = row.nameInput
            saved["cashNote-${row.key}"] = row.noteInput
            saved["currency-${row.key}"] = row.currency.code
            saved["balance-${row.key}"] = row.balanceInput
            saved["before-${row.key}"] = row.savedBalanceMinor
            saved["revision-${row.key}"] = row.expectedRevision
            saved["type-${row.key}"] = row.type.name
            saved["limit-${row.key}"] = row.creditLimitInput
            saved["statement-${row.key}"] = row.statementDayInput
            saved["dueType-${row.key}"] = row.dueRuleType
            saved["dueValue-${row.key}"] = row.dueRuleValueInput
            saved["source-${row.key}"] = row.limitSourceAccountId
            saved["available-${row.key}"] = row.includeInAvailableCash
            saved["visible-${row.key}"] = row.showOnAccountsPage
            saved["included-${row.key}"] = row.statementDayIncluded
            saved["savedStatement-${row.key}"] = row.savedStatementDay
            saved["ratioMode-${row.key}"] = row.ratioMode
            saved["ratioLimit-${row.key}"] = row.ratioLimitInput
            saved["ratioText-${row.key}"] = row.ratioInput
            saved["ratio-${row.key}"] = row.limitRatioE8
            saved["tempLimitDelta-${row.key}"] = row.tempLimitDeltaInput
            saved["tempLimitEnd-${row.key}"] = row.tempLimitEndEpochDay
        }
    }

    fun reload() {
        viewModelScope.launch {
            try {
                val snapshot = repository.snapshot()
                val account = accountId?.let { id ->
                    snapshot.accounts.firstOrNull { it.id == id } ?: throw DomainException(ErrorCode.NOT_FOUND)
                }
                // An account whose group is gone is listed with the default group, as on the accounts page.
                val groupId = account?.groupId?.takeIf { id -> snapshot.groups.any { it.id == id } } ?: AccountGroup.DEFAULT_ID
                val sources = creditSources(snapshot)
                persist(AccountEditUiState(account?.name.orEmpty(), account?.note.orEmpty(),
                    snapshot.cash.filter { it.account_id == accountId }.map { cash ->
                        val profile = cash.creditProfile
                        CashAccountRowDraft(cash.id.toString(), cash.id, cash.name, cash.note, cash.currency,
                            R.format_units(cash.balance_minor, cash.currency.fraction_digits),
                            cash.balance_minor, cash.revision, cash.type,
                            profile?.creditLimitMinor?.let { R.format_units(it, cash.currency.fraction_digits) }.orEmpty(),
                            profile?.statementDay?.toString() ?: "12",
                            if (profile?.dueRule is CreditDueRule.FixedDayOfMonth) "FIXED_DAY_OF_MONTH" else "AFTER_STATEMENT_DAYS",
                            profile?.dueRule?.value?.toString() ?: "20", profile?.limitSourceAccountId,
                            cash.includeInAvailableCash, cash.showOnAccountsPage, profile?.statementDayIncluded ?: true,
                            profile?.statementDay).withRatio(profile?.limitRatioE8,
                                sources.firstOrNull { it.id == profile?.limitSourceAccountId })
                            .copy(
                                tempLimitDeltaInput = profile?.tempLimitDeltaMinor
                                    ?.let { R.format_units(it, cash.currency.fraction_digits) }.orEmpty(),
                                tempLimitEndEpochDay = profile?.tempLimitEndEpochDay,
                            )
                    }, account?.revision, sources, true, icon = account?.icon ?: AccountIcon(),
                    showDepositSummary = account?.showDepositSummary ?: true, showInvestmentSummary = account?.showInvestmentSummary ?: true,
                    groupId = groupId, savedGroupId = account?.let { groupId }, groups = snapshot.groups))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.value = state.value.copy(loadError = true)
            }
        }
    }

    /** A restored draft keeps its input; only the credit limit sources and the groups are read again. */
    private fun refreshChoices() {
        viewModelScope.launch {
            try {
                val snapshot = repository.snapshot()
                persist(state.value.copy(creditSources = creditSources(snapshot), groups = snapshot.groups))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The restored draft remains editable; a normal Reload can retry the source list.
            }
        }
    }

    /**
     * Cards with their own limit, from every main account, those of this one first, each as "account · card". A card
     * of this account with others sharing its limit cannot share another's, as the save checks.
     */
    private fun creditSources(snapshot: AssetSnapshot): List<CreditSourceOption> {
        val accountNames = snapshot.accounts.associate { it.id to it.name }
        return snapshot.cash.filter { it.type == BalanceAccountType.CREDIT && it.creditProfile?.limitSourceAccountId == null }
            .sortedBy { if (it.account_id == accountId) 0 else 1 }
            .map { CreditSourceOption(it.id, "${accountNames[it.account_id].orEmpty()} · ${it.name}", it.currency,
                it.creditProfile?.creditLimitMinor, it.account_id == accountId) }
    }

    fun changeSymbol(key: String) {
        if (submission.value.editable && key in AccountSymbols.keys)
            persist(state.value.copy(icon = AccountIcon(value = key), iconImage = null, iconChanged = true))
    }

    fun changeImage(bytes: ByteArray) {
        if (!submission.value.editable || bytes.size > AccountSymbols.MAX_IMAGE_BYTES) return
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        persist(state.value.copy(icon = AccountIcon(AccountIconType.IMAGE, digest),
            iconImage = bytes.copyOf(), iconChanged = true))
    }

    fun changeName(value: String) {
        if (submission.value.editable) persist(state.value.copy(name = value))
    }

    fun changeNote(value: String) {
        if (submission.value.editable) persist(state.value.copy(note = value))
    }

    /** Only an existing group: new ones are made on the accounts page. */
    fun changeGroup(groupId: Long) {
        if (submission.value.editable && state.value.groups.any { it.id == groupId }) persist(state.value.copy(groupId = groupId))
    }

    fun showOtherCurrencies(value: Boolean) {
        if (submission.value.editable) persist(state.value.copy(showOtherCurrencies = value))
    }

    fun changeVisibility(deposits: Boolean? = null, investments: Boolean? = null) {
        if (submission.value.editable) persist(state.value.copy(
            showDepositSummary = deposits ?: state.value.showDepositSummary,
            showInvestmentSummary = investments ?: state.value.showInvestmentSummary))
    }

    fun changeRow(
        key: String,
        name: String? = null,
        note: String? = null,
        currency: Currency? = null,
        balance: String? = null,
        type: BalanceAccountType? = null,
        creditLimit: String? = null,
        statementDay: String? = null,
        dueRuleType: String? = null,
        dueRuleValue: String? = null,
        limitSourceAccountId: Long? = null,
        clearLimitSource: Boolean = false,
        includeInAvailableCash: Boolean? = null, showOnAccountsPage: Boolean? = null,
        statementDayIncluded: Boolean? = null,
        ratioMode: String? = null,
        ratioLimit: String? = null,
        ratio: String? = null,
        tempLimitDelta: String? = null,
        tempLimitEndEpochDay: Long? = null,
        clearTempLimit: Boolean = false
    ) {
        if (!submission.value.editable) return
        persist(state.value.copy(rows = state.value.rows.map { row ->
            if (row.key != key) row else {
                val nextCurrency = if (row.currencyLocked) row.currency else currency ?: row.currency
                val nextName = when {
                    name != null -> name
                    else -> row.nameInput
                }
                // A new currency keeps a source in another one only once other currencies are shown.
                val nextSource = when {
                    clearLimitSource -> null
                    limitSourceAccountId != null -> limitSourceAccountId
                    currency != null && !state.value.showOtherCurrencies && state.value.creditSources.firstOrNull {
                        it.id == row.limitSourceAccountId
                    }?.currency != nextCurrency -> null
                    else -> row.limitSourceAccountId
                }
                // Another source or currency makes the ratio typed so far meaningless.
                val ratioRow = if (nextSource == row.limitSourceAccountId && nextCurrency == row.currency) row
                    else row.copy(ratioLimitInput = "", ratioInput = "", limitRatioE8 = null)
                val source = state.value.creditSources.firstOrNull { it.id == nextSource }
                val typedRatio = when {
                    ratioLimit != null -> ratioRow.withRatioLimit(ratioLimit, source, nextCurrency)
                    ratio != null -> ratioRow.withRatioText(ratio, source, nextCurrency)
                    else -> ratioRow
                }
                typedRatio.copy(nameInput = nextName, noteInput = note ?: row.noteInput,
                    currency = nextCurrency, balanceInput = balance ?: row.balanceInput,
                    type = if (row.cashAccountId == null) type ?: row.type else row.type,
                    creditLimitInput = creditLimit ?: row.creditLimitInput,
                    statementDayInput = statementDay ?: row.statementDayInput,
                    dueRuleType = dueRuleType ?: row.dueRuleType,
                    dueRuleValueInput = dueRuleValue ?: row.dueRuleValueInput,
                    limitSourceAccountId = nextSource,
                    includeInAvailableCash = includeInAvailableCash ?: row.includeInAvailableCash,
                    showOnAccountsPage = showOnAccountsPage ?: row.showOnAccountsPage,
                    statementDayIncluded = statementDayIncluded ?: row.statementDayIncluded,
                    ratioMode = ratioMode?.takeIf { it == RATIO_BY_LIMIT || it == RATIO_BY_RATIO } ?: row.ratioMode,
                    tempLimitDeltaInput = when {
                        clearTempLimit || nextSource != null -> ""
                        tempLimitDelta != null -> tempLimitDelta
                        else -> row.tempLimitDeltaInput
                    },
                    tempLimitEndEpochDay = when {
                        clearTempLimit || nextSource != null -> null
                        tempLimitEndEpochDay != null -> tempLimitEndEpochDay
                        else -> row.tempLimitEndEpochDay
                    })
            }
        }))
    }

    fun addRow() {
        if (!submission.value.editable) return
        val currency = Currency.supported.first()
        persist(state.value.copy(rows = state.value.rows + CashAccountRowDraft(
            key = UUID.randomUUID().toString(), cashAccountId = null, nameInput = "",
            noteInput = "", currency = currency, balanceInput = "0")))
    }

    fun reorderRows(keys: List<String>) {
        if (!submission.value.editable) return
        val rows = state.value.rows
        if (keys.size != rows.size || keys.toSet() != rows.map { it.key }.toSet()) return
        val byKey = rows.associateBy { it.key }
        persist(state.value.copy(rows = keys.map { byKey.getValue(it) }))
    }

    fun removeRow(key: String) {
        if (!submission.value.editable) return
        persist(state.value.copy(rows = state.value.rows.filter { it.key != key || it.cashAccountId != null }))
    }

    fun submit() = session.submit {
        saved["validate"] = true
        persist(state.value)
        val input = state.value
        input.fieldErrors.values.firstOrNull()?.let { throw DomainException(it) }
        if (!input.loaded) throw DomainException(ErrorCode.NOT_FOUND)
        val changes = input.rows.mapIndexed { index, row ->
            val credit = if (row.type == BalanceAccountType.CREDIT) CreditAccountInput(
                creditLimitMinor = if (row.limitSourceAccountId == null)
                    R.parse_minor(row.creditLimitInput, row.currency, positive = false) else null,
                statementDay = row.statementDayInput.toIntOrNull() ?: throw DomainException(ErrorCode.INVALID_STATEMENT_DAY),
                dueRule = when (row.dueRuleType) {
                    "FIXED_DAY_OF_MONTH" -> CreditDueRule.FixedDayOfMonth(
                        row.dueRuleValueInput.toIntOrNull() ?: throw DomainException(ErrorCode.INVALID_DUE_RULE))
                    else -> CreditDueRule.AfterStatementDays(
                        row.dueRuleValueInput.toIntOrNull() ?: throw DomainException(ErrorCode.INVALID_DUE_RULE))
                },
                limitSourceAccountId = row.limitSourceAccountId,
                statementDayIncluded = row.statementDayIncluded,
                // Only a source in another currency takes a ratio; the save checks it against both currencies.
                limitRatioE8 = row.limitRatioE8.takeIf { row.limitSourceAccountId != null && state.value.creditSources
                    .firstOrNull { it.id == row.limitSourceAccountId }?.currency?.code != row.currency.code },
                tempLimitDeltaMinor = if (row.limitSourceAccountId == null && row.tempLimitDeltaInput.isNotBlank())
                    R.parse_minor(row.tempLimitDeltaInput, row.currency, positive = true) else null,
                tempLimitEndEpochDay = if (row.limitSourceAccountId == null && row.tempLimitDeltaInput.isNotBlank())
                    row.tempLimitEndEpochDay else null
            ) else null
            CashBalanceChange(row.currency.code, R.parse_signed_minor(row.balanceInput, row.currency),
                row.expectedRevision, row.cashAccountId, row.nameInput, row.noteInput, row.type, credit, index.toLong(),
                row.includeInAvailableCash, row.showOnAccountsPage)
        }
        SaveAccount(operationId, accountId, input.expectedRevision, input.name, input.note, changes,
            if (input.iconChanged) AccountIconChange(input.icon, input.iconImage) else null,
            input.showDepositSummary, input.showInvestmentSummary, chosenGroup(input))
    }

    /** A new account always names its group; an edited one only when it moves, so it keeps its place otherwise. */
    private fun chosenGroup(input: AccountEditUiState): Long? =
        if (accountId == null || input.groupId != input.savedGroupId) input.groupId else null

    /**
     * A new or moved account should be in sight on the accounts page, so a folded group it went to unfolds. [command]
     * is the save just made, or null when an earlier save of this form turned out to have gone through. Failing here
     * leaves the save as it is.
     */
    private suspend fun unfoldChosenGroup(command: FinancialCommand?) {
        val writer = groupWriter ?: return
        val groupId = (if (command != null) (command as? SaveAccount)?.groupId else chosenGroup(state.value)) ?: return
        try {
            if (repository.snapshot().groups.firstOrNull { it.id == groupId }?.collapsed == true) writer.setCollapsed(groupId, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    fun consumeSuccess(): Boolean {
        if (submission.value.phase != SubmissionPhase.SUCCEEDED || saved.get<Boolean>("consumed") == true) return false
        saved["consumed"] = true
        return true
    }
}

/** This card's limit through [ratioE8] from [source]'s, as typed; null when either is unknown. */
internal fun derivedLimitText(source: CreditSourceOption?, currency: Currency, ratioE8: Long?): String? {
    val limit = source?.limitMinor ?: return null
    val ratio = ratioE8 ?: return null
    return runCatching { CreditLimitRatio.limitFor(limit, source.currency, currency, ratio) }.getOrNull()
        ?.let { R.format_units(it, currency.fraction_digits) }
}

/**
 * The ratio [row] gives to [source]: worked out from this card's limit, or as typed. Throws the reason the input
 * gives none, for the form to show.
 */
internal fun typedRatio(row: CashAccountRowDraft, source: CreditSourceOption?, currency: Currency = row.currency): Long =
    if (row.ratioMode == RATIO_BY_RATIO) R.parse_e8(row.ratioInput, positive = true)
    else {
        val limit = R.parse_minor(row.ratioLimitInput, currency, positive = true)
        val sourceLimit = source?.limitMinor ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
        CreditLimitRatio.fromLimits(sourceLimit, source.currency, limit, currency)
    }

/** A loaded card's stored [ratioE8] to [source], filled into both ways of typing it. */
internal fun CashAccountRowDraft.withRatio(ratioE8: Long?, source: CreditSourceOption?): CashAccountRowDraft =
    if (ratioE8 == null) this else copy(ratioInput = CreditLimitRatio.format(ratioE8), limitRatioE8 = ratioE8,
        ratioLimitInput = derivedLimitText(source, currency, ratioE8).orEmpty())

/** This card's limit typed: the ratio is the source's limit over it, and the ratio input follows. */
private fun CashAccountRowDraft.withRatioLimit(text: String, source: CreditSourceOption?, currency: Currency):
    CashAccountRowDraft {
    val next = copy(ratioLimitInput = text)
    val ratio = runCatching { typedRatio(next.copy(ratioMode = RATIO_BY_LIMIT), source, currency) }.getOrNull()
    return next.copy(limitRatioE8 = ratio, ratioInput = ratio?.let(CreditLimitRatio::format) ?: ratioInput)
}

/** The ratio typed: this card's limit follows from the source's. */
private fun CashAccountRowDraft.withRatioText(text: String, source: CreditSourceOption?, currency: Currency):
    CashAccountRowDraft {
    val next = copy(ratioInput = text)
    val ratio = runCatching { typedRatio(next.copy(ratioMode = RATIO_BY_RATIO), source, currency) }.getOrNull()
    return next.copy(limitRatioE8 = ratio, ratioLimitInput = derivedLimitText(source, currency, ratio) ?: ratioLimitInput)
}
