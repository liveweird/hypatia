package ch.nokillswit

import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.connectors.CatalogColumn
import ch.nokillswit.connectors.Origins
import ch.nokillswit.connectors.postgresColumnOrigins
import java.sql.ResultSet
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [postgresColumnOrigins] on the rules a real PostgreSQL writes for views of every shape. */
class PostgresViewColumnsTest {
    private lateinit var source: PostgresSource

    @BeforeTest
    fun createTables() {
        source = PostgresSource.create()
        source.execute(
            "CREATE TABLE o (id int, gone int, amount numeric, \"we ird\" text, tags text[], parent int)",
            "ALTER TABLE o DROP COLUMN gone",
            "CREATE TABLE c (id int, name varchar(20), boss int)",
        )
    }

    @AfterTest
    fun dropSource() = source.close()

    /** What the view with this [query] says of its columns, as `o.id` with a `*` for a change and a `#` for a sum over rows. */
    private fun origins(query: String): List<Set<String>> {
        source.execute("DROP VIEW IF EXISTS v", "CREATE VIEW v AS $query")
        val names = HashMap<CatalogColumn, String>()
        rows("SELECT attrelid, attnum, attrelid::regclass || '.' || attname FROM pg_attribute WHERE attnum > 0") {
            names[CatalogColumn(it.getLong(1), it.getInt(2))] = it.getString(3)
        }
        var found = emptyMap<Int, Origins<CatalogColumn>>()
        rows("SELECT ev_action::text FROM pg_rewrite WHERE ev_class = 'v'::regclass") { found = postgresColumnOrigins(it.getString(1)) }
        val columns = ArrayList<Set<String>>()
        rows("SELECT attnum FROM pg_attribute WHERE attnum > 0 AND attrelid = 'v'::regclass ORDER BY 1") {
            columns += found[it.getInt(1)].orEmpty().map { (column, how) -> names.getValue(column) + MARKS.getValue(how) }.toSet()
        }
        return columns
    }

    private fun rows(sql: String, onRow: (ResultSet) -> Unit) = source.admin().use { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(sql).use { while (it.next()) onRow(it) } }
    }

    @Test
    fun `a view's columns lead to the columns they show, through whatever stands between`() {
        val cases = mapOf(
            "SELECT id, \"we ird\" FROM o" to listOf(setOf("o.id"), setOf("o.we ird")),
            "SELECT * FROM o" to listOf("id", "amount", "we ird", "tags", "parent").map { setOf("o.$it") },
            "SELECT c.name::text, name || '(a) {b} \\ :c' AS b FROM c" to listOf(setOf("c.name"), setOf("c.name*")),
            "SELECT 1 AS a, 'a b' AS b, now() FROM o" to listOf(emptySet(), emptySet(), emptySet()),
            "SELECT id, c.name FROM o JOIN c USING (id)" to listOf(setOf("o.id"), setOf("c.name")),
            "SELECT id FROM o FULL JOIN c USING (id)" to listOf(setOf("o.id*", "c.id*")),
            "SELECT s.b, s.a FROM (SELECT id AS a, amount * 2 AS b FROM o) s" to listOf(setOf("o.amount*"), setOf("o.id")),
            "SELECT parent, sum(amount) + 1, count(*) FROM o GROUP BY parent" to listOf(setOf("o.parent"), setOf("o.amount#"), emptySet()),
            "SELECT lower(name), max(id) FROM c GROUP BY lower(name)" to listOf(setOf("c.name*"), setOf("c.id#")),
            "SELECT id, lag(amount) OVER (PARTITION BY parent ORDER BY id) FROM o WHERE tags IS NOT NULL" to
                listOf(setOf("o.id"), setOf("o.amount#")),
            "SELECT id, amount::text FROM o UNION ALL SELECT id, name FROM c" to
                listOf(setOf("o.id", "c.id"), setOf("o.amount*", "c.name")),
            "SELECT id FROM o UNION SELECT boss FROM c EXCEPT SELECT parent FROM o" to listOf(setOf("o.id", "c.boss")),
            "SELECT string_agg(\"we ird\", ',' ORDER BY id) AS a, count(*) FILTER (WHERE id > 1) AS b, sum(amount) FILTER (WHERE id > 1) " +
                "OVER () AS c FROM o GROUP BY amount, id" to listOf(setOf("o.we ird#"), emptySet(), setOf("o.amount#")),
            "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY amount) AS m FROM o" to listOf(setOf("o.amount#")),
            "SELECT f.* FROM o, ROWS FROM (unnest(o.tags), generate_series(1, o.id)) WITH ORDINALITY AS f (a, b, n)" to
                listOf(setOf("o.tags*"), setOf("o.id*"), emptySet()),
            "WITH x AS (SELECT id, sum(amount) s FROM o GROUP BY id), y AS (SELECT s FROM x) SELECT y.s, x.id FROM x, y" to
                listOf(setOf("o.amount#"), setOf("o.id")),
            "WITH RECURSIVE r AS (SELECT id, name::text AS path FROM c WHERE boss IS NULL UNION ALL " +
                "SELECT c.id, r.path || c.name FROM c JOIN r ON r.id = c.boss) SELECT id, path FROM r" to
                listOf(setOf("c.id"), setOf("c.name*")),
            "SELECT (SELECT max(o.amount) FROM o WHERE o.id = c.id), EXISTS (SELECT tags FROM o), c.id IN (SELECT parent FROM o) AS i " +
                "FROM c" to
                listOf(setOf("o.amount#"), emptySet(), setOf("o.parent*", "c.id*")),
            "SELECT (SELECT c.name FROM o LIMIT 1) AS n FROM c" to listOf(setOf("c.name")),
            "SELECT t, l.twice FROM o, unnest(o.tags) t, LATERAL (SELECT o.amount * 2 AS twice) l" to
                listOf(setOf("o.tags*"), setOf("o.amount*")),
            "SELECT CASE WHEN boss > 1 THEN name ELSE '' END, c FROM c" to listOf(setOf("c.boss*", "c.name*"), emptySet()),
            "SELECT * FROM (VALUES (1, 'x')) t (a, b)" to listOf(emptySet(), emptySet()),
        )
        for ((query, expected) in cases) assertEquals(expected, origins(query), query)
    }

    @Test
    fun `common table expressions that read each other many times over stay cheap`() {
        val steps = (1..40).joinToString { "t$it AS (SELECT a.id, b.id AS other FROM t${it - 1} a, t${it - 1} b)" }
        assertEquals(listOf(setOf("o.id")), origins("WITH t0 AS (SELECT id, id AS other FROM o), $steps SELECT other FROM t40"))
    }

    @Test
    fun `a view with more sources than anybody would look at has none`() {
        val columns = (1..700).joinToString { "c$it" }
        source.execute("CREATE TABLE wide (${(1..700).joinToString { "c$it int" }})")
        val all = origins("SELECT coalesce($columns) AS t FROM wide").single()
        assertEquals(700, all.size)
        val many = (1..700).joinToString { "s.t + c.id AS t$it" }
        assertEquals(setOf(emptySet()), origins("WITH s AS (SELECT coalesce($columns) AS t FROM wide) SELECT $many FROM s, c").toSet())
    }

    @Test
    fun `an expression as deep as a server takes it fails nothing`() {
        for (depth in listOf(300, 2_000)) origins("SELECT " + "abs(".repeat(depth) + "id" + ")".repeat(depth) + " AS a FROM o")
        origins((1..300).joinToString(" UNION ALL ") { "SELECT id FROM o" })
    }

    @Test
    fun `a rule that cannot be read says nothing`() {
        val deep = "({QUERY :targetList ({TARGETENTRY :resno 1 :expr " + "{X :arg ".repeat(5_000)
        val self = "({QUERY :rtable ({RANGETBLENTRY :rtekind 2 :joinaliasvars ({VAR :varno 1 :varattno 1})}) " +
            ":targetList ({TARGETENTRY :resno 1 :expr {VAR :varno 1 :varattno 1}})})"
        for (rule in listOf("", "<>", "(", "({QUERY", "({QUERY :targetList", "({QUERY :targetList )", "x y z", "({OTHER})", deep, self)) {
            assertEquals(emptyMap(), postgresColumnOrigins(rule), rule.take(60))
        }
    }

    private companion object {
        val MARKS = mapOf(COPY to "", TRANSFORMED to "*", AGGREGATED to "#")
    }
}
