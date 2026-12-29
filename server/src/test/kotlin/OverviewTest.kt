package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.ClassificationCategory
import ch.nokillswit.catalog.ClassificationRequest
import ch.nokillswit.catalog.ClassificationUsage
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The totals of the catalog. They count everything in the database, which the whole suite shares, so a test reads them before and after
 * it builds its own catalog and states what changed; the numbers of one classification are its own, since the test made it.
 */
class OverviewTest {

    private suspend fun HttpClient.overview(): OverviewResponse = get("/api/v1/overview").body()

    private suspend fun HttpClient.classification(key: String): UInt {
        val response = postJson("/api/v1/classifications", ClassificationRequest(key, key, ClassificationCategory.OTHER, null, "gray"))
        assertEquals(HttpStatusCode.Created, response.status)
        return classificationIds().getValue(key)
    }

    private fun OverviewResponse.usage(key: String): ClassificationUsage = classifications.single { it.classification.key == key }

    private fun ClassificationUsage.tablesAndColumns() = tables to columns

    private class Keys(
        val schema: String,
        val table: String,
        val onTableToo: String,
        val column: String,
        val database: String,
        val unused: String,
    )

    private suspend fun ApplicationTestBuilder.admin() = seededClient("overview", UserRole.ADMIN)

    @Test
    fun `the figures follow what is entered, classifications by what they reach`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val tag = UUID.randomUUID().toString().take(8)
        val keys = Keys("ov-schema-$tag", "ov-table-$tag", "ov-both-$tag", "ov-column-$tag", "ov-database-$tag", "ov-unused-$tag")
        val before = client.overview()

        val database = client.addDatabase(uniqueDatabaseName("ov"))
        val tableOne = tbl(
            "t1",
            col("c1", "integer", comment = "the key"),
            col("c2", "integer"),
            comment = "Table one",
            references = listOf(fk("fk_t1_t2", "c2", "t2", "c1")),
        )
        val tableTwo = tbl("t2", col("c1", "integer"))
        client.importSchemas(database.id, schema("s1", tableOne, tableTwo), schema("s2", tbl("t3", col("c1", "integer"))))
        val ids = client.assetsBelow(database.id).mapValues { it.value.id }
        for (key in listOf(keys.schema, keys.table, keys.onTableToo, keys.column, keys.database, keys.unused)) client.classification(key)

        client.annotate(database.assetId, listOf(keys.database))
        client.annotate(ids.getValue("s1"), listOf(keys.schema, keys.onTableToo))
        client.annotate(ids.getValue("s1.t1"), listOf(keys.onTableToo))
        client.annotate(ids.getValue("s1.t1.c1"), listOf(keys.column), "Primary", DataOrigin.MANUAL_INPUT)
        client.annotate(ids.getValue("s1.t2"), description = "Gone soon")
        client.annotate(ids.getValue("s2.t3"), listOf(keys.table))
        client.link(LinkKind.DERIVED_FROM, ids.getValue("s2.t3.c1"), ids.getValue("s1.t1.c1"))
        client.link(LinkKind.DUPLICATES, ids.getValue("s1.t1.c1"), ids.getValue("s2.t3.c1"))

        val full = client.overview()
        assertEquals(before.databases + 1, full.databases)
        assertEquals(AssetCounts(before.counts.schemas + 2, before.counts.tables + 3, before.counts.columns + 4), full.counts)
        assertEquals(before.describedTables + 2, full.describedTables, "a comment in the database counts, so does a description")
        assertEquals(
            before.describedColumns + 1,
            full.describedColumns,
            "a comment and a description on one column are one described column",
        )
        assertEquals(before.classifiedColumns + 4, full.classifiedColumns, "the database classification reaches every column")
        assertEquals(before.columnsWithOrigin + 1, full.columnsWithOrigin)
        assertEquals(before.references + 1, full.references)
        assertEquals(before.lineage + 1, full.lineage)
        assertEquals(before.duplicates + 1, full.duplicates)
        assertEquals(before.removed, full.removed)

        assertEquals(2 to 3, full.usage(keys.schema).tablesAndColumns(), "a schema reaches the tables in it and their columns")
        assertEquals(1 to 1, full.usage(keys.table).tablesAndColumns(), "a table reaches its columns")
        assertEquals(1 to 1, full.usage(keys.column).tablesAndColumns(), "a table carries what its columns carry")
        assertEquals(3 to 4, full.usage(keys.database).tablesAndColumns(), "a database reaches all of it")
        assertEquals(2 to 3, full.usage(keys.onTableToo).tablesAndColumns(), "what is reached twice is counted once")
        assertEquals(0 to 0, full.usage(keys.unused).tablesAndColumns(), "a classification nobody uses is listed with nothing")

        client.importSchemas(
            database.id,
            schema("s1", tableOne.copy(references = emptyList())),
            schema("s2", tbl("t3", col("c1", "integer"))),
        )

        val after = client.overview()
        assertEquals(before.databases + 1, after.databases)
        assertEquals(AssetCounts(before.counts.schemas + 2, before.counts.tables + 2, before.counts.columns + 3), after.counts)
        assertEquals(before.describedTables + 1, after.describedTables, "the table that is gone is not described any more")
        assertEquals(before.classifiedColumns + 3, after.classifiedColumns)
        assertEquals(before.references, after.references, "its links are gone with it")
        assertEquals(before.lineage + 1, after.lineage)
        assertEquals(before.duplicates + 1, after.duplicates)
        assertEquals(before.removed + 1, after.removed, "it is gone from its database, and still has its description")

        assertEquals(1 to 2, after.usage(keys.schema).tablesAndColumns())
        assertEquals(1 to 1, after.usage(keys.table).tablesAndColumns())
        assertEquals(1 to 1, after.usage(keys.column).tablesAndColumns())
        assertEquals(2 to 3, after.usage(keys.database).tablesAndColumns())
        assertEquals(1 to 2, after.usage(keys.onTableToo).tablesAndColumns())
    }

    @Test
    fun `a table that Toadie gives an owner counts among the owned tables`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val space = entity("space", payments)
            toadieSays(payments, space)
            admin.tiedOwner(payments)
            val db = admin.shopDatabase()
            val before = admin.overview().ownedTables

            admin.say(admin.assetAt(db.id, "${db.name}.public").id, space)

            assertEquals(before + 3, admin.overview().ownedTables)
            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(before, admin.overview().ownedTables)
        }
    }

    @Test
    fun `a classification that is deleted is not listed, and a new one is`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val key = "ov-gone-${UUID.randomUUID().toString().take(8)}"
        val id = client.classification(key)
        assertEquals(0 to 0, client.overview().usage(key).tablesAndColumns())
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/classifications/$id").status)
        assertTrue(client.overview().classifications.none { it.classification.key == key })
        assertTrue(client.overview().classifications.isNotEmpty(), "the classifications the catalog starts with")
    }

    @Test
    fun `the latest imports come first, newest to oldest, at most five`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val name = uniqueDatabaseName("ovs")
        val database = client.addDatabase(name)
        repeat(6) { client.importSchemas(database.id, schema("s", tbl("t$it", col("c", "integer")))) }

        val recent = client.overview().recentSyncs
        assertEquals(5, recent.size)
        assertTrue(recent.all { it.databaseName == name }, "the six imports of this database are the latest there are")
        assertEquals(recent.map { it.run.id }.sortedDescending(), recent.map { it.run.id })
        assertTrue(recent.all { it.run.source == SyncSource.DOCUMENT && !it.run.preview })
        assertEquals(1, recent.first().run.summary.added.tables)
        assertEquals(1, recent.first().run.summary.removed.tables)
        assertNotNull(recent.first().run.finishedAt)
    }

    @Test
    fun `the overview needs a session`() = testApplication {
        usePostgresTestcontainer()
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/overview").status)
    }
}
