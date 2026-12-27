package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.LineageSlots
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val OWN_STILL_READ = "Your other pictures of the lineage are still being read: try again when they are done"
private const val TOO_MANY = "Too many pictures of the lineage are being read: try again in a moment"

/** One account gets its share of the slots and no more, a request waits for one, and every way out gives it back. */
class LineageSlotsTest {
    /** Holds a slot for each of [users] while [block] runs. */
    private suspend fun LineageSlots.holding(vararg users: UInt, block: suspend () -> Unit): Unit = coroutineScope {
        val release = CompletableDeferred<Unit>()
        // Undispatched: each has its slot, or waits for one, when the next is started.
        val held = users.map { user -> async(start = CoroutineStart.UNDISPATCHED) { withSlot(user) { release.await() } } }
        try {
            block()
        } finally {
            release.complete(Unit)
            held.forEach { it.await() }
        }
    }

    /** Every slot can be taken again: two by each of two accounts. */
    private suspend fun LineageSlots.assertAllFree() = holding(1u, 1u, 2u, 2u) {
        assertEquals(TOO_MANY, assertFailsWith<TooManyRequestsException> { withSlot(3u) { } }.message)
    }

    @Test
    fun `an account's third read is refused while another account gets in, and the fifth is refused`() = runBlocking<Unit> {
        for (patience in listOf(Duration.ZERO, 200.milliseconds)) {
            val slots = LineageSlots(patience = patience)
            slots.holding(1u, 1u, 2u) {
                assertEquals(OWN_STILL_READ, assertFailsWith<TooManyRequestsException> { slots.withSlot(1u) { } }.message)
                assertEquals("ran", slots.withSlot(3u) { "ran" })
                slots.holding(2u) {
                    assertEquals(TOO_MANY, assertFailsWith<TooManyRequestsException> { slots.withSlot(3u) { } }.message)
                }
            }
            slots.assertAllFree()
        }
    }

    @Test
    fun `a request that waits gets in when a slot is freed in time`() = runBlocking<Unit> {
        // Patience that the test never reaches: what is asserted is that the waiter gets in, not when.
        val slots = LineageSlots(total = 1, patience = 30.seconds)
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { slots.withSlot(1u) { release.await() } }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { slots.withSlot(2u) { "ran" } }
        assertEquals(false, waiter.isCompleted)
        release.complete(Unit)
        assertEquals("ran", waiter.await())
        first.await()
    }

    @Test
    fun `a read that fails, one that is refused and one that is cancelled leave every slot free`() = runBlocking<Unit> {
        val slots = LineageSlots(patience = Duration.ZERO)
        repeat(5) { assertFailsWith<IllegalStateException> { slots.withSlot(1u) { error("no") } } }
        slots.holding(1u, 1u) { repeat(5) { assertFailsWith<TooManyRequestsException> { slots.withSlot(1u) { } } } }
        slots.assertAllFree()

        // Cancelled while it reads.
        val reading = launch(start = CoroutineStart.UNDISPATCHED) { slots.withSlot(1u) { CompletableDeferred<Unit>().await() } }
        reading.cancelAndJoin()
        slots.assertAllFree()

        // Cancelled while it waits, for the total and for its account's share: it never held anything.
        val patient = LineageSlots(patience = 30.seconds)
        patient.holding(1u, 1u, 2u, 2u) {
            for (user in listOf(1u, 3u)) {
                var ran = false
                val waiting = launch(start = CoroutineStart.UNDISPATCHED) { patient.withSlot(user) { ran = true } }
                waiting.cancelAndJoin()
                assertEquals(false, ran)
            }
        }
        patient.holding(1u, 1u, 3u, 3u) { }
    }
}
