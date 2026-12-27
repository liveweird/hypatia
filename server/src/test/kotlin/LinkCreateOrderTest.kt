package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkService
import ch.nokillswit.catalog.Reach
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `LinkService.create` with several links: they are judged and answered in the order of the request, and inserted in the order of
 * their edges, as an approval of suggested links inserts them, so that the two never wait for each other in a circle.
 */
class LinkCreateOrderTest {
    @Test
    fun `several links are answered in the order of the request and inserted in the order of their edges`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val columns = listOf("customers.email", "customers.name", "orders.total", "orders.id")
            .map { assets.getValue("${db.name}.public.$it").id }.sorted()
        val actor = TestUsers.seed(uniqueEmail("link-order"), "pw")
        val service = LinkService(sharedDatabaseForTests())

        // The later edge first in the request, as an agent may write it.
        val later = LinkRequest(LinkKind.REFERENCES, columns[2], columns[3])
        val earlier = LinkRequest(LinkKind.REFERENCES, columns[0], columns[1])
        val ids = service.create(listOf(later, earlier), LinkProvenance.AGENT, actor, Reach.EVERYTHING)

        assertEquals(2, ids.size)
        assertTrue(ids[0] > ids[1], "answered in the order of the request, and the earlier edge was inserted first: $ids")
        assertEquals(setOf(ids[0]), admin.linkIdsFrom(columns[2]).toSet())
        assertEquals(setOf(ids[1]), admin.linkIdsFrom(columns[0]).toSet())
    }

    @Test
    fun `the same edge twice in one call is the duplicate it always was, and skipped when asked`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val email = assets.getValue("${db.name}.public.customers.email").id
        val total = assets.getValue("${db.name}.public.orders.total").id
        val actor = TestUsers.seed(uniqueEmail("link-order-twice"), "pw")
        val service = LinkService(sharedDatabaseForTests())
        val link = LinkRequest(LinkKind.REFERENCES, email, total)

        val refused = assertFailsWith<ConflictException> {
            service.create(listOf(link, link), LinkProvenance.AGENT, actor, Reach.EVERYTHING)
        }
        assertEquals("This link already exists", refused.message)
        assertEquals(emptyList(), admin.linkIdsFrom(email), "all or none")

        val ids = service.create(listOf(link, link), LinkProvenance.AGENT, actor, Reach.EVERYTHING, skipExisting = true)
        assertEquals(1, ids.size)
        assertEquals(ids, admin.linkIdsFrom(email))
    }

    private suspend fun HttpClient.linkIdsFrom(assetId: UInt): List<UInt> =
        get("/api/v1/assets/$assetId/links").body<LinkList>().items.filter { it.source.id == assetId }.map { it.id }
}
