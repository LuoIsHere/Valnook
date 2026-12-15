package dev.valnook.feature.prices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.valnook.domain.coroutines.runCatchingCancellable
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PriceSettingsUi(
    val loaded: Boolean = false,
    val status: QuoteSyncStatus = QuoteSyncStatus(),
    /** Keys pasted and not saved yet; never kept with the screen state. */
    val drafts: Map<QuoteProviderId, String> = emptyMap(),
    /** The service whose key is being saved, checked or cleared. */
    val busy: QuoteProviderId? = null,
    /** Why the last action on a service's key failed, or why a key just saved could not be checked. */
    val errors: Map<QuoteProviderId, QuoteSyncError> = emptyMap(),
    /** EODHD's account as last read; null before a read or after one failed. */
    val account: QuoteAccount? = null,
    /** Set when the last read of the account failed, so the calls left are unknown. */
    val accountError: QuoteSyncError? = null,
    val accountLoading: Boolean = false,
) {
    fun saved(provider: QuoteProviderId) = provider in status.savedKeys
    fun verified(provider: QuoteProviderId) = provider in status.verifiedKeys
}

/**
 * Settings -> Price data: a key per service, EODHD's calls left today and the daily update's switch. A pasted key is
 * checked first and saved once the service takes it; checking costs no EODHD call. The calls left are read on entry
 * and on request, which is free too.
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

    /** Checks the pasted key and saves it; a key not saved stays as the draft, with the reason. */
    fun save(provider: QuoteProviderId) {
        val draft = state.value.drafts[provider].orEmpty()
        if (draft.isEmpty() || state.value.busy != null) return
        act(provider) {
            val saved = sync.saveKey(provider, draft)
            mutable.update {
                it.copy(drafts = it.drafts - provider, account = saved.account ?: it.account,
                    accountError = if (saved.account == null) it.accountError else null)
            }
            saved.unchecked?.let { throw QuoteSyncException(it) }
        }
    }

    fun verify(provider: QuoteProviderId) {
        if (state.value.busy != null || !state.value.saved(provider)) return
        act(provider) {
            val account = sync.verifyKey(provider)
            if (account != null) mutable.update { it.copy(account = account, accountError = null) }
        }
    }

    fun clear(provider: QuoteProviderId) {
        if (state.value.busy != null) return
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

    fun refreshNow() = launchQuietly { sync.refreshNow() }

    private fun act(provider: QuoteProviderId, block: suspend () -> Unit) {
        mutable.update { it.copy(busy = provider, errors = it.errors - provider) }
        viewModelScope.launch {
            val failure = runCatchingCancellable { block() }.exceptionOrNull()
            mutable.update { ui ->
                ui.copy(busy = null, errors = if (failure == null) ui.errors - provider
                    else ui.errors + (provider to errorOf(failure)))
            }
        }
    }

    private fun launchQuietly(block: suspend () -> Unit) {
        viewModelScope.launch { runCatchingCancellable { block() } }
    }

    private fun errorOf(error: Throwable) = (error as? QuoteSyncException)?.error ?: QuoteSyncError.STORAGE
}
