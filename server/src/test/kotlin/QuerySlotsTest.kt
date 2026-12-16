package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.query.QuerySlots
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

/** One account gets its share of the slots and no more, and every way out gives a slot back. */
class QuerySlotsTest {
    private val slots = QuerySlots(total = 4, perAccount = 2)

    @Test
    fun `one account takes two slots, others still get theirs, and the fifth query is turned away`() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        val running = listOf(1u, 1u, 2u).map { user -> async { slots.withSlot(user) { release.await() } } }
        kotlinx.coroutines.yield()

        val greedy = assertFailsWith<TooManyRequestsException> { slots.withSlot(1u) { } }
        assertEquals("Your other queries are still running: try again when they finish", greedy.message)
        assertEquals("ran", slots.withSlot(3u) { "ran" })

        val fourth = async { slots.withSlot(2u) { release.await() } }
        kotlinx.coroutines.yield()
        val full = assertFailsWith<TooManyRequestsException> { slots.withSlot(3u) { } }
        assertEquals("Too many queries are running: try again in a moment", full.message)

        release.complete(Unit)
        (running + fourth).forEach { it.await() }
        assertEquals("ran", slots.withSlot(1u) { slots.withSlot(1u) { "ran" } }, "both slots of the account are back")
    }

    @Test
    fun `a query that fails or is turned away gives its slot back`() = runBlocking<Unit> {
        repeat(10) { assertFailsWith<IllegalStateException> { slots.withSlot(1u) { error("no") } } }
        slots.withSlot(1u) {
            slots.withSlot(1u) {
                repeat(10) { assertFailsWith<TooManyRequestsException> { slots.withSlot(1u) { } } }
            }
        }
        assertEquals("ran", slots.withSlot(1u) { slots.withSlot(1u) { "ran" } })
    }
}
