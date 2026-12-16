package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.ClassificationCategory
import ch.nokillswit.catalog.ClassificationRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkUpdateRequest
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the catalog's mutations tell the audit trail, and what they keep out of it. */
class CatalogAuditTest {
    @Test
    fun `every change to databases, classifications, metadata and links is audited with who made it`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        withAuditCapture { capture ->
            suspend fun event(name: String, key: String, value: Long) =
                assertNotNull(capture.awaitEvent { it.message == name && it.hasKeyValue(key, value) }, "$name $key=$value")

            val db = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "orders", "reader", "audit-pw"))
            event("database.created", "databaseId", db.id.toLong()).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong())) }
            admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL))
            event("database.updated", "databaseId", db.id.toLong())
            admin.importSchemas(db.id, shopSchema())

            val classification = admin.addClassification()
            event("classification.created", "classificationId", classification.id.toLong()).also {
                assertTrue(it.hasKeyValue("key", classification.key))
            }
            admin.putJson(
                "/api/v1/classifications/${classification.id}",
                ClassificationRequest(classification.key, classification.name, ClassificationCategory.OTHER, null, "red"),
            )
            event("classification.updated", "classificationId", classification.id.toLong())

            val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val other = admin.assetAt(db.id, "${db.name}.public.customers.name")
            admin.putJson("/api/v1/assets/${column.id}/metadata", AssetMetadataRequest("Described", null, null, emptyList(), 0))
            event("asset.metadata_updated", "assetId", column.id.toLong()).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong())) }
            admin.postJson("/api/v1/assets/metadata", AssetBulkMetadataRequest(listOf(column.id, other.id), listOf(classification.id)))
            event("asset.metadata_bulk_updated", "byUserId", adminId.toLong()).also {
                assertTrue(it.hasKeyValue("assets", 2))
                assertTrue(it.hasKeyValue("changed", 2))
            }

            val link = admin.addLink(LinkKind.DUPLICATES, column.id, other.id)
            event("link.created", "linkId", link.id.toLong())
            admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(note = "now with a note"))
            event("link.updated", "linkId", link.id.toLong())
            admin.delete("/api/v1/links/${link.id}")
            event("link.deleted", "linkId", link.id.toLong())

            admin.assetsByPath(db.id)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${db.id}").status)
            event("database.deleted", "databaseId", db.id.toLong())
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${classification.id}").status)
            event("classification.deleted", "classificationId", classification.id.toLong())
        }
    }

    @Test
    fun `a change that changed nothing, or was refused, leaves no event, and no password reaches the trail`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        withAuditCapture { capture ->
            val db = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "orders", "reader", "never-in-a-log"))
            admin.post("/api/v1/databases/${db.id}/connection-test")
            user.postJson("/api/v1/databases", DatabaseRequest(freshName("x"), DatabaseEngine.REDIS))
            user.delete("/api/v1/databases/${db.id}")
            assertNotNull(capture.awaitEvent { it.message == "database.connection_tested" && it.hasKeyValue("databaseId", db.id.toLong()) })

            assertTrue(capture.events.none { it.message == "database.deleted" && it.hasKeyValue("databaseId", db.id.toLong()) })
            val rendered = capture.events.joinToString("\n") { event ->
                event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
            }
            assertTrue("never-in-a-log" !in rendered)
        }
    }
}
