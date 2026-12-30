package ch.nokillswit.query

import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.BY_PATH
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.assets
import ch.nokillswit.catalog.page
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.plugins.isInvalidRegex
import ch.nokillswit.plugins.isOutOfTemporarySpace
import ch.nokillswit.plugins.isQueryCanceled
import ch.nokillswit.plugins.safeForLog
import io.ktor.util.AttributeKey
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory

val QueryServiceKey = AttributeKey<QueryService>("QueryService")

/** Queries at once in the whole process: each may keep a connection busy for its whole budget. */
private const val MAX_CONCURRENT_QUERIES = 4

/** One to run and one for the editor, which checks while somebody types. */
private const val MAX_QUERIES_PER_ACCOUNT = 2
private const val QUERY_TIMEOUT_SECONDS = 5
private const val NARROW_IT = "narrow it down, or start it from something specific"

private val logger = LoggerFactory.getLogger(QueryService::class.java)

/** Checks and runs catalog queries. */
class QueryService(private val database: R2dbcDatabase) {
    private val slots = QuerySlots(MAX_CONCURRENT_QUERIES, MAX_QUERIES_PER_ACCOUNT)

    /** [withOwnerKeys] false leaves out the keys of the owners: an agent has `list_owners` for them. */
    suspend fun vocabulary(withOwnerKeys: Boolean = true): QueryVocabularyResponse = suspendTransaction(database) {
        vocabulary(classificationKeys(), if (withOwnerKeys) ownerKeys() else null)
    }

    private suspend fun classificationKeys(): List<String> =
        SqlText("SELECT key FROM classifications WHERE NOT marked_as_deleted ORDER BY position, key").rows { it.text("key") }

    private suspend fun ownerKeys(): List<String> =
        SqlText("SELECT key FROM owners WHERE NOT marked_as_deleted ORDER BY key").rows { it.text("key") }

    /** What is wrong with [text]; empty when it would run. */
    suspend fun check(text: String, userId: UInt): List<QueryDiagnostic> = try {
        val patterns = RegexPattern.allIn(bind(text, Reach.EVERYTHING, teams = true).block)
        if (patterns.isNotEmpty()) slots.withSlot(userId) { requireRegexes(patterns) }
        emptyList()
    } catch (e: InvalidQueryException) {
        e.diagnostics
    }

    /**
     * One page of the assets the query returns to [reach], by path: the total and the pages are of those alone. [teams] as in
     * [evaluate].
     */
    suspend fun run(
        text: String,
        paging: PageRequest,
        userId: UInt,
        reach: Reach,
        teams: Boolean,
    ): AssetPage = evaluate(text, userId, reach, teams) { query ->
        val limit = "SELECT c.total, p.id FROM (SELECT count(*) AS total FROM found) c LEFT JOIN (" +
            "SELECT a.id, row_number() OVER (ORDER BY $BY_PATH) AS place FROM $ASSET_WITH_PARENTS " +
            "WHERE a.id IN (SELECT f.id FROM found f) ORDER BY place"
        val rows = SqlText("WITH found AS MATERIALIZED (").add(idsOf(query, reach)).sql(") $limit").page(paging)
            .sql(") p ON TRUE ORDER BY p.place").rows { it.int("total") to it.idOrNull("id") }
        paging.toPage(assets(rows.mapNotNull { it.second }), rows.first().first.toLong())
    }

    /**
     * Runs [block] over the bound query [text] in a read-only transaction under the query budget. A refused query is an
     * [InvalidQueryException], one that runs out of time or of temporary space included; a `429` says that too many run already, in
     * all or for [userId]. A [reach] that hides databases is refused some comparisons ([QueryBinder]). Without [teams], for an
     * integration key, the lists of entities of Toadie hold no team and no person: a reach cannot say so, since a key that sees
     * everything has the reach of a person.
     */
    internal suspend fun <T> evaluate(
        text: String,
        userId: UInt,
        reach: Reach,
        teams: Boolean,
        block: suspend (BoundQuery) -> T,
    ): T {
        val query = bind(text, reach, teams)
        return slots.withSlot(userId) {
            requireRegexes(RegexPattern.allIn(query.block))
            budgeted { block(query) }
        }
    }

    private suspend fun <T> budgeted(block: suspend () -> T): T = translatingFailures(::overBudget) {
        suspendTransaction(database, readOnly = true) {
            queryTimeout = QUERY_TIMEOUT_SECONDS
            block()
        }
    }

    private fun overBudget(failure: Exception): InvalidQueryException? = when {
        failure.isQueryCanceled() -> refused(QueryCode.TIMEOUT, "The query took longer than $QUERY_TIMEOUT_SECONDS seconds: $NARROW_IT")
        failure.isOutOfTemporarySpace() -> {
            // The disk may be full for another reason than this query, which only an operator can tell.
            logger.warn("A query ran out of temporary space", failure.safeForLog())
            refused(QueryCode.TOO_MUCH_SPACE, "The query needs more temporary disk space than a query may use: $NARROW_IT")
        }
        else -> null
    }

    private fun refused(code: QueryCode, message: String) = InvalidQueryException(listOf(code.at(null, message)))

    private suspend fun bind(text: String, reach: Reach, teams: Boolean): BoundQuery {
        val query = try {
            parseQuery(text)
        } catch (expected: QueryException) {
            throw InvalidQueryException(listOf(expected.diagnostic))
        }
        val binder = suspendTransaction(database) { QueryBinder(classificationKeys(), ownerKeys(), teams, reach) }
        return binder.bind(query) ?: throw InvalidQueryException(binder.diagnostics)
    }

    /**
     * Only PostgreSQL knows what its regular expressions accept. They are tried in one statement, so that compiling all of them has
     * one budget; which one it refused is only asked when it refused, and no further than that one.
     */
    private suspend fun requireRegexes(patterns: List<RegexPattern>) {
        if (patterns.isEmpty() || accepts(patterns)) return
        val refused = patterns.first { !accepts(listOf(it)) }
        val message = "This is not a regular expression PostgreSQL accepts"
        throw InvalidQueryException(listOf(QueryCode.INVALID_REGEX.at(refused.span, message)))
    }

    private suspend fun accepts(patterns: List<RegexPattern>): Boolean = try {
        budgeted {
            val statement = patterns.foldIndexed(SqlText("SELECT true")) { index, sql, regex ->
                sql.sql(", ''${regex.operator}").bind(regex.pattern).sql(" AS p$index")
            }
            translatingFailures({ if (it.isInvalidRegex()) RefusedRegex() else null }) { statement.rows { } }
        }
        true
    } catch (_: RefusedRegex) {
        false
    }

    private class RefusedRegex : RuntimeException()
}
