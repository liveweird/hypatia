package ch.nokillswit

import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.integration.AccessOutcome
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkRemoval
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

/** `keyNarrowed` of the list of suggestions: whether the key that made a waiting one could still make it. */
class SuggestionKeyNarrowedTest {

    /**
     * Six waiting suggestions of one key over two databases, each about an asset of its own: a description in each, a reference from
     * [first] into [second] and one the other way, a duplicate across both, and the removal of a link from [second] into [first].
     */
    private class Scene(
        val admin: HttpClient,
        val key: SuggestingKey,
        val first: UInt,
        val second: UInt,
        val textInFirst: AssetResponse,
        val textInSecond: AssetResponse,
        val linkFromFirst: AssetResponse,
        val linkFromSecond: AssetResponse,
        val duplicate: AssetResponse,
        val removalFromSecond: AssetResponse,
        /** The columns of [second] that the reference and the duplicate from [first] end at. */
        val endsInSecond: List<UInt>,
    ) {
        private var revision = 0L

        val all = setOf(textInFirst, textInSecond, linkFromFirst, linkFromSecond, duplicate, removalFromSecond).map { it.path }.toSet()

        suspend fun rows(status: SuggestionStatus = SuggestionStatus.PENDING): List<SuggestionResponse> {
            val response = admin.get("/api/v1/suggestions?clientId=${key.clientId}&status=$status&pageSize=100")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<SuggestionPage>().items
        }

        /** The paths of the assets whose suggestion says that the key was narrowed. */
        suspend fun narrowed(status: SuggestionStatus = SuggestionStatus.PENDING): Set<String> =
            rows(status).filter { it.keyNarrowed }.map { it.asset.path }.toSet()

        suspend fun setAccess(access: KeyAccess) {
            val outcome = TestIntegrationClients.service.setAccess(key.clientId, access, revision).outcome
            assertEquals(AccessOutcome.CHANGED, outcome)
            revision++
        }

        fun access(
            sees: List<UInt>? = null,
            changes: List<UInt>? = null,
            scope: IntegrationScope = IntegrationScope.WRITE,
        ) = KeyAccess(scope, sees == null, sees.orEmpty(), changes == null, changes.orEmpty())
    }

    private suspend fun ApplicationTestBuilder.scene(block: suspend (Scene) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = admin.shopDatabase()
        val second = admin.shopDatabase()
        val inFirst = admin.assetsByPath(first.id)
        val inSecond = admin.assetsByPath(second.id)
        fun one(path: String) = inFirst.getValue("${first.name}.public.$path")
        fun two(path: String) = inSecond.getValue("${second.name}.public.$path")
        val byPerson = admin.addLink(LinkKind.DERIVED_FROM, two("orders.total").id, one("orders.total").id)
        withSuggestingKey { key ->
            key.suggest(
                SuggestedDescription(one("customers.email").id, "In the first"),
                SuggestedDescription(two("customers.email").id, "In the second"),
                SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, one("orders.customer_id").id, two("customers.id").id)),
                SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, two("orders.customer_id").id, one("customers.id").id)),
                SuggestedLink(LinkRequest(LinkKind.DUPLICATES, one("customers.name").id, two("customers.name").id)),
                SuggestedLinkRemoval(byPerson.id),
            )
            block(
                Scene(
                    admin, key, first.id, second.id,
                    one("customers.email"), two("customers.email"), one("orders.customer_id"), two("orders.customer_id"),
                    one("customers.name"), two("orders.total"), listOf(two("customers.id").id, two("customers.name").id),
                ),
            )
        }
    }

    @Test
    fun `a key whose scope was lowered could suggest nothing of it, and one raised to trusted all of it`() = testApplication {
        scene { scene ->
            assertEquals(6, scene.rows().size)
            assertEquals(emptySet(), scene.narrowed())
            scene.setAccess(scene.access(scope = IntegrationScope.READ))
            assertEquals(scene.all, scene.narrowed())
            scene.setAccess(scene.access(scope = IntegrationScope.TRUSTED))
            assertEquals(emptySet(), scene.narrowed())
        }
    }

    @Test
    fun `a database that is no longer seen takes what is about it and every link with an end in it`() = testApplication {
        scene { scene ->
            scene.setAccess(scene.access(sees = listOf(scene.first)))
            assertEquals(scene.all - scene.textInFirst.path, scene.narrowed())
            scene.setAccess(scene.access())
            assertEquals(emptySet(), scene.narrowed(), "widened again")
        }
    }

    @Test
    fun `a database seen and no longer changeable is judged by the start of a link, and by either end of a duplicate`() = testApplication {
        scene { scene ->
            // Both are seen. Only the first is changeable: the link into the second stays, the duplicate too.
            scene.setAccess(scene.access(changes = listOf(scene.first)))
            assertEquals(
                setOf(scene.textInSecond.path, scene.linkFromSecond.path, scene.removalFromSecond.path),
                scene.narrowed(),
            )
            // And the other way round, with a chosen list to see.
            scene.setAccess(scene.access(sees = listOf(scene.first, scene.second), changes = listOf(scene.second)))
            assertEquals(setOf(scene.textInFirst.path, scene.linkFromFirst.path), scene.narrowed())
            scene.setAccess(scene.access(changes = emptyList()))
            assertEquals(scene.all, scene.narrowed())
        }
    }

    @Test
    fun `a link whose other end left the catalog is judged by its start alone`() = testApplication {
        scene { scene ->
            // Deleting a database closes what names it, so no step of the application leaves such a row waiting: it is made by hand.
            executeSql("UPDATE assets SET state = 'DELETED' WHERE id IN (${scene.endsInSecond.joinToString()})")
            val cut = setOf(scene.linkFromFirst.path, scene.duplicate.path)
            assertEquals(2, scene.rows().count { it.asset.path in cut && it.target == null })
            scene.setAccess(scene.access(sees = listOf(scene.first)))
            assertEquals(scene.all - cut - scene.textInFirst.path, scene.narrowed(), "the start is seen and changeable")
            scene.setAccess(scene.access(sees = listOf(scene.first), changes = emptyList()))
            assertEquals(scene.all, scene.narrowed())
        }
    }

    @Test
    fun `each key of a page is judged by its own access`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shopDatabase()
        val asset = admin.assetsByPath(shop.id).getValue("${shop.name}.public.customers.email")
        withSuggestingKey { reachesAll ->
            withSuggestingKey { limited ->
                withSuggestingKey { narrowed ->
                    withSuggestingKey { revoked ->
                        for ((n, key) in listOf(reachesAll, limited, narrowed, revoked).withIndex()) {
                            key.suggest(SuggestedDescription(asset.id, "What key $n says"))
                        }
                        val service = TestIntegrationClients.service
                        val chosen = KeyAccess(IntegrationScope.WRITE, false, listOf(shop.id), true, emptyList())
                        assertEquals(AccessOutcome.CHANGED, service.setAccess(limited.clientId, chosen, 0).outcome)
                        val none = KeyAccess(IntegrationScope.WRITE, false, emptyList(), true, emptyList())
                        assertEquals(AccessOutcome.CHANGED, service.setAccess(narrowed.clientId, none, 0).outcome)
                        assertEquals(AccessOutcome.CHANGED, service.setAccess(revoked.clientId, none, 0).outcome)
                        service.revoke(revoked.clientId)
                        val rows = admin.get("/api/v1/suggestions?assetId=${asset.id}").body<SuggestionPage>().items
                        assertEquals(
                            mapOf(
                                reachesAll.clientId to false,
                                limited.clientId to false,
                                narrowed.clientId to true,
                                revoked.clientId to false,
                            ),
                            rows.associate { it.client.id to it.keyNarrowed },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `a narrowed key's suggestion is approved as any other, and neither a decided one nor a revoked key's says it`() =
        testApplication {
            scene { scene ->
                scene.setAccess(scene.access(scope = IntegrationScope.READ))
                val rows = scene.rows().associateBy { it.asset.path }
                val approved = rows.getValue(scene.textInFirst.path)
                val rejected = rows.getValue(scene.textInSecond.path)
                assertEquals(SuggestionCondition.OK, approved.condition)
                val approval = scene.admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(approved.id)))
                assertEquals(HttpStatusCode.OK, approval.status, approval.bodyAsText())
                val rejection = scene.admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(rejected.id)))
                assertEquals(HttpStatusCode.OK, rejection.status, rejection.bodyAsText())

                for (status in listOf(SuggestionStatus.APPROVED, SuggestionStatus.REJECTED)) {
                    assertEquals(1, scene.rows(status).size, "$status")
                    assertEquals(emptySet(), scene.narrowed(status), "$status")
                }
                assertEquals(scene.all - approved.asset.path - rejected.asset.path, scene.narrowed())

                TestIntegrationClients.service.revoke(scene.key.clientId)
                assertEquals(4, scene.rows().size)
                assertEquals(emptySet(), scene.narrowed(), "a revoked key says so itself")
            }
        }
}
