package dev.valnook.domain

import dev.valnook.domain.coroutines.runCatchingCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RunCatchingCancellableTest {
    @Test fun a_value_or_a_failure_comes_back_as_with_run_catching() {
        assertEquals(3, runCatchingCancellable { 1 + 2 }.getOrNull())
        assertTrue(runCatchingCancellable<Int> { throw IOException("offline") }.exceptionOrNull() is IOException)
    }

    @Test fun a_cancel_is_thrown_on() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var after = false
        val job = launch {
            runCatchingCancellable { started.complete(Unit); awaitCancellation() }
            after = true
        }
        started.await()
        job.cancelAndJoin()
        // Nothing after the call ran, as it would have with runCatching.
        assertFalse(after)
    }
}
