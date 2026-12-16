package dev.valnook.feature.prices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteConnection
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How the connection check of one service went. */
sealed interface ConnectionCheck {
    data object Running : ConnectionCheck
    data class Reached(val connection: QuoteConnection) : ConnectionCheck
    data class Failed(val error: QuoteSyncError) : ConnectionCheck
}

data class PriceSettingsUi(
    val loaded: Boolean = false,
    val status: QuoteSyncStatus = QuoteSyncStatus(),
    /** Keys entered and not saved yet; never kept with the screen state. */
    val drafts: Map<QuoteProviderId, String> = emptyMap(),
    /** The service whose key is being saved or cleared. */
    val busy: QuoteProviderId? = null,
    /** Why the last action on a service's key failed, or why a key just saved could not be checked. */
    val errors: Map<QuoteProviderId, QuoteSyncError> = emptyMap(),
    /** EODHD's account as last read; null before a read or after one failed. */
    val account: QuoteAccount? = null,
    /** Set when the last read of the account failed, so the calls left are unknown. */
    val accountError: QuoteSyncError? = null,
    val accountLoading: Boolean = false,
    /** The connection check's results since the page opened, per service; empty before the first one. */
    val connections: Map<QuoteProviderId, ConnectionCheck> = emptyMap(),
    /** Right after "Update now": asking again this soon would do nothing. */
    val justUpdated: Boolean = false,
) {
    val connecting: Boolean get() = connections.values.any { it == ConnectionCheck.Running }
    /** Keys stay as they are while one is being saved or the saved ones are being checked. */
    val keysEditable: Boolean get() = busy == null && !connecting
    /** Instruments set to update daily whose last request failed. */
    val failedInstruments: Int get() = status.daily.count { status.instruments[it]?.lastError != null }
    fun saved(provider: QuoteProviderId) = provider in status.savedKeys
    fun verified(provider: QuoteProviderId) = provider in status.verifiedKeys
}

/**
 * Settings -> Automatic price updates: a key per service, EODHD's calls left today, the daily update's switch and a connection
 * check. A key entered is checked first and saved once the service takes it; checking costs no EODHD call. The calls
 * left are read on entry and on request, which is free too.
 */
class PriceSettingsViewModel(private val sync: QuoteSync) : ViewModel() {
    private val mutable = MutableStateFlow(PriceSettingsUi())
    val state: StateFlow<PriceSettingsUi> = mutable

    init {
        viewModelScope.launch {
            var first = true
            sync.observeStatus().collect { status ->
                val eodhdAdded = QuoteProviderId.EODHD in status.savedKeys &&
                    (first || !mutable.value.saved(QuoteProviderId.EODHD))
                mutable.update { it.copy(loaded = true, status = status) }
                first = false
                if (eodhdAdded) refreshAccount()
            }
        }
    }

    fun edit(provider: QuoteProviderId, text: String) = mutable.update {
        it.copy(drafts = it.drafts + (provider to text.trim()), errors = it.errors - provider)
    }

    /** Drops what was entered; the saved key, if any, was never touched. */
    fun discard(provider: QuoteProviderId) = mutable.update {
        it.copy(drafts = it.drafts - provider, errors = it.errors - provider)
    }

    /** Checks the key entered and saves it; a key not saved stays as the draft, with the reason. */
    fun save(provider: QuoteProviderId) {
        val draft = state.value.drafts[provider].orEmpty()
        if (draft.isEmpty() || !state.value.keysEditable) return
        act(provider) {
            val saved = sync.saveKey(provider, draft)
            mutable.update {
                it.copy(drafts = it.drafts - provider, account = saved.account ?: it.account,
                    accountError = if (saved.account == null) it.accountError else null)
            }
            saved.unchecked?.let { throw QuoteSyncException(it) }
        }
    }

    /** Sends each service one free request, with its saved key if there is one; both at once. */
    fun checkConnections() {
        if (!state.value.keysEditable) return
        mutable.update { ui -> ui.copy(connections = QuoteProviderId.entries.associateWith { ConnectionCheck.Running }) }
        QuoteProviderId.entries.forEach { provider ->
            viewModelScope.launch {
                val result = runCatchingCancellable { sync.checkConnection(provider) }
                mutable.update { ui ->
                    val account = result.getOrNull()?.account
                    ui.copy(connections = ui.connections + (provider to result.fold({ ConnectionCheck.Reached(it) },
                        { ConnectionCheck.Failed(errorOf(it)) })),
                        // Whatever an earlier save left unchecked is answered now.
                        errors = if (result.isSuccess && provider !in ui.drafts) ui.errors - provider else ui.errors,
                        account = account ?: ui.account, accountError = if (account == null) ui.accountError else null)
                }
            }
        }
    }

    fun clear(provider: QuoteProviderId) {
        if (!state.value.keysEditable) return
        act(provider) {
            sync.clearKey(provider)
            if (provider == QuoteProviderId.EODHD) mutable.update { it.copy(account = null, accountError = null) }
        }
    }

    /** Reads EODHD's calls left today; free. */
    fun refreshAccount() {
        if (!state.value.saved(QuoteProviderId.EODHD) || state.value.accountLoading) return
        mutable.update { it.copy(accountLoading = true) }
        viewModelScope.launch {
            val result = runCatchingCancellable { sync.account() }
            mutable.update { ui ->
                ui.copy(accountLoading = false, account = result.getOrNull(),
                    accountError = result.exceptionOrNull()?.let(::errorOf))
            }
        }
    }

    fun setAutoEnabled(on: Boolean) = launchQuietly { sync.setAutoEnabled(on) }

    /** "Don't show again" on the note shown before turning daily updates on. */
    fun dismissNotice() = launchQuietly { sync.dismissNotice() }

    /** Runs the daily update; the button then rests for as long as a second run would be skipped. */
    fun refreshNow() {
        if (state.value.justUpdated) return
        mutable.update { it.copy(justUpdated = true) }
        viewModelScope.launch {
            runCatchingCancellable { sync.refreshNow() }
            delay(UPDATE_REST_MS)
            mutable.update { it.copy(justUpdated = false) }
        }
    }

    private fun act(provider: QuoteProviderId, block: suspend () -> Unit) {
        mutable.update { it.copy(busy = provider, errors = it.errors - provider) }
        viewModelScope.launch {
            val failure = runCatchingCancellable { block() }.exceptionOrNull()
            mutable.update { ui ->
                // A check of the key there was before says nothing about the one there is now.
                ui.copy(busy = null, connections = if (provider in ui.drafts) ui.connections else ui.connections - provider,
                    errors = if (failure == null) ui.errors - provider
                    else ui.errors + (provider to errorOf(failure)))
            }
        }
    }

    private fun launchQuietly(block: suspend () -> Unit) {
        viewModelScope.launch { runCatchingCancellable { block() } }
    }

    private fun errorOf(error: Throwable) = (error as? QuoteSyncException)?.error ?: QuoteSyncError.STORAGE

    private companion object {
        const val UPDATE_REST_MS = 10_000L
    }
}
