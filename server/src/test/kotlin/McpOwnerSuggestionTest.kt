package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * An agent sets the owner of a database, schema or table with `annotate_assets`: a `write` key only suggests it, a `trusted` key sets
 * it at once the way a person's edit does, a `read` key may not, and no key creates or changes an owner. What a person does with
 * what was suggested is `SuggestionOwnerTest`.
 */
class McpOwnerSuggestionTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = mcpArgs(*pairs)

    private suspend fun McpAgent.owner(path: String, owner: String?, vararg more: Pair<String, Any?>) =
        call("annotate_assets", args("items" to listOf(mapOf("path" to path, "owner" to owner) + more)))

    private fun OwnerResponse.ref() = OwnerRef(id, key, name, contact)

    private suspend fun HttpClient.suggestionsOf(agent: McpAgent): SuggestionPage {
        val response = get("/api/v1/suggestions?clientId=${agent.clientId}&sort=id&pageSize=100")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun `a write key's owner only waits, on a table that has another owner, and says so`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val current = admin.createOwner()
        val suggested = admin.createOwner()
        admin.setOwner(table.id, current.id)
        val revision = admin.assetDetail(table.id).asset.revision
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val answer = agent.owner(table.path, suggested.key)

            assertFalse(answer.isError, answer.message)
            assertEquals(listOf("suggested", 1), listOf(answer.text("mode"), answer.int("suggested")))
            assertContains(answer.text("message").orEmpty(), "wait for a person")
            val detail = admin.assetDetail(table.id).asset
            assertEquals(listOf(current.ref(), revision), listOf(detail.owner, detail.revision), "the catalog is as it was")
            val row = admin.suggestionsOf(agent).items.single()
            assertEquals(listOf(SuggestionKind.OWNER, suggested.ref(), current.ref()), listOf(row.kind, row.owner, row.current.owner))

            // The key reads its own suggestion in the same words, and the owner by its key.
            val listed = agent.call("list_suggestions").items.single()
            assertEquals(
                listOf("owner", "SET", suggested.key, "OK", table.path),
                listOf("fact", "action", "owner", "condition", "path").map { listed[it]!!.jsonPrimitive.content },
            )
            val about = agent.call("get_asset", args("path" to table.path))
            assertEquals(suggested.key, about.data["suggestions"]!!.jsonArray.single().jsonObject["owner"]!!.jsonPrimitive.content)
            assertEquals(current.key, about.data["owner"]!!.jsonPrimitive.content, "the confirmed owner is untouched")
            // The same again stores nothing.
            assertEquals(1, agent.owner(table.path, suggested.key).int("alreadyWaiting"))
        }
    }

    @Test
    fun `an empty owner proposes to take the asset's own away, and an owner left out proposes nothing`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val own = admin.createOwner()
        admin.setOwner(table.id, own.id)
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val nothing = agent.call("annotate_assets", args("items" to listOf(mapOf("path" to table.path, "description" to "Orders"))))
            assertEquals(1, nothing.int("suggested"), "only the description")
            assertEquals(listOf(SuggestionKind.DESCRIPTION), admin.suggestionsOf(agent).items.map { it.kind })

            assertEquals(1, agent.owner(table.path, "").int("suggested"))

            val row = admin.suggestionsOf(agent).items.single { it.kind == SuggestionKind.OWNER }
            assertEquals(listOf("CLEAR", null, own.ref()), listOf(row.action.name, row.owner, row.current.owner))
            val listed = agent.call("list_suggestions").items.single { it["fact"]!!.jsonPrimitive.content == "owner" }
            assertEquals("CLEAR", listed["action"]!!.jsonPrimitive.content)
            assertNull(listed["owner"])
        }
    }

    @Test
    fun `an owner nobody knows and an owner on a column are a 400 for a write key and a trusted one, and nothing is stored or applied`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val table = admin.assetAt(db.id, "${db.name}.public.orders")
            val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val owner = admin.createOwner()
            for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
                withMcpAgent(scope) { agent ->
                    agent.owner(table.path, "no-such-owner-${scope.name}").assertFailed("BAD_REQUEST", "no-such-owner")
                    val onColumn = agent.call(
                        "annotate_assets",
                        args("items" to listOf(mapOf("path" to table.path, "owner" to owner.key),
                            mapOf("path" to column.path, "owner" to owner.key))),
                    )
                    onColumn.assertFailed("BAD_REQUEST", column.path, "column")
                    assertEquals(emptyList(), admin.suggestionsOf(agent).items, "all or none")
                    assertNull(admin.assetDetail(table.id).asset.owner, "all or none, also when it applies")
                    // Clearing the owner of a column is no more possible than setting one.
                    agent.owner(column.path, "").assertFailed("BAD_REQUEST", column.path)
                }
            }
        }

    @Test
    fun `a deleted owner is unknown to the tool, and no tool creates one`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)
        val before = admin.get("/api/v1/owners").body<ch.nokillswit.catalog.OwnerList>().items.size
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            agent.owner(table.path, owner.key).assertFailed("BAD_REQUEST", owner.key)
            assertEquals(before, admin.get("/api/v1/owners").body<ch.nokillswit.catalog.OwnerList>().items.size)
        }
    }

    @Test
    fun `a read key may not set an owner`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        withMcpAgent(IntegrationScope.READ) { agent ->
            agent.owner(table.path, owner.key).assertFailed("FORBIDDEN")
            assertNull(admin.assetDetail(table.id).asset.owner)
        }
    }

    @Test
    fun `a trusted key replaces the owner at once, as a person's edit does, and the history keeps the old one`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val current = admin.createOwner()
        val replacement = admin.createOwner()
        admin.setOwner(table.id, current.id)
        val revision = admin.assetDetail(table.id).asset.revision
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val answer = agent.owner(table.path, replacement.key)

            assertFalse(answer.isError, answer.message)
            assertEquals(listOf("applied", 1, 0), listOf(answer.text("mode"), answer.int("changed"), answer.int("unchanged")))
            val detail = admin.assetDetail(table.id).asset
            assertEquals(listOf(replacement.ref(), revision + 1), listOf(detail.owner, detail.revision))
            val event = admin.assetEvents(table.id).first()
            assertEquals(AssetEventType.METADATA_CHANGED, event.type)
            assertEquals(listOf(agent.serviceUserId, true), listOf(event.userId, event.byAgent))
            assertEquals(listOf(current.key, replacement.key), listOf(event.params["owner.from"], event.params["owner.to"]))
            assertEquals(emptyList(), admin.suggestionsOf(agent).items, "nothing waits for a trusted key")

            assertEquals(1, agent.owner(table.path, replacement.key).int("unchanged"))
            val cleared = agent.owner(table.path, "")
            assertEquals(1, cleared.int("changed"))
            assertNull(admin.assetDetail(table.id).asset.owner)
            assertEquals(replacement.key, admin.assetEvents(table.id).first().params["owner.from"])
        }
    }

    @Test
    fun `an empty owner from a trusted key takes only the asset's own away, and an owner left out leaves it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val database = admin.assetAt(db.id, db.name)
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val above = admin.createOwner()
        val own = admin.createOwner()
        admin.setOwner(database.id, above.id)
        admin.setOwner(table.id, own.id)
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            agent.call("annotate_assets", args("items" to listOf(mapOf("path" to table.path, "description" to "Orders"))))
            assertEquals(own.ref(), admin.assetDetail(table.id).asset.owner, "left out")

            assertEquals(1, agent.owner(table.path, "").int("changed"))

            val detail = admin.assetDetail(table.id).asset
            assertNull(detail.owner)
            assertEquals(above.ref(), detail.inheritedOwner?.owner)
            // An asset with none of its own has nothing to take: it is no change.
            assertEquals(1, agent.owner(table.path, "").int("unchanged"))
        }
    }

    @Test
    fun `a rejected owner is refused when asked again, as a fact called owner, and the person's reason comes with it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            assertEquals(1, agent.owner(table.path, owner.key).int("suggested"))
            val id = admin.suggestionsOf(agent).items.single().id
            val rejected = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id), "Orders is not theirs"))
            assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())

            val again = agent.owner(table.path, owner.key)

            assertEquals(0, again.int("suggested"))
            val refused = again.data["refused"]!!.jsonArray.single().jsonObject
            assertEquals(
                listOf(table.path, "owner", "SET", "Orders is not theirs"),
                listOf("path", "fact", "action", "reason").map { refused[it]!!.jsonPrimitive.content },
            )
            val decided = agent.call("list_suggestions", args("status" to "REJECTED")).items.single()
            assertEquals(listOf("owner", owner.key), listOf("fact", "owner").map { decided[it]!!.jsonPrimitive.content })
        }
    }

    @Test
    fun `a key reads OK for a rival's owner and OWNER_GONE for one that was deleted, never the other key's owner`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val mine = admin.createOwner()
        val theirs = admin.createOwner()
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            withMcpAgent(IntegrationScope.WRITE) { other ->
                other.owner(table.path, theirs.key)
                agent.owner(table.path, mine.key)

                val seen = agent.call("list_suggestions").items.single()
                assertEquals("OK", seen["condition"]!!.jsonPrimitive.content, "a rival is not told")
                assertFalse(theirs.key in seen.toString())
                assertEquals(1, agent.call("get_asset", args("path" to table.path)).int("suggestionsOfOthers"))

                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${mine.id}").status)
                assertEquals(
                    SuggestionCondition.OWNER_GONE.name,
                    agent.call("list_suggestions").items.single()["condition"]!!.jsonPrimitive.content,
                )
            }
        }
    }
}
