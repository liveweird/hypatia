package ch.nokillswit

import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.connectors.mySqlColumnOrigins
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [mySqlColumnOrigins] on views as a real MySQL and a real MariaDB write them back. */
class MySqlViewColumnsTest {
    /** The servers are shared with the tests that import everything they hold and count its schemas. */
    @AfterTest
    fun `leave nothing behind`() {
        for (source in listOf(MySqlSource.MYSQL, MySqlSource.MARIADB)) source.execute("DROP DATABASE IF EXISTS lineage")
    }

    /** Each column's sources as `table.column`, with a `*` for a change and a `#` for a sum over rows. */
    private fun origins(definition: String): List<Set<String>> = mySqlColumnOrigins(definition).map { sources ->
        sources.map { (column, how) -> "${column.table.table}.${column.column}" + MARKS.getValue(how) }.toSet()
    }

    /** The view with this [query] as each engine keeps it. */
    private fun assertOrigins(query: String, vararg expected: Set<String>) {
        for (source in listOf(MySqlSource.MYSQL, MySqlSource.MARIADB)) {
            source.execute(
                "CREATE DATABASE IF NOT EXISTS lineage",
                "CREATE TABLE IF NOT EXISTS lineage.o (id INT, amount INT, `we ``ird` TEXT, parent INT)",
                "CREATE TABLE IF NOT EXISTS lineage.c (id INT, name VARCHAR(20), boss INT)",
            )
            val definition = source.definitionOf("lineage", query)
            assertEquals(expected.toList(), origins(definition), definition)
        }
    }

    @Test
    fun `a view's columns lead to the columns they show, through whatever stands between`() {
        assertOrigins("SELECT id, `we ``ird`, o.parent AS p FROM o", setOf("o.id"), setOf("o.we `ird"), setOf("o.parent"))
        assertOrigins(
            "SELECT o.id, c.name, 'a, b', 1, now(), upper(name), amount * 2 + parent FROM o JOIN c USING (id)",
            setOf("o.id"), setOf("c.name"), setOf(), setOf(), setOf(), setOf("c.name*"), setOf("o.amount*", "o.parent*"),
        )
        assertOrigins("SELECT a.id, b.id AS other FROM o a LEFT JOIN o b ON b.id = a.parent, c", setOf("o.id"), setOf("o.id"))
        assertOrigins(
            "SELECT s.b, s.a FROM (SELECT id AS a, amount * 2 AS b FROM o) s JOIN c ON c.id = s.a", setOf("o.amount*"), setOf("o.id"),
        )
        assertOrigins("SELECT DISTINCT CASE WHEN boss > 1 THEN name ELSE '' END AS n FROM c WHERE id > 1", setOf("c.boss*", "c.name*"))
    }

    @Test
    fun `what is counted, summed or ranked comes from many rows`() {
        assertOrigins(
            "SELECT parent, sum(amount) + 1 AS s, count(*) AS n, group_concat(`we ``ird` ORDER BY id SEPARATOR ', ') AS g " +
                "FROM o GROUP BY parent",
            setOf("o.parent"), setOf("o.amount#"), setOf(), setOf("o.we `ird#"),
        )
        assertOrigins(
            "SELECT lag(amount) OVER (PARTITION BY parent ORDER BY id) AS l, row_number() OVER (ORDER BY id) AS r FROM o",
            setOf("o.amount#"), setOf(),
        )
    }

    @Test
    fun `unions, common table expressions and subqueries are followed`() {
        assertOrigins("SELECT id, amount AS x FROM o UNION ALL SELECT id, name FROM c", setOf("o.id", "c.id"), setOf("o.amount", "c.name"))
        assertOrigins(
            "WITH x AS (SELECT id, sum(amount) AS s FROM o GROUP BY id), y (a, b) AS (SELECT s, id FROM x) " +
                "SELECT y.a, z.b FROM y JOIN y AS z",
            setOf("o.amount#"), setOf("o.id"),
        )
        assertOrigins(
            "WITH RECURSIVE r (id, p) AS (SELECT id, name FROM c UNION ALL " +
                "SELECT c.id, concat(r.p, c.name) FROM c JOIN r ON r.id = c.boss) SELECT id, p FROM r",
            setOf("c.id"), setOf("c.name*"),
        )
        assertOrigins(
            "SELECT (SELECT max(o.amount) FROM o WHERE o.id = c.id) AS m, EXISTS (SELECT 1 FROM o WHERE o.id = c.id) AS e, " +
                "id IN (SELECT parent FROM o) AS i, (SELECT c.name FROM o LIMIT 1) AS q FROM c",
            setOf("o.amount#"), setOf(), setOf("c.id*", "o.parent*"), setOf("c.name"),
        )
        assertOrigins("SELECT j.x FROM o JOIN json_table(o.`we ``ird`, '\$[*]' COLUMNS (x INT PATH '\$.a')) AS j", setOf("o.we `ird*"))
    }

    @Test
    fun `what an EXCEPT takes away is no source`() {
        assertOrigins("SELECT id FROM o EXCEPT SELECT boss FROM c UNION SELECT parent FROM o", setOf("o.id", "o.parent"))
        assertOrigins("SELECT id FROM o EXCEPT (SELECT boss FROM c INTERSECT SELECT parent FROM o)", setOf("o.id"))
        assertOrigins("SELECT id FROM o INTERSECT SELECT boss FROM c", setOf("o.id", "c.boss"))
    }

    @Test
    fun `a lateral table is a query like any other`() {
        val query = "select `l`.`m` AS `m`,`l`.`n` AS `n` from (`s`.`o` join lateral " +
            "(select max(`s`.`c`.`id`) AS `m`,`s`.`o`.`id` AS `n` from `s`.`c` where (`s`.`c`.`boss` = `s`.`o`.`parent`)) `l`)"
        assertEquals(listOf(setOf("c.id#"), setOf("o.id")), origins(query))
    }

    @Test
    fun `a view with more sources than anybody would look at has none`() {
        val columns = (1..1_000).joinToString(",") { "`s`.`o`.`c$it`" }
        val once = "with `x` as (select coalesce($columns) AS `t` from `s`.`o`) select "
        assertEquals(1_000, origins("$once`x`.`t` AS `t` from `x`").single().size)
        val sums = (1..4_000).joinToString(",") { "(`x`.`t` + `s`.`c`.`id`) AS `t$it`" }
        assertEquals(emptyList(), origins("$once$sums from (`x` join `s`.`c`)"))
    }

    @Test
    fun `common table expressions that read each other many times over stay cheap`() {
        val steps = (1..40).joinToString { "`t$it` as (select `a`.`i` AS `i` from (`t${it - 1}` `a` join `t${it - 1}` `b`))" }
        val query = "with `t0` as (select `s`.`o`.`id` AS `i` from `s`.`o`),$steps select `t40`.`i` AS `i` from `t40`"
        assertEquals(listOf(setOf("o.id")), origins(query))
    }

    @Test
    fun `a query in another form says nothing`() {
        val odd = listOf(
            "", "select", "select 1", "select `a`.`b` from `a`", "with", "with `x`", "with `x` as 1", "(", "())", "values (1)", "`a`",
        )
        for (definition in odd + ("(".repeat(5_000) + ")".repeat(5_000))) {
            assertEquals(emptyList(), origins(definition).filter { it.isNotEmpty() }, definition.take(40))
        }
    }

    private companion object {
        val MARKS = mapOf(COPY to "", TRANSFORMED to "*", AGGREGATED to "#")
    }
}
