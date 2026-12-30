package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.withStatementBudget
import ch.nokillswit.plugins.isQueryCanceled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** `infra/db/StatementBudget.kt`: the time a caller has left is the time PostgreSQL gives its statements. */
class StatementBudgetTest {
    /** What PostgreSQL has as the timeout of a statement, in a transaction whose own is [own] seconds; null leaves the default. */
    private suspend fun timeout(own: Int? = null): String = suspendTransaction(sharedDatabaseForTests()) {
        own?.let { queryTimeout = it }
        shown()
    }

    private suspend fun shown(): String =
        SqlText("SELECT current_setting('statement_timeout')").rows { it.get(0, String::class.java) }.single()

    private fun String.seconds(): Int = Duration.parse(this).inWholeSeconds.toInt()

    /** Budgets of 20 s and more: a loaded machine may take seconds to connect. */
    @Test
    fun `a statement gets what is left of the budget, never more than its transaction allows, and nothing outlives it`() = runBlocking {
        val usual = timeout()
        withStatementBudget(20.seconds) {
            assertTrue(timeout().seconds() in 1..20)
            assertTrue(timeout(own = 0).seconds() in 1..20, "0 is no limit, so the budget is the limit")
            assertTrue(timeout(own = 100).seconds() in 1..20)
            assertEquals("1s", timeout(own = 1))
        }
        assertEquals(usual, timeout())
        withStatementBudget(Duration.ZERO) { assertEquals("1s", timeout(), "a budget that is used up is never 0, which is no limit") }
    }

    @Test
    fun `the statements of one transaction share the budget`() = runBlocking {
        withStatementBudget(40.seconds) {
            suspendTransaction(sharedDatabaseForTests()) {
                val before = shown().seconds()
                delay(1_100.milliseconds)
                val after = shown().seconds()
                assertTrue(after in 1..<before, "$before s, then $after s")
            }
        }
    }

    @Test
    fun `a statement that is still running then is stopped in the database`() = runBlocking {
        val asked = TimeSource.Monotonic.markNow()
        val failure = assertFails {
            withStatementBudget(1.seconds) {
                suspendTransaction(sharedDatabaseForTests()) { SqlText("SELECT pg_sleep(25)").rows { } }
            }
        }
        assertTrue(failure.isQueryCanceled(), "$failure")
        assertTrue(asked.elapsedNow() < 20.seconds, "${asked.elapsedNow()}")
    }
}
