package ch.nokillswit

import ch.nokillswit.catalog.AssetFilter
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.DuplicateCandidateService
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.conditions
import ch.nokillswit.infra.db.SearchIndexes
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.sql.DriverManager
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * V21's indexes (`.claude/docs/persistence.md` "Search indexes (V21)"): what the name search and the duplicates page SAY must be
 * what the indexes HOLD, or the planner quietly goes back to reading every column. Each case asks the planner for the plan of the
 * statement the application builds. A catalog of 20,000 columns is inserted, analyzed and ROLLED BACK in the same transaction (a
 * fraction of a second, and nothing is left for the other tests); with fewer rows the planner scans, and a plan can only be
 * pinned where the choice is not close, so the cases below are the ones where an index is the only way to the few rows asked for.
 * A statement that spells the fold differently from the index, or whose conditions its partial predicate does not imply, shows a
 * scan whatever the data says.
 */
class SearchIndexTest {
    private val database get() = sharedDatabaseForTests()

    private companion object {
        /** The migrations refuse a database that already holds a table, so they go first, whichever test class does. */
        val migrated by lazy {
            testApplication {
                usePostgresTestcontainer()
                startApplication()
            }
        }

        const val DATABASE_ID = "(SELECT id FROM databases WHERE name = 'search-index-test')"

        /** What the transaction of [planOf] holds: one database, 2,000 tables of ten columns, a few of them named `customer_ref`. */
        val CATALOG = listOf(
            "INSERT INTO databases (name, engine, schemas, created_by, created_at) " +
                "SELECT 'search-index-test', 'POSTGRESQL', '[]', min(id), 0 FROM users",
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) SELECT 'DATABASE', id, name, 0, 0 FROM databases " +
                "WHERE id = $DATABASE_ID",
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', database_id, id, 'public', 0, 0 FROM assets WHERE kind = 'DATABASE' AND database_id = $DATABASE_ID",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, name, state_changed_at, created_at, table_type) " +
                "SELECT 'TABLE', s.database_id, s.id, s.id, 'table_' || g, 0, 0, 'BASE_TABLE' " +
                "FROM assets s, generate_series(1, 2000) g WHERE s.kind = 'SCHEMA' AND s.database_id = $DATABASE_ID",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, table_id, name, position, state_changed_at, " +
                "created_at, data_type) " +
                "SELECT 'COLUMN', t.database_id, t.id, t.schema_id, t.id, " +
                "CASE WHEN p = 10 THEN md5(t.id::text) WHEN p = 9 AND t.id % 100 = 0 THEN 'customer_ref' ELSE 'Field_' || p END, " +
                "p, 0, 0, 'text' FROM assets t, generate_series(1, 10) p " +
                "WHERE t.kind = 'TABLE' AND t.database_id = $DATABASE_ID",
            "ANALYZE assets",
        )
    }

    @BeforeTest
    fun migrate() {
        migrated
    }

    /** The plans of [statements] over [CATALOG], each with sequential scans off, so that what is left is what an index can do. */
    private fun plansOf(inGroupOrder: Boolean = false, statements: suspend (Long) -> List<SqlText>): List<String> = runBlocking {
        suspendTransaction(database) {
            CATALOG.forEach { exec(it) }
            exec("SET LOCAL enable_seqscan = off")
            // The groups are counted either from an index in group order or by hashing and sorting every column: asked for the first.
            if (inGroupOrder) listOf("enable_hashagg", "enable_sort", "enable_bitmapscan").forEach { exec("SET LOCAL $it = off") }
            val column = SqlText("SELECT min(id) AS id FROM assets WHERE name = 'Field_1'").rows { it.long("id") }.single()
            val plans = statements(column).map { statement ->
                SqlText("EXPLAIN ").add(statement).rows { it.get(0, String::class.java).orEmpty() }.joinToString("\n")
            }
            rollback()
            plans
        }.also {
            // relpages and reltuples are not transactional: what the rolled-back ANALYZE left is corrected for the next test.
            suspendTransaction(database) { exec("ANALYZE assets") }
        }
    }

    private fun planOf(statement: SqlText): String = plansOf { listOf(statement) }.single()

    private fun nameSearch(search: String): SqlText =
        SqlText("SELECT count(*) FROM assets a WHERE ")
            .add(AssetFilter(kind = AssetKind.COLUMN, search = search).conditions("a", Reach.EVERYTHING).joined(" AND "))

    @Test
    fun `the three trigram indexes and the duplicate index exist`() = runBlocking {
        val names = suspendTransaction(database) {
            SqlText("SELECT indexname AS name FROM pg_indexes WHERE tablename = 'assets' AND indexname LIKE 'idx\\_assets\\_%'")
                .rows { it.text("name") }.toSet()
        }
        val expected = setOf(
            "idx_assets_name_trgm",
            "idx_assets_description_trgm",
            "idx_assets_db_comment_trgm",
            "idx_assets_duplicate_group",
        )
        assertTrue(names.containsAll(expected), "missing: ${expected - names}")
    }

    @Test
    fun `fold_text is the lower of the unaccent that the index holds`() = runBlocking {
        val same = suspendTransaction(database) {
            SqlText(
                "SELECT CASE WHEN public.fold_text(E'\\u017b\\u00f3\\u0142w \\u00c0\\u00df') = " +
                    "LOWER(public.unaccent(E'\\u017b\\u00f3\\u0142w \\u00c0\\u00df')) THEN 'same' ELSE 'different' END AS x",
            ).rows { it.text("x") }.single()
        }
        assertEquals("same", same)
    }

    @Test
    fun `a name search reads all three texts through their trigram indexes`() {
        val plan = planOf(nameSearch("customer"))
        for (index in listOf("idx_assets_name_trgm", "idx_assets_description_trgm", "idx_assets_db_comment_trgm")) {
            assertTrue(index in plan, "$index is not in the plan:\n$plan")
        }
    }

    @Test
    fun `a word with diacritics and one with LIKE metacharacters use the same indexes`() {
        for (word in listOf("\u017c\u00f3\u0142w", "100%_done", "back\\slash")) {
            assertTrue("idx_assets_name_trgm" in planOf(nameSearch(word)), "no trigram index for a search of $word")
        }
    }

    @Test
    fun `a word without three letters is left to a scan, which is faster than reading the whole index`() {
        assertFalse("_trgm" in planOf(nameSearch("id")), "a two-letter search must not read a trigram index")
    }

    @Test
    fun `the duplicate groups are counted by an index-only scan, for every database and for one`() {
        val service = DuplicateCandidateService(database)
        val plans = plansOf(inGroupOrder = true) { listOf(null, 1u).map { service.groups(null, it, Reach.EVERYTHING) } }
        plans.forEach {
            assertTrue("Index Only Scan using idx_assets_duplicate_group" in it, "the groups are not read from the index alone:\n$it")
        }
    }

    @Test
    fun `the duplicate groups of a key's chosen databases are still counted by an index-only scan`() {
        val service = DuplicateCandidateService(database)
        val plans = plansOf(inGroupOrder = true) { column ->
            val own = SqlText("SELECT database_id AS id FROM assets WHERE id = ").bind(column).rows { it.long("id").toUInt() }.single()
            // A list of one, and one of two hundred: the database of the columns and others.
            listOf(listOf(own), (1u..199u).toList() + own).map { ids ->
                val reach = Reach.of(seesAll = false, changesAll = true, listed = ids.associateWith { false })
                service.groups(null, null, reach)
            }
        }
        plans.forEach {
            assertTrue("Index Only Scan using idx_assets_duplicate_group" in it, "the groups are not read from the index alone:\n$it")
        }
    }

    @Test
    fun `the columns of a group are found in the duplicate index, and a search of the groups in the trigram index`() {
        val service = DuplicateCandidateService(database)
        val (sameGroup, searched) = plansOf { column ->
            listOf(service.sameGroupAs(column.toUInt()), service.groups("customer", null, Reach.EVERYTHING))
        }
        assertTrue("idx_assets_duplicate_group" in sameGroup, "the group of a column does not use its index:\n$sameGroup")
        assertTrue("idx_assets_name_trgm" in searched, "a search of the groups does not use the trigram index:\n$searched")
    }

    private fun <T> inDatabase(block: suspend R2dbcTransaction.() -> T): T = runBlocking { suspendTransaction(database) { block() } }

    @Test
    fun `the pattern folds the needle first and escapes after, so no character can turn into a wildcard`() {
        val cases = mapOf(
            "Alice" to "%alice%",
            "100%" to "%100\\%%",
            "snake_case" to "%snake\\_case%",
            "back\\slash" to "%back\\\\slash%",
            "\\%" to "%\\\\\\%%",
            "\u017b\u00d3\u0141W" to "%zolw%",
            // unaccent folds these three to a percent sign, an underscore and a backslash: escaped AFTER the fold they are literals.
            "\uff05" to "%\\%%",
            "\uff3f" to "%\\_%",
            "\uff3c" to "%\\\\%",
        )
        val folded = inDatabase {
            cases.keys.associateWith {
                SqlText("SELECT public.fold_contains_pattern(").bind(it).sql(") AS p").rows { r -> r.text("p") }.single()
            }
        }
        assertEquals(cases, folded)
    }

    @Test
    fun `a fullwidth percent sign in a search is a percent sign, not a wildcard`() {
        fun matches(text: String, needle: String, indexed: Boolean) = inDatabase {
            val match = if (indexed) SqlText().containsAssetText("v.x", needle) else SqlText().containsNormalized("v.x", needle)
            SqlText("SELECT count(*) FROM (SELECT ").bind(text).sql(" AS x) v WHERE ").add(match).long() == 1L
        }
        for (indexed in listOf(false, true)) {
            // Both with a needle that is only the odd character and with a trigram run around it (the indexed spelling needs one).
            assertTrue(matches("50% off", "\uff05", indexed))
            assertFalse(matches("fifty off", "\uff05", indexed))
            assertTrue(matches("snake_case", "snake\uff3fcase", indexed))
            assertFalse(matches("snakeXcase", "snake\uff3fcase", indexed))
            // A capital sigma at the end of a word: PostgreSQL's lower() makes it a sigma, so the needle must too.
            assertTrue(matches("\u039f\u0394\u039f\u03a3", "\u039f\u0394\u039f\u03a3", indexed))
            assertTrue(matches("a 50% discount", "50\uff05 disc", indexed))
            assertFalse(matches("a 50 discount", "50\uff05 disc", indexed))
            assertTrue(matches("sale\\code", "sale\uff3ccode", indexed))
            assertFalse(matches("salecode", "sale\uff3ccode", indexed))
        }
    }

    @Test
    fun `a column with a name of five hundred Chinese characters can be stored and listed`() {
        val ids = inDatabase {
            CATALOG.dropLast(1).forEach { exec(it) }
            // A random string does not compress: this is the entry that would not fit in a btree page.
            exec(
                "UPDATE assets SET name = (SELECT string_agg(chr(19968 + (random() * 20000)::int), '') FROM generate_series(1, 500)), " +
                    "data_type = (SELECT string_agg(chr(19968 + (random() * 20000)::int), '') FROM generate_series(1, 500)) " +
                    "WHERE id = (SELECT min(id) FROM assets WHERE name = 'Field_1')",
            )
            val groups = DuplicateCandidateService(database).groups(null, null, Reach.EVERYTHING).rows { it.text("folded") }
            val longest = SqlText("SELECT max(octet_length(name)) AS n FROM assets WHERE kind = 'COLUMN'").rows { it.long("n") }.single()
            rollback()
            groups.size to longest
        }
        assertTrue(ids.second > 1000, "the long name was not stored")
        assertTrue(ids.first > 0, "the groups were not read")
    }

    @Test
    fun `the boot sees whether the trigram indexes exist`() {
        migrated
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { connection ->
            assertTrue(SearchIndexes.trigramIndexesExist(connection))
            connection.autoCommit = false
            connection.createStatement().use { it.execute("DROP INDEX idx_assets_description_trgm") }
            assertFalse(SearchIndexes.trigramIndexesExist(connection), "one index missing is none")
            connection.rollback()
            assertTrue(SearchIndexes.trigramIndexesExist(connection))
        }
    }

    @Test
    fun `without the trigram indexes a search is a scan and finds the same, with an uppercase needle of any script`() {
        val needles = listOf("\u0417\u0410\u041a\u0410\u0417", "\u03a3\u039f\u03a6", "ZOLW")
        val texts = listOf("\u0437\u0430\u043a\u0430\u0437\u044b", "\u03c3\u03bf\u03c6\u03b9\u03b1", "\u017b\u00f3\u0142w")
        fun found(text: String, needle: String) = inDatabase {
            SqlText("SELECT count(*) FROM (SELECT ").bind(text).sql(" AS x) v WHERE ")
                .add(SqlText().containsAssetText("v.x", needle)).long() == 1L
        }
        try {
            for (indexes in listOf(true, false)) {
                SearchIndexes.trigram = indexes
                needles.zip(texts).forEach { (needle, text) -> assertTrue(found(text, needle), "$needle in $text, indexes $indexes") }
                assertEquals(!indexes, "_trgm" !in planOf(nameSearch("customer")), "a search uses the indexes only where they exist")
            }
        } finally {
            SearchIndexes.trigram = true
        }
    }
}
