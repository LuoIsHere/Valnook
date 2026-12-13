package dev.valnook.domain.coroutines

import kotlin.coroutines.cancellation.CancellationException

/**
 * [runCatching] for code that suspends. A cancel is thrown on, never turned into a failure: a caught cancel would let
 * the caller carry on as if the call had merely failed, after its coroutine was asked to stop. Every other throwable
 * becomes a failure, as with [runCatching].
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}
