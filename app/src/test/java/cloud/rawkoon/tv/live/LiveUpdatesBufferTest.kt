package cloud.rawkoon.tv.live

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUpdatesBufferTest {

    private suspend fun awaitCount(received: List<String>, count: Int) =
        withTimeout(10_000) { while (received.size < count) delay(10) }

    private suspend fun awaitSubscriptions(socket: MutableSharedFlow<String>, count: Int) =
        withTimeout(10_000) { while (socket.subscriptionCount.value < count) delay(10) }

    @Test
    fun `buffered subscriptions keep back-to-back socket messages while delivery is busy`() = runBlocking {
        // The SDK's shared socket flow: replay 0 and nowhere extra to queue a burst.
        val socket = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 0)
        val received = CopyOnWriteArrayList<String>()
        val delivery: Flow<String> = merge(
            socket.bufferedUnlimited().filter { it.startsWith("queue") },
            socket.bufferedUnlimited().filter { it.startsWith("state") },
        )
        val job = async(Dispatchers.Default) {
            delivery.collect { value ->
                received += value
                delay(100)
            }
        }
        // Ready to receive before the burst, as a connected socket would be.
        awaitSubscriptions(socket, 2)

        // Delivery is the slow part in the app (it seeks the player); emit anyway, back to back.
        socket.emit("queue-1")
        socket.emit("state-1")
        socket.emit("queue-2")

        awaitCount(received, 3)
        // Both subscriptions run concurrently, so their merged order is not the emit order;
        // what matters is that none of the burst was lost (the unbuffered flow drops it).
        assertEquals(setOf("queue-1", "state-1", "queue-2"), received.toSet())
        job.cancelAndJoin()
    }

    @Test
    fun `buffered emissions do not wait for slow delivery`() = runBlocking {
        val socket = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 0)
        val received = CopyOnWriteArrayList<String>()
        val job = async(Dispatchers.Default) {
            socket.bufferedUnlimited().collect { value ->
                received += value
                delay(500)
            }
        }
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
        job.cancelAndJoin()
    }
}
