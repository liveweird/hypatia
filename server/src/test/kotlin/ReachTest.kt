package ch.nokillswit

import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.AssetFilter
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.BY_PATH
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DuplicateCandidateService
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.conditions
import ch.nokillswit.catalog.assetAtStatement
import ch.nokillswit.catalog.databaseNamed
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.linkCountsStatement
import ch.nokillswit.catalog.linkEndsSound
import ch.nokillswit.catalog.linksOutside
import ch.nokillswit.catalog.listedClassifications
import ch.nokillswit.catalog.listedDatabases
import ch.nokillswit.catalog.listedLinks
import ch.nokillswit.catalog.listedOwners
import ch.nokillswit.catalog.soundDatabase
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.conditions
import ch.nokillswit.suggestions.soundSuggestion
import ch.nokillswit.suggestions.waitingNamed
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** `catalog/Reach.kt`: what an integration key sees and changes, asked in Kotlin and in SQL. */
class ReachTest {

    @Test
    fun `everything sees and changes any database and adds nothing to a statement`() {
        // A list left beside two modes that say "all" counts for nothing.
        for (reach in listOf(Reach.EVERYTHING, Reach.of(seesAll = true, changesAll = true, listed = mapOf(1u to false)))) {
            assertSame(Reach.EVERYTHING, reach)
            assertTrue(reach.sees(7u))
            assertTrue(reach.changes(7u))
            assertNull(reach.seen("d.id"))
            assertNull(reach.seenAsset("l.from_id"))
        }
    }

    @Test
    fun `a chosen list bounds what is seen, and what is changed is part of it`() {
        val listed = mapOf(1u to true, 2u to false)
        val chosen = Reach.of(seesAll = false, changesAll = false, listed = listed)
        assertEquals(listOf(1u, 2u), (1u..3u).filter(chosen::sees))
        assertEquals(listOf(1u), (1u..3u).filter(chosen::changes))
        val everythingSeen = Reach.of(seesAll = false, changesAll = true, listed = listed)
        assertEquals(listOf(1u, 2u), (1u..3u).filter(everythingSeen::sees))
        assertEquals(listOf(1u, 2u), (1u..3u).filter(everythingSeen::changes))
        val seesAllChangesOne = Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true))
        assertEquals(listOf(1u, 2u, 3u), (1u..3u).filter(seesAllChangesOne::sees))
        assertEquals(listOf(1u), (1u..3u).filter(seesAllChangesOne::changes))
        assertNull(seesAllChangesOne.seen("d.id"), "a key that only changes less reads as one without a reach")
        assertNull(seesAllChangesOne.seenAsset("l.from_id"))
    }

    @Test
    fun `an empty chosen list is none, never all`() {
        for (changesAll in listOf(true, false)) {
            val none = Reach.of(seesAll = false, changesAll = changesAll, listed = emptyMap())
            assertFalse(none.sees(1u))
            assertFalse(none.changes(1u))
        }
        val changesNone = Reach.of(seesAll = true, changesAll = false, listed = emptyMap())
        assertTrue(changesNone.sees(1u))
        assertFalse(changesNone.changes(1u))
    }

    @Test
    fun `a database the key has just made is seen and changed, whatever its modes, and no other with it`() {
        for (seesAll in listOf(true, false)) {
            for (changesAll in listOf(true, false)) {
                val before = Reach.of(seesAll, changesAll, listed = mapOf(1u to false))
                val after = before.joined(9u)
                assertTrue(after.sees(9u) && after.changes(9u), "sees all $seesAll, changes all $changesAll")
                for (other in listOf(1u, 2u)) {
                    assertEquals(before.sees(other) to before.changes(other), after.sees(other) to after.changes(other))
                }
            }
        }
        assertSame(Reach.EVERYTHING, Reach.EVERYTHING.joined(9u))
    }

    @Test
    fun `a link needs both ends seen and its start changeable, and a duplicate either end`() {
        fun end(databaseId: UInt) = AssetRef(databaseId, AssetKind.COLUMN, "c", "d.s.t.c", AssetState.ACTIVE, databaseId, null, null)
        // 1 is changeable, 2 only seen, 3 hidden.
        val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(1u to true, 2u to false))
        for (kind in LinkKind.entries) {
            val either = kind == LinkKind.DUPLICATES
            assertTrue(reach.changesLink(kind, end(1u), end(1u)), "$kind")
            assertTrue(reach.changesLink(kind, end(1u), end(2u)), "$kind: the other end only has to be seen")
            assertEquals(either, reach.changesLink(kind, end(2u), end(1u)), "$kind")
            assertFalse(reach.changesLink(kind, end(2u), end(2u)), "$kind")
            assertFalse(reach.changesLink(kind, end(1u), end(3u)), "$kind: a hidden end")
            assertFalse(reach.changesLink(kind, end(3u), end(1u)), "$kind: a hidden start")
            assertTrue(Reach.EVERYTHING.changesLink(kind, end(3u), end(2u)), "$kind")
        }
    }

    @Test
    fun `without a chosen list to see, the statements are word for word those without a reach`() {
        val sound = inSoundDatabase("a")
        val ends = linkEndsSound("l")
        fun end(column: String) = "SELECT l.$column FROM asset_links l WHERE l.active AND $ends AND l.kind = ?"
        val head = "($sound) AND (a.kind = ?) AND (a.state = ?) AND (a.database_id = ?) AND "
        for (reach in listOf(Reach.EVERYTHING, Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true)))) {
            fun filtered(kind: AssetKind) =
                AssetFilter(kind, databaseId = 1u, linked = LinkKind.DERIVED_FROM).conditions("a", reach).joined(" AND ").toString()
            assertEquals("$head(a.id IN (${end("source_id")}) OR a.id IN (${end("target_id")}))", filtered(AssetKind.COLUMN))
            assertEquals(
                "$head(a.id IN (${end("source_table_id")}) OR a.id IN (${end("target_table_id")}))",
                filtered(AssetKind.TABLE),
            )
            assertEquals(
                "$head(EXISTS (SELECT 1 FROM assets t WHERE a.id = t.schema_id AND " +
                    "(t.id IN (${end("source_table_id")}) OR t.id IN (${end("target_table_id")}))))",
                filtered(AssetKind.SCHEMA),
            )

            assertEquals(
                "(NOT d.marked_as_deleted AND ${soundDatabase("d")}) AND " +
                    "(LOWER(public.unaccent(d.name)) LIKE public.fold_contains_pattern(?) ESCAPE '\\') AND (d.engine = ?)",
                listedDatabases("shop", DatabaseEngine.POSTGRESQL, reach).toString(),
            )
            assertEquals(
                "SELECT d.id FROM databases d WHERE NOT d.marked_as_deleted AND ${soundDatabase("d")} AND LOWER(d.name) = LOWER(?)",
                databaseNamed("shop", reach).toString(),
            )
            assertEquals(
                "SELECT a.id, (d.name = ? AND COALESCE(s.name, a.name) = ? AND a.name = ?) AS exact FROM $ASSET_WITH_PARENTS " +
                    "WHERE a.state = 'ACTIVE' AND NOT d.marked_as_deleted AND a.kind = ? AND LOWER(d.name) = LOWER(?) " +
                    "AND LOWER(a.name) = LOWER(?) ORDER BY exact DESC, a.id LIMIT 1",
                assetAtStatement("a.id", listOf("shop", "sales"), reach).toString(),
            )
            assertEquals(
                "SELECT l.*, u.name AS created_by_name FROM asset_links l LEFT JOIN users u ON u.id = l.created_by " +
                    "WHERE (l.source_id = ? OR l.target_id = ?) AND $ends " +
                    "ORDER BY l.kind, l.constraint_name, l.position, l.id LIMIT 1001",
                listedLinks(1u, AssetKind.COLUMN, reach).toString(),
            )
            assertEquals(
                "SELECT kind, count(*) FILTER (WHERE source_table_id = ?) AS outgoing, " +
                    "count(*) FILTER (WHERE target_table_id = ?) AS incoming, count(*) AS links FROM asset_links " +
                    "WHERE (source_table_id = ? OR target_table_id = ?) AND ${linkEndsSound("asset_links")} GROUP BY kind",
                linkCountsStatement(1u, AssetKind.TABLE, reach).toString(),
            )
            assertNull(linksOutside(1u, AssetKind.TABLE, reach), "there is nothing outside to count")
        }
    }

    @Test
    fun `without a chosen list to see, the registries and the duplicates are read with the statements of before`() {
        val sound = inSoundDatabase("a")
        val folded = "REPLACE(LOWER(a.name), '_', '')"
        val candidate = "a.kind = 'COLUMN' AND a.state = 'ACTIVE' AND $sound AND NOT a.in_primary_key AND NOT a.in_foreign_key " +
            "AND octet_length(a.name) <= 600 AND COALESCE(octet_length(a.data_type), 0) <= 600"
        val linked = """
    WITH pairs AS (
        SELECT s.id AS one, t.id AS other FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id
         WHERE l.active AND ${linkEndsSound("l")} AND s.data_type = t.data_type AND REPLACE(LOWER(s.name), '_', '') = """ +
            """REPLACE(LOWER(t.name), '_', ''))
    SELECT one FROM pairs UNION ALL SELECT other FROM pairs"""
        val duplicates = DuplicateCandidateService(sharedDatabaseForTests())
        for (reach in listOf(Reach.EVERYTHING, Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true)))) {
            assertEquals(
                "SELECT c.*, (SELECT count(*) FROM asset_classifications ac JOIN assets a ON a.id = ac.asset_id " +
                    "WHERE a.state <> 'DELETED' AND $sound AND ac.classification_id = c.id) AS asset_count " +
                    "FROM classifications c WHERE NOT c.marked_as_deleted ORDER BY c.position, LOWER(c.name)",
                listedClassifications(reach).toString(),
            )
            assertEquals(
                "SELECT o.*, COALESCE(o.toadie_team_id, o.toadie_team_last_id) AS team_id, " +
                    "COALESCE(e.identifier, o.toadie_team_last_identifier, '') AS team_identifier, " +
                    "COALESCE(e.title, o.toadie_team_last_title, '') AS team_title, " +
                    "e.id IS NOT NULL AND e.gone_since IS NULL AS team_current, e.gone_since AS team_gone_since, " +
                    "(SELECT count(*) FROM assets a WHERE a.state <> 'DELETED' AND $sound AND a.owner_id = o.id) AS asset_count " +
                    "FROM owners o LEFT JOIN toadie_entities e ON e.id = o.toadie_team_id " +
                    "WHERE NOT o.marked_as_deleted ORDER BY LOWER(o.name), o.id",
                listedOwners(reach).toString(),
            )
            assertEquals(
                "SELECT $folded AS folded, a.data_type, count(*) AS members FROM assets a WHERE $candidate " +
                    "GROUP BY folded, a.data_type HAVING count(DISTINCT a.table_id) > 1 " +
                    "AND count(*) FILTER (WHERE a.id NOT IN ($linked)) > 0",
                duplicates.groups(null, null, reach).toString(),
            )
            assertEquals(
                """SELECT x.place, x.id, x.linked FROM (
                 SELECT m.place, m.id, m.linked, row_number() OVER (PARTITION BY m.place ORDER BY m.linked, $BY_PATH) AS nth
                   FROM (SELECT g.place, a.id, a.id IN ($linked) AS linked
                           FROM jsonb_to_recordset(CAST(? AS jsonb)) AS g(place bigint, folded text, data_type text)
                           JOIN assets a ON $folded = g.folded AND a.data_type = g.data_type AND $candidate) m, $ASSET_WITH_PARENTS""" +
                    """ WHERE a.id = m.id) x
               WHERE x.nth <= 20 ORDER BY x.place, x.nth""",
                duplicates.membersStatement("[]", null, null, reach).toString(),
            )
        }
    }

    @Test
    fun `without a chosen list to see, the statements over suggestions are word for word those without a reach`() {
        val base = "(a.state <> 'DELETED') AND (${inSoundDatabase("a")} AND ${soundSuggestion("sg")})"
        for (reach in listOf(Reach.EVERYTHING, Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true)))) {
            fun filtered(filter: SuggestionFilter) = filter.conditions(reach).joined(" AND ").toString()
            assertEquals("$base AND (sg.status = ?)", filtered(SuggestionFilter()))
            assertEquals(
                "$base AND (sg.status = ?) AND ((sg.asset_id = ? OR sg.target_id = ?)) AND (sg.client_id = ?)",
                filtered(SuggestionFilter(assetId = 1u, clientId = 2u)),
            )
            assertEquals(
                "SELECT id, asset_id, target_id FROM suggestions WHERE status = 'PENDING' AND client_id = ? AND id = ANY(?)",
                waitingNamed(1u, listOf(2u), reach).toString(),
            )
        }
    }

    @Test
    fun `in PostgreSQL a list matches its databases only, and an empty list matches nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = admin.addDatabase()
        val second = admin.addDatabase()
        val none = Reach.of(seesAll = false, changesAll = true, listed = emptyMap())
        val one = Reach.of(seesAll = false, changesAll = true, listed = mapOf(first.id to false))

        suspendTransaction(sharedDatabaseForTests()) {
            suspend fun databases(condition: SqlText): List<Long> =
                SqlText("SELECT d.id FROM databases d WHERE d.id IN (").bind(first.id).sql(", ").bind(second.id).sql(") AND ")
                    .add(condition).sql(" ORDER BY d.id").rows { it.long(0) }

            // The assets of the two databases stand for the ends of links: each is asked about by its id.
            suspend fun databasesOfAssets(condition: SqlText): List<Long> =
                SqlText("SELECT DISTINCT a.database_id FROM assets a WHERE a.database_id IN (").bind(first.id).sql(", ")
                    .bind(second.id).sql(") AND ").add(condition).sql(" ORDER BY a.database_id")
                    .rows { it.long(0) }

            assertEquals(listOf(first.id.toLong()), databases(checkNotNull(one.seen("d.id"))))
            assertEquals(listOf(first.id.toLong()), databasesOfAssets(checkNotNull(one.seenAsset("a.id"))))
            assertEquals(emptyList(), databases(checkNotNull(none.seen("d.id"))))
            assertEquals(emptyList(), databasesOfAssets(checkNotNull(none.seenAsset("a.id"))))
            assertEquals(0, SqlText("SELECT count(*) FROM databases d WHERE ").add(checkNotNull(none.seen("d.id"))).long())
        }
    }
}
