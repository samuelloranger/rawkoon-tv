package cloud.rawkoon.tv.live

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUpdatesBufferTest {

    private suspend fun awaitCount(received: List<String>, count: Int, timeoutMs: Long = 10_000) =
        withTimeout(timeoutMs) { while (received.size < count) delay(10) }

    private suspend fun awaitSubscriptions(socket: MutableSharedFlow<String>, count: Int, timeoutMs: Long = 10_000) =
        withTimeout(timeoutMs) { while (socket.subscriptionCount.value < count) delay(10) }

    private fun ioScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The review round-3 model of the real failure, replacing the round-1 model (a suspending
     * SharedFlow.emit collected on Dispatchers.Default, which cannot lose by construction):
     * the SDK's socket thread sets messages into a MutableStateFlow (setValue conflates whatever
     * the collector has not taken yet), an SDK-internal collector emits them into a replay-0,
     * extra-0 SharedFlow whose emit suspends until an app collector is parked, and the app's
     * delivery blocks its (single, main-like) thread handling the first message. The bridge must
     * keep draining the SDK stage while delivery is blocked — with the producer on the delivery
     * thread, the second emit would never return until the latch releases and the socket thread's
     * next setValue would conflate the second message away.
     */
    @Test
    fun `channel bridge drains a conflating socket while delivery blocks its thread`() = runBlocking {
        val socketState = MutableStateFlow<String?>(null)
        val shared = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 0)
        val taken = CopyOnWriteArrayList<String>()
        val sdkStage = async(Dispatchers.IO) {
            socketState.filterNotNull().collect { value ->
                shared.emit(value)
                taken += value
            }
        }
        val collectScope = ioScope()
        val mainLike = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fake-main").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val deliveryGate = CountDownLatch(1)
        val received = CopyOnWriteArrayList<String>()
        val job = async(mainLike) {
            shared.bufferedViaChannel(collectScope).collect { value ->
                received += value
                // Delivery holding the thread (a seek, a draw) on the first message
                if (value == "queue-1") deliveryGate.await(60, TimeUnit.SECONDS)
            }
        }
        try {
            // The bridge producer must be parked on the shared flow before the socket stage
            // emits: an emit with zero subscribers returns at once and drops the message, which
            // under full-suite load is exactly how queue-1/state-1 used to vanish here
            awaitSubscriptions(shared, 1, timeoutMs = 30_000)
            val messages = listOf("queue-1", "state-1", "queue-2")
            messages.forEachIndexed { index, message ->
                socketState.value = message
                // The SDK stage took this one (its emit returned) even though delivery is
                // still blocked on queue-1: the bridge drained it into the channel
                awaitCount(taken, index + 1, timeoutMs = 30_000)
            }
            assertEquals(messages, taken.toList())
            deliveryGate.countDown()
            awaitCount(received, 3, timeoutMs = 30_000)
            assertEquals(messages.toSet(), received.toSet())
        } finally {
            deliveryGate.countDown()
            job.cancelAndJoin()
            sdkStage.cancelAndJoin()
            collectScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            mainLike.close()
        }
    }

    @Test
    fun `buffered subscriptions keep back-to-back socket messages while delivery is busy`() = runBlocking {
        // The SDK's shared socket flow: replay 0 and nowhere extra to queue a burst.
        val socket = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 0)
        val collectScope = ioScope()
        val received = CopyOnWriteArrayList<String>()
        val delivery: Flow<String> = merge(
            socket.bufferedViaChannel(collectScope).filter { it.startsWith("queue") },
            socket.bufferedViaChannel(collectScope).filter { it.startsWith("state") },
        )
        val job = async(Dispatchers.Default) {
            delivery.collect { value ->
                received += value
                delay(100)
            }
        }
        try {
            awaitSubscriptions(socket, 2)
            socket.emit("queue-1")
            socket.emit("state-1")
            socket.emit("queue-2")
            awaitCount(received, 3)
            // Both subscriptions run concurrently, so their merged order is not the emit order;
            // what matters is that none of the burst was lost (the unbuffered flow drops it).
            assertEquals(setOf("queue-1", "state-1", "queue-2"), received.toSet())
        } finally {
            job.cancelAndJoin()
            collectScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun `buffered emissions do not wait for slow delivery`() = runBlocking {
        val socket = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 0)
        val collectScope = ioScope()
        val received = CopyOnWriteArrayList<String>()
        val job = async(Dispatchers.Default) {
            socket.bufferedViaChannel(collectScope).collect { value ->
                received += value
                delay(500)
            }
        }
        try {
            awaitSubscriptions(socket, 1)
            // Producer side of the SDK socket: three quick emits must complete without the
            // downstream delay between them (that delay is what used to lose the first message:
            // unbuffered, the collector is still busy with the previous one when the next lands).
            val started = System.nanoTime()
            socket.emit("one")
            socket.emit("two")
            socket.emit("three")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("emits took ${elapsedMs}ms behind slow delivery", elapsedMs < 1_000)
            awaitCount(received, 3)
            assertEquals(listOf("one", "two", "three"), received.toList())
        } finally {
            job.cancelAndJoin()
            collectScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
