package com.mangatranslator.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Must be called at the top of any `catch (e: Exception)` inside a `suspend` function
 * or coroutine so that `JobCancellationException` and `TimeoutCancellationException`
 * propagate cleanly instead of being misclassified as E999.
 */
fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}

/**
 * Cancellation-safe replacement for `kotlin.runCatching` inside `suspend` functions.
 */
suspend inline fun <T> suspendRunCatching(crossinline block: suspend () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
}

/**
 * Execute an OkHttp [request] in a coroutine-cancellable manner:
 * if the calling coroutine is cancelled or hits `withTimeoutOrNull`, `call.cancel()` is
 * invoked immediately to close the underlying socket and unblock I/O (`execute()` / stream reads).
 */
suspend inline fun <T> OkHttpClient.executeCancellable(
    request: Request,
    crossinline onResponse: suspend (Response) -> T
): T = coroutineScope {
    val call = newCall(request)
    // awaitCancellation() runs its finally block immediately upon parent cancellation/timeout
    // (unlike Job.invokeOnCompletion, which only fires after the blocked child already finished).
    val cancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        call.execute().use { response ->
            currentCoroutineContext().ensureActive()
            onResponse(response)
        }
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        cancelWatcher.cancel()
    }
}
