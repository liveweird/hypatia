package ch.nokillswit

import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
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
