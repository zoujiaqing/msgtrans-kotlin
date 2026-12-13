@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package msgtrans.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource

enum class CallPhase { ADMISSION, DISPATCH, SLOT, ENCODE, ROOM, OUTBOUND, RESPONSE }
enum class CallResult { COMPLETED, REJECTED, TIMEOUT, CANCELLED, FAILED }

data class CallCompletion(
    val phase: CallPhase,
    val result: CallResult,
    val elapsed: Duration,
    val mayHaveBeenSent: Boolean,
)

data class CallUsage(val requests: Int = 0, val sends: Int = 0, val bytes: Long = 0)
class CallRejectedException(message: String) : IllegalStateException(message)

internal class Call {
    val start = TimeSource.Monotonic.markNow()
    var phase = CallPhase.ADMISSION
    var limit = Duration.INFINITE
    fun timeout() = RequestTimeoutException(id, limit.inWholeMilliseconds.coerceAtLeast(0)).also {
        it.phase = phase
    }
    fun checkDeadline() {
        if (start.elapsedNow() >= limit) throw timeout()
    }
    var id = 0u
    val submitted get() = phase == CallPhase.OUTBOUND || phase == CallPhase.RESPONSE
}

/** Reservations start on the caller thread, before work can pile up in the reactor's external queue. */
internal class CallBudget(private val config: ConnectionConfig) {
    private val usage = AtomicReference(CallUsage())
    fun snapshot() = usage.load()

    private fun change(request: Boolean, bytes: Long, delta: Int) {
        while (true) {
            val before = usage.load()
            if (delta > 0) {
                if (bytes > config.maxCallBytes - before.bytes) throw CallRejectedException("call byte limit")
                if (request && before.requests >= config.maxInFlightRequests + config.maxWaitingRequests)
                    throw CallRejectedException("request limit")
                if (!request && before.sends >= config.maxConcurrentSends)
                    throw CallRejectedException("sender limit")
            }
            val after = CallUsage(
                before.requests + if (request) delta else 0,
                before.sends + if (request) 0 else delta,
                before.bytes + delta * bytes,
            )
            if (usage.compareAndSet(before, after)) return
        }
    }

    suspend inline fun <T> use(request: Boolean, size: Int, block: (Call) -> T): T {
        val call = Call()
        var result = CallResult.FAILED
        try {
            currentCoroutineContext().ensureActive()
            change(request, size.toLong(), 1)
            try {
                call.phase = CallPhase.DISPATCH
                val value = block(call)
                result = CallResult.COMPLETED
                return value
            } finally {
                change(request, size.toLong(), -1)
            }
        } catch (e: Throwable) {
            result = when (e) {
                is CancellationException -> CallResult.CANCELLED
                is RequestTimeoutException -> CallResult.TIMEOUT
                is CallRejectedException, is PayloadTooLargeException -> CallResult.REJECTED
                else -> CallResult.FAILED
            }
            throw e
        } finally {
            config.observeCall?.let { observe ->
                try {
                    observe(CallCompletion(call.phase, result, call.start.elapsedNow(), call.submitted))
                } catch (_: Throwable) { /* Diagnostics cannot change delivery. */ }
            }
        }
    }
}
