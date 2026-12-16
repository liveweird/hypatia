package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.boolOrNull
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.intOrNull
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** The raw statement builder: what it writes, and what the database makes of what it binds. */
class SqlTextTest {
    private fun sqlTest(block: suspend () -> Unit) = testApplication {
        usePostgresTestcontainer()
        suspendTransaction(sharedDatabaseForTests()) { block() }
    }

    private suspend fun matching(text: String, search: String): Boolean =
        SqlText("SELECT count(*) FROM (SELECT ").bind(text).sql(" AS x) v WHERE ").containsNormalized("v.x", search).long() == 1L

    @Test
    fun `a statement is its text with a placeholder for every value, and joining parenthesizes the parts`() {
        val statement = SqlText("SELECT * FROM t WHERE a = ").bind("x'; DROP TABLE t; --")
            .sql(" AND b = ").bind(5L).sql(" AND c = ").bind(true)

        assertEquals("SELECT * FROM t WHERE a = ? AND b = ? AND c = ?", statement.toString())
        assertEquals("SELECT * FROM t WHERE a = ?", SqlText("SELECT * FROM t WHERE a = ").bind(7u).toString())
        assertEquals("TRUE", emptyList<SqlText>().joined(" AND ").toString())
        assertEquals("(a = 1) OR (b = ?)", listOf(SqlText("a = 1"), SqlText("b = ").bind("v")).joined(" OR ").toString())
        assertEquals("CAST(? AS numeric)", SqlText().bindNumber("12.5").toString())
        assertEquals("ANY(CAST(? AS bigint[]))", SqlText().bindAnyId(listOf(1u, 2u)).toString())
        assertEquals("ANY(ARRAY(SELECT jsonb_array_elements_text(CAST(? AS jsonb))))", SqlText().bindAnyText(listOf("a")).toString())
    }

    @Test
    fun `adding a statement keeps the order of its values`() = sqlTest {
        val first = SqlText("SELECT ").bind("a").sql(" AS one, ")
        val second = SqlText().bind("b").sql(" AS two, ").bind(3L).sql(" AS three")

        val row = first.add(second).rows { Triple(it.text("one"), it.text("two"), it.long("three")) }.single()

        assertEquals(Triple("a", "b", 3L), row)
    }

    @Test
    fun `a value is only ever a value, whatever it looks like`() = sqlTest {
        val hostile = "x'); DROP TABLE databases; --"

        val echoed = SqlText("SELECT ").bind(hostile).sql(" AS v").rows { it.text("v") }.single()

        assertEquals(hostile, echoed)
        assertEquals(1L, SqlText("SELECT count(*) FROM information_schema.tables WHERE table_name = 'databases'").long())
    }

    @Test
    fun `lists of ids and of texts become one parameter each`() = sqlTest {
        val ids = SqlText("SELECT count(*) FROM generate_series(1, 10) n WHERE n = ").bindAnyId(listOf(2u, 4u, 99u)).long()
        val none = SqlText("SELECT count(*) FROM generate_series(1, 10) n WHERE n = ").bindAnyId(emptyList()).long()
        val texts = SqlText("SELECT count(*) FROM (VALUES ('a'), ('b'), ('c,d'), ('')) v(x) WHERE v.x = ")
            .bindAnyText(listOf("a", "c,d", "")).long()
        val quoted = SqlText("SELECT count(*) FROM (VALUES ('say \"hi\"'), ('b')) v(x) WHERE v.x = ")
            .bindAnyText(listOf("say \"hi\"")).long()
        val noTexts = SqlText("SELECT count(*) FROM (VALUES ('a')) v(x) WHERE v.x = ").bindAnyText(emptyList()).long()

        assertEquals(2L, ids)
        assertEquals(0L, none)
        assertEquals(3L, texts)
        assertEquals(1L, quoted)
        assertEquals(0L, noTexts)
    }

    @Test
    fun `a number literal compares exactly with integers and decimals`() = sqlTest {
        val matches = SqlText("SELECT count(*) FROM (VALUES (8), (16), (2)) v(x) WHERE v.x < ").bindNumber("9").long()
        val decimal = SqlText("SELECT count(*) FROM (VALUES (2.50), (3)) v(x) WHERE v.x = ").bindNumber("2.5").long()

        assertEquals(2L, matches)
        assertEquals(1L, decimal)
    }

    @Test
    fun `text matching ignores case and accents and treats wildcards as plain characters`() = sqlTest {
        assertEquals(true, matching("Crème Brûlée", "creme brulee"))
        assertEquals(true, matching("CUSTOMER_ID", "customer_id"))
        assertEquals(true, matching("order_total", "er_to"))
        assertEquals(false, matching("ordertotal", "er_to"), "an underscore is no wildcard")
        assertEquals(false, matching("100 apples", "1%s"), "a percent sign is no wildcard")
        assertEquals(true, matching("100% sure", "100%"))
        assertEquals(true, matching("a\\b", "a\\b"), "nor is a backslash an escape")
        assertEquals(false, matching("abc", "abd"))
        assertEquals(true, matching("anything", ""), "the empty word is in every text")
    }

    @Test
    fun `row readers give a value or null, and refuse a NULL they were told cannot be`() = sqlTest {
        val row = SqlText(
            "SELECT 5::bigint AS n, NULL::bigint AS nn, 'x' AS t, NULL::text AS nt, TRUE AS b, NULL::boolean AS nb, 7::bigint AS i",
        ).rows {
            listOf(
                it.long("n"), it.longOrNull("n"), it.longOrNull("nn"), it.int("n"), it.intOrNull("n"), it.intOrNull("nn"),
                it.id("i"), it.idOrNull("i"), it.idOrNull("nn"), it.text("t"), it.textOrNull("t"), it.textOrNull("nt"),
                it.bool("b"), it.boolOrNull("b"), it.boolOrNull("nb"), it.long(0),
            )
        }.single()

        assertEquals(listOf(5L, 5L, null, 5, 5, null, 7u, 7u, null, "x", "x", null, true, true, null, 5L), row)
        assertEquals(
            "nn is NULL",
            assertFailsWith<IllegalStateException> { SqlText("SELECT NULL::bigint AS nn").rows { it.long("nn") } }.message,
        )
        assertEquals(
            "nt is NULL",
            assertFailsWith<IllegalStateException> { SqlText("SELECT NULL::text AS nt").rows { it.text("nt") } }.message,
        )
        assertEquals(
            "nb is NULL",
            assertFailsWith<IllegalStateException> { SqlText("SELECT NULL::boolean AS nb").rows { it.bool("nb") } }.message,
        )
    }

    @Test
    fun `execute changes data in the transaction it runs in`() = sqlTest {
        SqlText("CREATE TEMPORARY TABLE sqltext_probe (v text) ON COMMIT DROP").execute()
        SqlText("INSERT INTO sqltext_probe VALUES (").bind("one").sql("), (").bind("two").sql(")").execute()
        SqlText("DELETE FROM sqltext_probe WHERE v = ").bind("one").execute()

        assertEquals(listOf("two"), SqlText("SELECT v FROM sqltext_probe").rows { it.text("v") })
    }
}
