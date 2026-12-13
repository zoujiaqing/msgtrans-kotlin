package msgtrans.transport

import kotlinx.coroutines.*
import neton.io.net.runReactor
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class CallBudgetTest {
    @Test fun boundedBeforeDispatchAndReleasedAfterCancellation() = runReactor {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val server = Transport.bind(this, "127.0.0.1", 21761) { c ->
            c.onRequest { _, _ -> entered.complete(Unit); release.await(); byteArrayOf(42) }
        }
        val accepting = launch { server.acceptLoop() }
        val events = mutableListOf<CallCompletion>()
        val client = Transport.connect(this, "127.0.0.1", 21761, ConnectionConfig(
            maxInFlightRequests = 1, maxWaitingRequests = 1, maxCallBytes = 2,
            observeCall = { events.add(it); error("observer") },
        ))
        try {
            val expired = assertFailsWith<RequestTimeoutException> { client.requestWithin(ByteArray(1), Duration.ZERO) }
            assertFalse(expired.mayHaveBeenSent)
            val first = async { client.request(ByteArray(1)) }
            entered.await()
            assertFailsWith<CallRejectedException> { client.send(ByteArray(2)) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { client.request(ByteArray(1)) }
            assertEquals(CallUsage(2, 0, 2), client.callUsage())
            assertFailsWith<CallRejectedException> { client.request(ByteArray(0)) }
            waiting.cancelAndJoin()
            assertFailsWith<RequestTimeoutException> { client.requestWithin(ByteArray(1), 20.milliseconds) }
            assertEquals(CallUsage(1, 0, 1), client.callUsage())
            release.complete(Unit)
            assertContentEquals(byteArrayOf(42), first.await())
            assertEquals(CallUsage(), client.callUsage())
            assertTrue(events.any { it.phase == CallPhase.SLOT && it.result == CallResult.TIMEOUT && !it.mayHaveBeenSent })
            assertTrue(events.any { it.result == CallResult.CANCELLED })
            assertEquals(2, events.count { it.result == CallResult.REJECTED })
        } finally {
            release.complete(Unit)
            client.close()
            accepting.cancelAndJoin()
            server.close()
        }
    }

    @Test fun timeoutAfterSubmissionDoesNotUndoWork() = runReactor {
        val release = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        val server = Transport.bind(this, "127.0.0.1", 21763) { c ->
            c.onRequest { _, _ ->
                release.await()
                committed.complete(Unit)
                byteArrayOf(1)
            }
        }
        val accepting = launch { server.acceptLoop() }
        val client = Transport.connect(this, "127.0.0.1", 21763)
        try {
            val failure = assertFailsWith<RequestTimeoutException> {
                client.requestWithin(byteArrayOf(1), 100.milliseconds)
            }
            assertTrue(failure.mayHaveBeenSent)
            assertEquals(CallUsage(), client.callUsage())
            release.complete(Unit)
            withTimeout(2_000) { committed.await() }
            assertContentEquals(byteArrayOf(1), client.request(byteArrayOf(2)))
        } finally {
            release.complete(Unit)
            client.close()
            accepting.cancelAndJoin()
            server.close()
        }
    }
}
