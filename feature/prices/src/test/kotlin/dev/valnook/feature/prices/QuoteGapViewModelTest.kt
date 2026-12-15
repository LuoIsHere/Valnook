package dev.valnook.feature.prices

import androidx.lifecycle.viewModelScope
import dev.valnook.domain.quote.QuoteAccount
import dev.valnook.domain.quote.QuoteFetchResult
import dev.valnook.domain.quote.QuoteGap
import dev.valnook.domain.quote.QuoteGapFill
import dev.valnook.domain.quote.QuoteProviderId
import dev.valnook.domain.quote.QuoteSync
import dev.valnook.domain.quote.QuoteSyncError
import dev.valnook.domain.quote.QuoteSyncException
import dev.valnook.domain.quote.QuoteSyncStatus
import dev.valnook.domain.quote.UnavailableQuoteSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The question about missing days: filled from EODHD after confirming, ignored, or left for the next opening. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuoteGapViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun prepare() = Dispatchers.setMain(dispatcher)
    @After fun close() = Dispatchers.resetMain()

    private class FakeSync(keys: Set<QuoteProviderId>) : QuoteSync by UnavailableQuoteSync {
        val status = MutableStateFlow(QuoteSyncStatus(available = true, savedKeys = keys))
        val gaps = MutableStateFlow(listOf(
            QuoteGap(listOf(1, 2), 10, "Example index fund", listOf(20_370, 20_371), "SPY.US"),
            QuoteGap(listOf(3), 11, "Example growth fund", listOf(20_371), null)))
        val calls = mutableListOf<String>()
        var fillError: QuoteSyncError? = null
        override fun observeStatus() = status
        override fun observeGaps() = gaps
        override suspend fun account(): QuoteAccount {
            calls += "account"
            return ACCOUNT
        }
        override suspend fun fillGaps(ids: List<Long>): QuoteGapFill {
            calls += "fill:$ids"
            fillError?.let { throw QuoteSyncException(it) }
            return FILLED
        }
        override suspend fun ignoreGaps(ids: List<Long>) { calls += "ignore:$ids" }
    }

    private fun TestScope.model(sync: FakeSync) = QuoteGapViewModel(sync).also { runCurrent() }
    private suspend fun QuoteGapViewModel.end() = viewModelScope.coroutineContext.job.cancelAndJoin()

    @Test fun filling_reads_the_calls_left_first_and_asks_only_for_instruments_with_a_code() = runTest(dispatcher) {
        val sync = FakeSync(QuoteProviderId.entries.toSet())
        val vm = model(sync)
        assertEquals(1, fillableGaps(vm.gaps.value, vm.status.value).size)
        vm.askFill()
        assertEquals(QuoteGapStep.Checking, vm.step.value)
        runCurrent()
        assertEquals(QuoteGapStep.Confirm(ACCOUNT), vm.step.value)
        // Cancelled, the question stays.
        vm.cancelFill()
        assertEquals(QuoteGapStep.Idle, vm.step.value)
        assertFalse(vm.closed.value)
        vm.askFill(); runCurrent()
        vm.confirmFill(); runCurrent()
        assertEquals(listOf("account", "account", "fill:[1, 2]"), sync.calls)
        assertEquals(QuoteGapStep.Done(FILLED), vm.step.value)
        vm.finish()
        assertTrue(vm.closed.value)
        assertEquals(QuoteGapStep.Idle, vm.step.value)
        vm.end()
    }

    @Test fun a_failed_fill_is_shown_and_its_gaps_wait_for_the_next_opening() = runTest(dispatcher) {
        val sync = FakeSync(QuoteProviderId.entries.toSet()).apply { fillError = QuoteSyncError.QUOTA_EXCEEDED }
        val vm = model(sync)
        vm.askFill(); runCurrent()
        vm.confirmFill(); runCurrent()
        assertEquals(QuoteGapStep.Failed(QuoteSyncError.QUOTA_EXCEEDED), vm.step.value)
        vm.finish()
        assertTrue(vm.closed.value)
        assertFalse(sync.calls.any { it.startsWith("ignore") })
        vm.end()
    }

    @Test fun ignoring_covers_every_gap_and_later_changes_nothing() = runTest(dispatcher) {
        val sync = FakeSync(setOf(QuoteProviderId.FINNHUB))
        val vm = model(sync)
        // Without an EODHD key nothing can be filled, so filling is not even asked.
        assertTrue(fillableGaps(vm.gaps.value, vm.status.value).isEmpty())
        vm.askFill(); runCurrent()
        assertEquals(QuoteGapStep.Idle, vm.step.value)
        vm.later()
        assertTrue(vm.closed.value)
        assertTrue(sync.calls.isEmpty())
        val again = model(sync)
        again.ignore(); runCurrent()
        assertTrue(again.closed.value)
        assertEquals(listOf("ignore:[1, 2, 3]"), sync.calls)
        vm.end()
        again.end()
    }

    private companion object {
        val ACCOUNT = QuoteAccount(paid = false, usedToday = 4, dailyLimit = 20, extraLeft = 100)
        val FILLED = QuoteGapFill(1, 0, QuoteFetchResult(1, 20_370, 20_370, false))
    }
}
