package ch.nokillswit.integration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `ClientBudget` (`integration/IntegrationLimits.kt`), the per-client allowance window [IntegrationLimits] delegates its request
 * window to: one unit per take, the window reset, the clock going backwards, the bounded LRU map and the `Retry-After` arithmetic.
 * `IntegrationLimitsTest` pins the request window's own behaviour.
 */
class ClientBudgetTest {
    private var now = 1_000_000L

    private fun budget(perMinute: Int, capacity: Int = 16) = ClientBudget({ now }, perMinute, capacity)

    @Test
    fun `a take spends one unit and a take past the window is refused`() {
        val budget = budget(perMinute = 2)
        assertTrue(budget.take(1u))
        assertTrue(budget.take(1u))
        assertFalse(budget.take(1u))
        // Another client has its own window.
        assertTrue(budget.take(2u))
        assertEquals(1, budget.retryAfterSeconds(9u), "a client with no window can retry at once")
    }

    @Test
    fun `the window reopens a minute after it started and a clock that went backwards restarts it`() {
        val budget = budget(perMinute = 1)
        assertTrue(budget.take(1u))
        assertFalse(budget.take(1u))
        now += 59_999
        assertFalse(budget.take(1u))
        now += 1
        assertTrue(budget.take(1u), "the window reopened with its full budget")
        assertFalse(budget.take(1u))
        now -= 5_000
        assertTrue(budget.take(1u), "a clock before the window start restarts it")
        assertFalse(budget.take(1u))
    }

    @Test
    fun `Retry-After is the whole seconds until the window reopens, between 1 and 60`() {
        val budget = budget(perMinute = 1)
        assertTrue(budget.take(1u))
        assertEquals(60, budget.retryAfterSeconds(1u))
        now += 1
        assertEquals(60, budget.retryAfterSeconds(1u), "59.999 s rounds up")
        now += 29_000
        assertEquals(31, budget.retryAfterSeconds(1u))
        now += 30_998
        assertEquals(1, budget.retryAfterSeconds(1u))
        now += 100_000
        assertEquals(1, budget.retryAfterSeconds(1u), "never below 1")
    }

    @Test
    fun `the map is bounded and evicts the least recently used client`() {
        val budget = budget(perMinute = 1, capacity = 2)
        assertTrue(budget.take(1u))
        assertTrue(budget.take(2u))
        assertFalse(budget.take(1u), "touching client 1 makes client 2 the eldest")
        assertTrue(budget.take(3u))
        assertEquals(2, budget.count())
        assertTrue(budget.take(2u), "client 2 was evicted, so it starts a fresh window")
    }
}
