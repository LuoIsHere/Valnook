package dev.valnook.feature.prices

import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteConnection
import dev.valnook.domain.quote.QuoteKeySave
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PriceSettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    /** Keeps keys and checks like the real service would, without going online. */
    private class FakeSync : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(QuoteSyncStatus(available = true))
        val calls = mutableListOf<String>()
        var accountError: QuoteSyncError? = null
        var refusedKey: String? = null
        /** Why a key being saved cannot be checked. */
        var unreachable: QuoteSyncError? = null
        val keys = mutableMapOf<QuoteProviderId, String>()

        override fun observeStatus() = status
        override suspend fun saveKey(provider: QuoteProviderId, key: String): QuoteKeySave {
            calls += "save:$provider"
            if (key == refusedKey) throw QuoteSyncException(QuoteSyncError.KEY_INVALID)
            keys[provider] = key
            val verified = unreachable == null
            status.update {
                it.copy(savedKeys = it.savedKeys + provider,
                    verifiedKeys = if (verified) it.verifiedKeys + provider else it.verifiedKeys - provider)
            }
            return QuoteKeySave(unreachable, ACCOUNT.takeIf { verified && provider == QuoteProviderId.EODHD })
        }
        override suspend fun clearKey(provider: QuoteProviderId) {
            calls += "clear:$provider"
            keys.remove(provider)
            status.update { it.copy(savedKeys = it.savedKeys - provider, verifiedKeys = it.verifiedKeys - provider) }
        }
        override suspend fun checkConnection(provider: QuoteProviderId): QuoteConnection {
            calls += "check:$provider"
            unreachable?.let { throw QuoteSyncException(it) }
            val accepted = keys[provider]?.let { it != refusedKey }
            return QuoteConnection(120, accepted, ACCOUNT.takeIf { accepted == true && provider == QuoteProviderId.EODHD })
        }
        override suspend fun refreshNow() { calls += "refresh" }
        override suspend fun account(): QuoteAccount {
            calls += "account"
            accountError?.let { throw QuoteSyncException(it) }
            return ACCOUNT
        }
        override suspend fun setAutoEnabled(on: Boolean) {
            calls += "auto:$on"
            status.update { it.copy(autoEnabled = on) }
        }
    }

    @Before fun prepare() = Dispatchers.setMain(dispatcher)
    @After fun close() = Dispatchers.resetMain()

    @Test
    fun a_pasted_key_is_saved_once_taken_and_eodhd_shows_its_calls_left() = runTest(dispatcher) {
        val sync = FakeSync()
        val vm = PriceSettingsViewModel(sync)
        advanceUntilIdle()
        assertTrue(vm.state.value.loaded)
        vm.edit(QuoteProviderId.EODHD, "  synthetic-eodhd  ")
        vm.save(QuoteProviderId.EODHD)
        advanceUntilIdle()
        assertEquals("synthetic-eodhd", sync.keys[QuoteProviderId.EODHD])
        val ui = vm.state.value
        assertTrue(ui.verified(QuoteProviderId.EODHD))
        assertTrue(ui.drafts.isEmpty())
        assertEquals(ACCOUNT, ui.account)
        assertNull(ui.busy)
        assertEquals("save:EODHD", sync.calls.first())
    }

    @Test
    fun a_refused_key_is_not_saved_and_stays_as_the_draft_with_the_reason() = runTest(dispatcher) {
        val sync = FakeSync().apply { refusedKey = "bad-key" }
        val vm = PriceSettingsViewModel(sync)
        vm.edit(QuoteProviderId.FINNHUB, "bad-key")
        vm.save(QuoteProviderId.FINNHUB)
        advanceUntilIdle()
        val ui = vm.state.value
        assertTrue(!ui.saved(QuoteProviderId.FINNHUB))
        assertEquals("bad-key", ui.drafts[QuoteProviderId.FINNHUB])
        assertEquals(QuoteSyncError.KEY_INVALID, ui.errors[QuoteProviderId.FINNHUB])
        // Editing the draft again clears the reason.
        vm.edit(QuoteProviderId.FINNHUB, "good-key")
        assertNull(vm.state.value.errors[QuoteProviderId.FINNHUB])
        // Saved without an answer from the service: the draft is gone and the reason says why it is unchecked.
        sync.unreachable = QuoteSyncError.NETWORK
        vm.save(QuoteProviderId.FINNHUB)
        advanceUntilIdle()
        assertTrue(vm.state.value.saved(QuoteProviderId.FINNHUB))
        assertTrue(!vm.state.value.verified(QuoteProviderId.FINNHUB))
        assertTrue(vm.state.value.drafts.isEmpty())
        assertEquals(QuoteSyncError.NETWORK, vm.state.value.errors[QuoteProviderId.FINNHUB])
    }

    @Test
    fun calls_left_are_unknown_when_the_account_cannot_be_read_and_clearing_forgets_them() = runTest(dispatcher) {
        val sync = FakeSync().apply {
            keys[QuoteProviderId.EODHD] = "synthetic"
            status.value = QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.EODHD))
            accountError = QuoteSyncError.NETWORK
        }
        val vm = PriceSettingsViewModel(sync)
        advanceUntilIdle()
        assertNull(vm.state.value.account)
        assertEquals(QuoteSyncError.NETWORK, vm.state.value.accountError)
        sync.accountError = null
        vm.refreshAccount()
        advanceUntilIdle()
        assertEquals(ACCOUNT, vm.state.value.account)
        vm.clear(QuoteProviderId.EODHD)
        advanceUntilIdle()
        assertNull(vm.state.value.account)
        assertTrue(!vm.state.value.saved(QuoteProviderId.EODHD))
        // Nothing saved: refreshing asks nothing.
        sync.calls.clear()
        vm.refreshAccount()
        advanceUntilIdle()
        assertTrue(sync.calls.isEmpty())
    }

    @Test
    fun a_draft_can_be_discarded_without_touching_the_saved_key() = runTest(dispatcher) {
        val sync = FakeSync().apply {
            keys[QuoteProviderId.FINNHUB] = "working"
            status.value = QuoteSyncStatus(available = true, savedKeys = setOf(QuoteProviderId.FINNHUB))
            refusedKey = "bad-key"
        }
        val vm = PriceSettingsViewModel(sync)
        vm.edit(QuoteProviderId.FINNHUB, "bad-key")
        vm.save(QuoteProviderId.FINNHUB)
        advanceUntilIdle()
        vm.discard(QuoteProviderId.FINNHUB)
        assertTrue(vm.state.value.drafts.isEmpty())
        assertTrue(vm.state.value.errors.isEmpty())
        assertEquals("working", sync.keys[QuoteProviderId.FINNHUB])
    }

    @Test
    fun the_connection_check_asks_both_services_and_keeps_what_each_said() = runTest(dispatcher) {
        val sync = FakeSync().apply { keys[QuoteProviderId.EODHD] = "synthetic" }
        val vm = PriceSettingsViewModel(sync)
        vm.checkConnections()
        assertTrue(vm.state.value.connecting)
        // Keys are left alone and a second tap asks nothing while it runs.
        vm.edit(QuoteProviderId.FINNHUB, "new-key")
        vm.save(QuoteProviderId.FINNHUB)
        vm.checkConnections()
        advanceUntilIdle()
        assertEquals(listOf("check:EODHD", "check:FINNHUB"), sync.calls)
        val ui = vm.state.value
        assertEquals(ConnectionCheck.Reached(QuoteConnection(120, true, ACCOUNT)), ui.connections[QuoteProviderId.EODHD])
        assertEquals(ConnectionCheck.Reached(QuoteConnection(120, null)), ui.connections[QuoteProviderId.FINNHUB])
        assertEquals(ACCOUNT, ui.account)
        // A key saved afterwards is not what was checked.
        vm.save(QuoteProviderId.FINNHUB)
        advanceUntilIdle()
        assertNull(vm.state.value.connections[QuoteProviderId.FINNHUB])
        sync.unreachable = QuoteSyncError.TIMEOUT
        vm.checkConnections()
        advanceUntilIdle()
        assertEquals(ConnectionCheck.Failed(QuoteSyncError.TIMEOUT), vm.state.value.connections[QuoteProviderId.EODHD])
        assertTrue(!vm.state.value.connecting)
    }

    @Test
    fun update_now_rests_while_a_second_run_would_be_skipped() = runTest(dispatcher) {
        val sync = FakeSync()
        val vm = PriceSettingsViewModel(sync)
        runCurrent()
        vm.refreshNow()
        runCurrent()
        vm.refreshNow()
        advanceTimeBy(9_000)
        assertTrue(vm.state.value.justUpdated)
        assertEquals(listOf("refresh"), sync.calls)
        advanceTimeBy(2_000)
        assertTrue(!vm.state.value.justUpdated)
    }

    @Test
    fun the_daily_switch_goes_to_the_service() = runTest(dispatcher) {
        val sync = FakeSync()
        val vm = PriceSettingsViewModel(sync)
        vm.setAutoEnabled(true)
        advanceUntilIdle()
        assertTrue(vm.state.value.status.autoEnabled)
        assertEquals(listOf("auto:true"), sync.calls)
    }

    private companion object {
        val ACCOUNT = QuoteAccount(paid = false, usedToday = 7, dailyLimit = 20, extraLeft = 20)
    }
}
