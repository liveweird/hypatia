package ch.nokillswit.infra.db

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.statements.GlobalSuspendStatementInterceptor

/** Until when the statements of a coroutine may run ([withStatementBudget]). */
private class StatementBudget(private val until: ComparableTimeMark) : AbstractCoroutineContextElement(StatementBudget) {
    /** Whole seconds, rounded up: `statement_timeout` is set in seconds here, and 0 would mean no limit. */
    fun secondsLeft(): Int {
        val left = (-until.elapsedNow()).toDouble(DurationUnit.SECONDS)
        return kotlin.math.ceil(left).toInt().coerceAtLeast(1)
    }

    companion object Key : CoroutineContext.Key<StatementBudget>
}

/**
 * Runs [block], in which PostgreSQL stops every statement that is still running when [budget] is used up, to the second. A deadline
 * of the coroutine alone does not stop a statement, and the rollback waits for it.
 * It holds for every transaction that [block] opens, in whatever service (`.claude/docs/persistence.md` "The time of an agent's
 * read"), and never gives a transaction more time than its own `queryTimeout`.
 */
internal suspend fun <T> withStatementBudget(budget: Duration, block: suspend () -> T): T =
    withContext(StatementBudget(TimeSource.Monotonic.markNow() + budget)) { block() }

/**
 * Lowers the `queryTimeout` of a transaction to what is left of the budget its coroutine runs under, which Exposed reads right after.
 * Exposed finds this class through `META-INF/services`, and asks it before every statement.
 */
class StatementBudgetInterceptor : GlobalSuspendStatementInterceptor {
    override suspend fun beforeExecution(transaction: R2dbcTransaction, context: StatementContext) {
        val left = currentCoroutineContext()[StatementBudget]?.secondsLeft() ?: return
        // Neither set nor 0 is a limit.
        val own = transaction.queryTimeout?.takeIf { it > 0 }
        if (own == null || left < own) transaction.queryTimeout = left
    }
}
