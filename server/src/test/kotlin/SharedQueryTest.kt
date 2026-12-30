package ch.nokillswit

import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TOADIE_OWNER_MAP
import ch.nokillswit.infra.db.SharedQuery
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.query.QueryBinder
import ch.nokillswit.query.idsOf
import ch.nokillswit.query.parseQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A `WITH` query that a statement gets because it names it (`SqlText`): pure, no database. */
class SharedQueryTest {

    private val shared = SharedQuery("given_once", "SELECT 1 AS n")
    private val head = "given_once AS MATERIALIZED (SELECT 1 AS n)"
    private val read = "(SELECT n FROM given_once)"

    @Test
    fun `a statement that names it gets it at its head, before the WITH queries it has`() {
        assertEquals("WITH $head SELECT $read", shared.headOf("SELECT $read"))
        assertEquals("WITH $head, a AS (SELECT 1) SELECT $read", shared.headOf("WITH a AS (SELECT 1) SELECT $read"))
        val walk = "w(n) AS (SELECT 1) SELECT $read"
        assertEquals("WITH RECURSIVE $head, $walk", shared.headOf(" WITH RECURSIVE $walk"))
        assertEquals("with\n$head, a AS (SELECT 1) SELECT $read", shared.headOf("with\na AS (SELECT 1) SELECT $read"))
        assertEquals("SELECT 1", shared.headOf("SELECT 1"))
    }

    @Test
    fun `a query that asks for owners many times builds the map of Toadie's once`() {
        val text = "MATCH (s:Schema)-[:HAS]->(t:Table) " +
            "WHERE s.owner = 'retail' OR t.owner = 'retail' OR t.owner IS NULL OR t.toadieOwner = 'retail' RETURN t"
        val binder = QueryBinder(emptyList(), listOf("retail"), teams = true, reach = Reach.EVERYTHING)
        val query = checkNotNull(binder.bind(parseQuery(text)))

        // As `QueryService` wraps the ids.
        val statement = SqlText("WITH found AS MATERIALIZED (").add(idsOf(query, Reach.EVERYTHING))
            .sql(") SELECT count(*) FROM found").statement()

        assertTrue(statement.startsWith("WITH ${TOADIE_OWNER_MAP.name} AS MATERIALIZED ("), statement.take(80))
        assertTrue("), found AS MATERIALIZED (" in statement)
        assertEquals(1, statement.split("jsonb_object_agg").size - 1, "the map is built in one place")
        assertEquals(13, statement.split("FROM ${TOADIE_OWNER_MAP.name})").size - 1, "and read by every place that asks")
    }
}
