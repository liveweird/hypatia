package ch.nokillswit.query

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.BY_PATH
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
import ch.nokillswit.plugins.isQueryCanceled
import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Semaphore
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val QueryServiceKey = AttributeKey<QueryService>("QueryService")

/** Queries at once in the whole process: each may keep a connection busy for its whole budget. */
private const val MAX_CONCURRENT_QUERIES = 4
private const val QUERY_TIMEOUT_SECONDS = 5

/** Checks and runs catalog queries. */
class QueryService(private val database: R2dbcDatabase) {
    private val permits = Semaphore(MAX_CONCURRENT_QUERIES)

    suspend fun vocabulary(): QueryVocabularyResponse = vocabulary(suspendTransaction(database) { classificationKeys() })

    private suspend fun classificationKeys(): List<String> =
        SqlText("SELECT key FROM classifications WHERE NOT marked_as_deleted ORDER BY position, key").rows { it.text("key") }

    /** What is wrong with [text]; empty when it would run. */
    suspend fun check(text: String): List<QueryDiagnostic> = try {
        val patterns = RegexPattern.allIn(bind(text).block)
        if (patterns.isNotEmpty()) admitted { requireRegexes(patterns) }
        emptyList()
    } catch (e: InvalidQueryException) {
        e.diagnostics
    }

    /** One page of the assets the query returns, by path. */
    suspend fun run(text: String, paging: PageRequest): AssetPage = evaluate(text) { query ->
        val limit = "SELECT c.total, p.id FROM (SELECT count(*) AS total FROM found) c LEFT JOIN (" +
            "SELECT a.id, row_number() OVER (ORDER BY $BY_PATH) AS place FROM $ASSET_WITH_PARENTS " +
            "WHERE a.id IN (SELECT f.id FROM found f) ORDER BY place"
        val rows = SqlText("WITH found AS MATERIALIZED (").add(idsOf(query)).sql(") $limit").page(paging)
            .sql(") p ON TRUE ORDER BY p.place").rows { it.int("total") to it.idOrNull("id") }
        paging.toPage(assets(rows.mapNotNull { it.second }), rows.first().first.toLong())
    }

    /**
     * Runs [block] over the bound query [text] in a read-only transaction under the query budget. A refused query is an
     * [InvalidQueryException], one that runs out of time included; a `429` says that too many run already.
     */
    internal suspend fun <T> evaluate(text: String, block: suspend (BoundQuery) -> T): T {
        val query = bind(text)
        return admitted {
            requireRegexes(RegexPattern.allIn(query.block))
            budgeted { block(query) }
        }
    }

    private suspend fun <T> admitted(block: suspend () -> T): T {
        if (!permits.tryAcquire()) throw TooManyRequestsException("Too many queries are running: try again in a moment")
        try {
            return block()
        } finally {
            permits.release()
        }
    }

    private suspend fun <T> budgeted(block: suspend () -> T): T = translatingFailures({ if (it.isQueryCanceled()) tooSlow() else null }) {
        suspendTransaction(database, readOnly = true) {
            queryTimeout = QUERY_TIMEOUT_SECONDS
            block()
        }
    }

    private fun tooSlow(): InvalidQueryException {
        val message = "The query took longer than $QUERY_TIMEOUT_SECONDS seconds: narrow it down, or start it from something specific"
        return InvalidQueryException(listOf(QueryCode.TIMEOUT.at(null, message)))
    }

    private suspend fun bind(text: String): BoundQuery {
        val query = try {
            parseQuery(text)
        } catch (expected: QueryException) {
            throw InvalidQueryException(listOf(expected.diagnostic))
        }
        val binder = QueryBinder(suspendTransaction(database) { classificationKeys() })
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
