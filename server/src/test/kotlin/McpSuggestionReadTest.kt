package ch.nokillswit

import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * What a `write` key reads back about its suggestions (`list_suggestions`, and `suggestions` and `suggestionsOfOthers` of
 * `get_asset`): its OWN, in the words of the write tools, and never another key's text, note or reason, nor the name of a person.
 * The tests that must prove an absence first prove, through the REST list, that what is missing is there.
 */
class McpSuggestionReadTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.writer(block: suspend (McpAgent) -> Unit) = withMcpAgent(IntegrationScope.WRITE, block)

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = mcpArgs(*pairs)

    private fun annotation(path: String, vararg fields: Pair<String, Any?>): Map<String, Any?> = mapOf("path" to path) + fields

    private suspend fun McpAgent.annotate(vararg items: Map<String, Any?>) = call("annotate_assets", args("items" to items.toList()))

    private suspend fun McpAgent.describe(asset: AssetResponse, text: String) = annotate(annotation(asset.path, "description" to text))

    private suspend fun McpAgent.link(kind: String, source: String, target: String, vararg fields: Pair<String, Any?>) =
        call("add_links", args("links" to listOf(mapOf("kind" to kind, "source" to source, "target" to target) + fields)))

    private suspend fun McpAgent.listed(vararg pairs: Pair<String, Any?>): McpOutcome =
        call("list_suggestions", args(*pairs)).also { assertFalse(it.isError, it.message) }

    private suspend fun McpAgent.asset(path: String): McpOutcome =
        call("get_asset", args("path" to path)).also { assertFalse(it.isError, it.message) }

    private fun McpOutcome.byFact(): Map<String, JsonObject> = items.associateBy { it["fact"]!!.jsonPrimitive.content }

    private fun McpOutcome.ids(): List<Long> = items.map { it["id"]!!.jsonPrimitive.long }

    private fun JsonObject.str(name: String): String? = this[name]?.jsonPrimitive?.content

    private suspend fun HttpClient.suggestionsOf(
        clientId: UInt,
        status: SuggestionStatus = SuggestionStatus.PENDING,
    ): List<SuggestionResponse> {
        val response = get("/api/v1/suggestions?clientId=$clientId&status=$status&sort=id&pageSize=100")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<SuggestionPage>().items
    }

    private suspend fun HttpClient.reject(ids: List<UInt>, reason: String?) {
        val response = postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.approve(ids: List<UInt>) {
        val response = postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.approveEdited(id: UInt, text: String) {
        val response = postJson("/api/v1/suggestions/$id/approve", SuggestionApproveOneRequest(text = text))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private fun marker(prefix: String) = "$prefix-${UUID.randomUUID().toString().take(8)}"

    private val allStatuses = listOf("PENDING", "APPROVED", "REJECTED")

    @Test
    fun `list_suggestions gives a key its own waiting suggestions, newest first, each fact worded as refused words it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val byPerson = admin.addLink(LinkKind.DUPLICATES, name.id, admin.assetAt(db.id, "${db.name}.public.orders.customer_id").id)
        writer { agent ->
            val everything = annotation(
                email.path,
                "description" to "  The login address  ",
                "origin" to "MANUAL_INPUT",
                "originNote" to "the sign-up form",
                "addClassifications" to listOf(classification.key),
            )
            agent.annotate(everything)
            agent.link("DERIVED_FROM", source.path, target.path, "transformation" to "AGGREGATED", "note" to "sum per customer")
            agent.call("remove_link", args("linkId" to byPerson.id.toInt()))

            val waiting = agent.listed()

            assertEquals(6, waiting.items.size)
            assertEquals(6, waiting.int("total"))
            assertEquals(1, waiting.int("page"))
            assertEquals(20, waiting.int("pageSize"))
            val newestFirst = waiting.ids()
            assertEquals(newestFirst.sortedDescending(), newestFirst, "newest first")
            assertEquals(newestFirst.toSet().size, newestFirst.size)
            val expected = setOf("id", "status", "path", "fact", "action", "text", "origin", "transformation", "condition")
            assertTrue(waiting.items.all { it.keys.all { key -> key in expected } }, "nothing but what the key made: ${waiting.items}")
            val facts = waiting.byFact()
            assertEquals(
                setOf(
                    "description", "origin", "originNote", "classification:${classification.key}",
                    "link:DERIVED_FROM:${target.path}", "unlink:${byPerson.id}",
                ),
                facts.keys,
            )
            facts.getValue("description").let {
                assertEquals(listOf("SET", email.path, "The login address"), listOf(it.str("action"), it.str("path"), it.str("text")))
                assertEquals(listOf("PENDING", "OK"), listOf(it.str("status"), it.str("condition")))
                assertNull(it["decidedAt"], "a waiting one is not decided")
                assertNull(it["reason"])
                assertNull(it["edited"])
            }
            assertEquals(DataOrigin.MANUAL_INPUT.name, facts.getValue("origin").str("origin"))
            assertNull(facts.getValue("origin")["text"])
            assertEquals("the sign-up form", facts.getValue("originNote").str("text"))
            facts.getValue("classification:${classification.key}").let {
                assertEquals("ADD", it.str("action"))
                assertNull(it["text"])
            }
            facts.getValue("link:DERIVED_FROM:${target.path}").let {
                assertEquals(
                    listOf(source.path, "ADD", "AGGREGATED", "sum per customer"),
                    listOf("path", "action", "transformation", "text").map { name -> it.str(name) },
                )
            }
            facts.getValue("unlink:${byPerson.id}").let {
                assertEquals("REMOVE", it.str("action"))
                assertTrue(it.str("path") in setOf(name.path, "${db.name}.public.orders.customer_id"))
            }

            // One mapping: what is refused is worded exactly as what is listed.
            admin.reject(admin.suggestionsOf(agent.clientId).map { it.id }, "No")
            val refused = listOf(
                agent.annotate(everything),
                agent.link("DERIVED_FROM", source.path, target.path, "transformation" to "AGGREGATED", "note" to "sum per customer"),
                agent.call("remove_link", args("linkId" to byPerson.id.toInt())),
            ).flatMap { outcome -> outcome.data["refused"]!!.jsonArray.map { it.jsonObject.str("fact")!! } }.toSet()
            assertEquals(facts.keys, refused)
            assertEquals(facts.keys, agent.listed("status" to "REJECTED").byFact().keys)
            assertEquals(0, agent.listed().int("total"))
        }
    }

    @Test
    fun `a decided suggestion has its time, a rejection its reason and an approval whether it was edited, and never who decided`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val person = reviewer()
            writer { agent ->
                agent.describe(email, "Not the login name")
                agent.describe(name, "The name")
                agent.describe(total, "The sum")
                val byAsset = admin.suggestionsOf(agent.clientId).associateBy { it.asset.id }
                person.client.reject(listOf(byAsset.getValue(email.id).id), "It is the login name, not the address")
                person.client.approveEdited(byAsset.getValue(name.id).id, "The name, edited by a person")
                person.client.approve(listOf(byAsset.getValue(total.id).id))

                assertEquals(0, agent.listed().int("total"), "waiting is the default, and nothing waits any more")
                val rejected = agent.listed("status" to "REJECTED").items.single()
                assertEquals(
                    listOf("description", email.path, "Not the login name"),
                    listOf("fact", "path", "text").map { rejected.str(it) },
                )
                assertEquals("It is the login name, not the address", rejected.str("reason"))
                assertTrue(rejected["decidedAt"]!!.jsonPrimitive.long > 0)
                assertEquals("false", rejected.str("edited"))
                assertNull(rejected["condition"], "a decided one has no condition")
                val approved = agent.listed("status" to "APPROVED").items.associateBy { it.str("path") }
                assertEquals(setOf(name.path, total.path), approved.keys)
                assertEquals("true", approved.getValue(name.path).str("edited"))
                assertEquals("The name", approved.getValue(name.path).str("text"), "what the key suggested, not what the person entered")
                assertEquals("false", approved.getValue(total.path).str("edited"))
                assertNull(approved.getValue(total.path)["reason"], "no member, never a null")
                val seen = allStatuses.map { agent.listed("status" to it).data.toString() }.joinToString()
                assertFalse(person.name in seen, "an agent needs the reason, not who")
                assertFalse("edited by a person" in seen)

                agent.call("list_suggestions", args("status" to "OBSOLETE"))
                    .assertFailed("BAD_REQUEST", "status must be one of PENDING, APPROVED, REJECTED")
                agent.call("list_suggestions", args("status" to "ALL")).assertFailed("BAD_REQUEST", "status must be one of")
            }
        }

    @Test
    fun `list_suggestions pages, narrows by place and refuses what it cannot take`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val paths = listOf("customers.email", "customers.name", "orders.total", "orders.customer_id", "customers")
            .map { "${db.name}.public.$it" }
        val assets = admin.assetsByPath(db.id)
        writer { agent ->
            for ((n, path) in paths.withIndex()) agent.describe(assets.getValue(path), "Described $n")

            val first = agent.listed("pageSize" to 2)
            val second = agent.listed("pageSize" to 2, "page" to 2)
            val third = agent.listed("pageSize" to 2, "page" to 3)
            assertEquals(listOf(2, 2, 1), listOf(first, second, third).map { it.items.size })
            assertEquals(5, third.int("total"))
            val all = first.ids() + second.ids() + third.ids()
            assertEquals(all.sortedDescending(), all, "one order across the pages")
            val shown = listOf(first, second, third).flatMap { page -> page.items.map { it.str("path")!! } }
            assertEquals(paths.reversed(), shown, "newest first")
            assertEquals(0, agent.listed("page" to 4).items.size)

            suspend fun inside(vararg pairs: Pair<String, Any?>) = agent.listed(*pairs)
            assertEquals(5, inside("within" to db.name).int("total"))
            assertEquals(5, inside("within" to "${db.name}.public").int("total"))
            assertEquals(3, inside("within" to "${db.name}.public.customers").int("total"), "a table and its columns")
            assertEquals(listOf(paths[2]), inside("within" to paths[2]).items.map { it.str("path") })

            agent.call("list_suggestions", args("within" to "${db.name}.public.nowhere")).assertFailed("NOT_FOUND", "No asset at")
            agent.call("list_suggestions", args("page" to 0)).assertFailed("BAD_REQUEST", "page must be between")
            agent.call("list_suggestions", args("pageSize" to 101)).assertFailed("BAD_REQUEST", "pageSize must be between")
            agent.call("list_suggestions", args("status" to 5)).assertFailed("BAD_REQUEST")
        }
    }

    @Test
    fun `a waiting suggestion says its condition in words, and an agent is told of nothing but the word`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val id = admin.assetAt(db.id, "${db.name}.public.customers.id")
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals.customer_id")
        writer { agent ->
            writer { other ->
                agent.describe(email, "Mine, before a hand edit")
                agent.describe(name, "Said by both")
                agent.describe(total, "Mine, a sum")
                other.describe(total, "Theirs, a total")
                agent.describe(id, "Both say it, one was rejected")
                other.describe(id, "Both say it, one was rejected")
                agent.describe(view, "A view's column")
                admin.annotateAsset(email, "A hand edit")
                admin.annotateAsset(name, "Said by both")
                admin.reject(admin.suggestionsOf(other.clientId).filter { it.asset.id == id.id }.map { it.id }, "No")
                admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

                val conditions = agent.listed().items.associate { it.str("path")!! to it.str("condition")!! }
                assertEquals(
                    mapOf(
                        email.path to "CHANGED_SINCE",
                        name.path to "ALREADY_SO",
                        total.path to "OK",
                        id.path to "REJECTED_BEFORE",
                        view.path to "ASSET_REMOVED",
                    ),
                    conditions,
                )
                // The control: a person's list still says RIVAL for the row the agent is told is OK.
                assertEquals(
                    SuggestionCondition.RIVAL,
                    admin.suggestionsOf(agent.clientId).single { it.asset.id == total.id }.condition,
                )
                assertFalse("RIVAL" in agent.listed().data.toString() + agent.asset(total.path).data.toString())
            }
        }
    }

    @Test
    fun `a key cannot tell by changing its own value what another key has waiting, because it never sees RIVAL`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        writer { agent ->
            writer { other ->
                other.annotate(annotation(email.path, "origin" to "MANUAL_INPUT"))
                suspend fun seen(): List<String?> = listOf(
                    agent.listed().items.single().str("condition"),
                    agent.asset(email.path).data["suggestions"]!!.jsonArray.single().jsonObject.str("condition"),
                )

                agent.annotate(annotation(email.path, "origin" to "API_IMPORT"))
                val different = seen()
                assertEquals(SuggestionCondition.RIVAL, admin.suggestionsOf(agent.clientId).single().condition, "the person's list")
                agent.annotate(annotation(email.path, "origin" to "MANUAL_INPUT"))
                val same = seen()
                assertEquals(SuggestionCondition.OK, admin.suggestionsOf(agent.clientId).single().condition, "the person's list")

                assertEquals(listOf("OK", "OK"), different)
                assertEquals(different, same, "nothing in the answers tells a rival from none")
            }
        }
    }

    @Test
    fun `within a column finds the links that start there and not those that end there`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        writer { agent ->
            agent.link("DERIVED_FROM", source.path, target.path)
            agent.describe(target, "A description of the target")
            assertEquals(listOf("link:DERIVED_FROM:${target.path}"), agent.listed("within" to source.path).items.map { it.str("fact") })
            assertEquals(listOf("description"), agent.listed("within" to target.path).items.map { it.str("fact") })
            assertEquals(2, agent.listed("within" to "${db.name}.public").int("total"))
        }
    }

    @Test
    fun `a suggestion follows a rename, a CLEAR has no text, a REMOVE of a classification and a link that is gone are worded`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val classification = admin.addClassification()
            val other = admin.addClassification()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
            val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val kept = admin.assetAt(db.id, "${db.name}.public.orders.id")
            admin.annotateAsset(email, "To be cleared")
            admin.annotateAsset(name, classificationIds = listOf(classification.id))
            val byPerson = admin.addLink(LinkKind.DUPLICATES, kept.id, admin.assetAt(db.id, "${db.name}.public.customers.id").id)
            writer { agent ->
                agent.annotate(
                    annotation(email.path, "description" to ""),
                    annotation(name.path, "removeClassifications" to listOf(classification.key), "addClassifications" to listOf(other.key)),
                )
                agent.link("DERIVED_FROM", source.path, target.path)
                agent.call("remove_link", args("linkId" to byPerson.id.toInt()))
                admin.suggestionsOf(agent.clientId).let { assertEquals(5, it.size) }

                val facts = agent.listed().byFact()
                facts.getValue("description").let {
                    assertEquals(listOf("CLEAR", "OK"), listOf(it.str("action"), it.str("condition")))
                    assertNull(it["text"])
                }
                assertEquals("REMOVE", facts.getValue("classification:${classification.key}").str("action"))
                assertEquals("ADD", facts.getValue("classification:${other.key}").str("action"))

                // The link a person entered is deleted by a person: the removal is already so.
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/${byPerson.id}").status)
                val gone = agent.listed().byFact().getValue("unlink:${byPerson.id}")
                assertEquals(listOf("REMOVE", "ALREADY_SO"), listOf(gone.str("action"), gone.str("condition")))
                assertTrue(gone.str("path") in setOf(kept.path, "${db.name}.public.customers.id"))

                // A classification a person deleted.
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${other.id}").status)
                assertEquals("CLASSIFICATION_GONE", agent.listed().byFact().getValue("classification:${other.key}").str("condition"))

                // A rename of the database moves the asset and the end of the link, and the key is told where they are now.
                val renamed = freshName("renamed")
                val response = admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(renamed, DatabaseEngine.POSTGRESQL))
                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
                val after = agent.listed()
                val renamedTarget = "$renamed.public.orders.total"
                after.byFact().getValue("link:DERIVED_FROM:$renamedTarget").let {
                    assertEquals("$renamed.public.order_totals.total", it.str("path"))
                }
                assertEquals("$renamed.public.customers.email", after.byFact().getValue("description").str("path"))
                assertTrue(after.items.all { it.str("path")!!.startsWith("$renamed.") })
            }
        }

    @Test
    fun `no tool of a key shows another key's text, note or reason, whatever the arguments`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val theirs = marker("THEIRTEXT")
        val theirReason = marker("THEIRREASON")
        val theirEdit = marker("THEIREDIT")
        val mine = marker("MINETEXT")
        writer { agent ->
            writer { other ->
                other.annotate(
                    annotation(
                        email.path,
                        "description" to "$theirs on the email",
                        "originNote" to "$theirs note",
                        "addClassifications" to listOf(classification.key),
                    ),
                    annotation(name.path, "description" to "$theirs rejected"),
                    annotation(customers.path, "description" to "$theirs approved"),
                )
                other.link("DERIVED_FROM", source.path, target.path, "note" to "$theirs link note")
                val rows = admin.suggestionsOf(other.clientId).associateBy { it.asset.id to it.kind }
                admin.reject(listOf(rows.getValue(name.id to SuggestionKind.DESCRIPTION).id), theirReason)
                admin.approveEdited(rows.getValue(customers.id to SuggestionKind.DESCRIPTION).id, theirEdit)
                agent.describe(email, "$mine on the email")
                agent.describe(target, "$mine on the target")

                // The positive control: all of it is there, for a person asking for that key.
                val pending = admin.suggestionsOf(other.clientId)
                assertEquals(setOf("$theirs on the email", "$theirs note", "$theirs link note"), pending.mapNotNull { it.text }.toSet())
                assertEquals(1, pending.count { it.classification?.key == classification.key })
                assertEquals(listOf(theirReason), admin.suggestionsOf(other.clientId, SuggestionStatus.REJECTED).map { it.reason })
                assertEquals(listOf(true), admin.suggestionsOf(other.clientId, SuggestionStatus.APPROVED).map { it.edited })

                val theirIds = admin.suggestionsOf(other.clientId).map { it.id.toLong() } +
                    SuggestionStatus.entries.filter { it != SuggestionStatus.PENDING }
                        .flatMap { admin.suggestionsOf(other.clientId, it).map { row -> row.id.toLong() } }
                val ownIds = admin.suggestionsOf(agent.clientId).map { it.id.toLong() }.toSet()
                val forbidden = listOf(theirs, theirReason, theirEdit, other.name, "$theirs".take(8))
                val guesses = listOf(
                    emptyArray(),
                    arrayOf("status" to "REJECTED"),
                    arrayOf("status" to "APPROVED"),
                    arrayOf("pageSize" to 100),
                    arrayOf("pageSize" to 1, "page" to 2),
                    arrayOf("page" to 2),
                    arrayOf("within" to db.name),
                    arrayOf("within" to email.path),
                    arrayOf("within" to customers.path),
                    arrayOf("within" to target.path),
                    arrayOf("mine" to false),
                    arrayOf("clientId" to other.clientId.toInt()),
                    arrayOf("client" to other.name, "status" to "REJECTED"),
                    arrayOf("id" to theirIds.first(), "ids" to theirIds, "suggestionId" to theirIds.first()),
                    arrayOf("all" to true, "mine" to false, "status" to "APPROVED"),
                )
                for (guess in guesses) {
                    val seen = agent.listed(*guess)
                    val raw = seen.data.toString()
                    forbidden.forEach { assertFalse(it in raw, "$guess shows $it: $raw") }
                    assertTrue(seen.ids().all { it in ownIds }, "$guess lists a row that is not the key's: ${seen.ids()}")
                    assertTrue(seen.ids().none { it in theirIds })
                }
                assertEquals(ownIds, agent.listed().ids().toSet(), "its own are all there")

                // get_asset: the numbers of the others, never their words, whichever end of a link is asked.
                for (asset in listOf(email, name, customers, source, target)) {
                    val raw = agent.asset(asset.path).data.toString()
                    // What the person entered when approving is the catalog's own description now, and is shown as such.
                    (forbidden - theirEdit).forEach { assertFalse(it in raw, "get_asset ${asset.path} shows $it") }
                }
                val onEmail = agent.asset(email.path)
                assertEquals(listOf("description"), onEmail.data["suggestions"]!!.jsonArray.map { it.jsonObject.str("fact") })
                assertEquals("$mine on the email", onEmail.data["suggestions"]!!.jsonArray.single().jsonObject.str("text"))
                assertEquals(3, onEmail.int("suggestionsOfOthers"), "a number, so that it is known that others have suggested")
                assertEquals(1, agent.asset(source.path).int("suggestionsOfOthers"), "the link from it")
                assertEquals(1, agent.asset(target.path).int("suggestionsOfOthers"), "the link to it")
                assertNull(agent.asset(name.path).data["suggestionsOfOthers"], "a rejected one no longer waits")
                assertNull(agent.asset(name.path).data["suggestions"])

                // And the other way round.
                val back = (allStatuses.map { other.listed("status" to it).data } + other.asset(email.path).data).joinToString()
                assertFalse(mine in back)
                assertFalse(agent.name in back)
            }
        }
    }

    @Test
    fun `get_asset has the key's own waiting suggestions apart from what is confirmed, at most 20, and none when there is none`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val classification = admin.addClassification()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
            val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
            writer { agent ->
                val bare = agent.asset(email.path).data
                listOf("suggestions", "suggestionsTruncated", "suggestionsOfOthers").forEach {
                    assertNull(bare[it], "$it is absent when there is none")
                }

                agent.annotate(annotation(email.path, "description" to "Waiting", "addClassifications" to listOf(classification.key)))
                agent.link("DERIVED_FROM", source.path, target.path, "note" to "a note")
                val shown = agent.asset(email.path).data
                assertEquals(
                    setOf("classification:${classification.key}", "description"),
                    shown["suggestions"]!!.jsonArray.map { it.jsonObject.str("fact")!! }.toSet(),
                )
                assertNull(shown["description"], "a suggestion is not the description")
                assertNull(shown["classifications"], "nor a classification")
                assertNull(shown["suggestionsTruncated"])
                assertNull(shown["suggestionsOfOthers"])
                val ids = shown["suggestions"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.long }
                assertEquals(ids.sortedDescending(), ids, "newest first")

                for (end in listOf(source, target)) {
                    val seen = agent.asset(end.path).data
                    val facts = seen["suggestions"]!!.jsonArray.map { it.jsonObject.str("fact") }
                    assertEquals(listOf("link:DERIVED_FROM:${target.path}"), facts)
                    assertEquals(source.path, seen["suggestions"]!!.jsonArray.single().jsonObject.str("path"))
                    assertNull(seen["links"], "a waiting link is not one of its links")
                }

                withFillers(21) { classifications ->
                    suspend fun suggest(ids: List<UInt>) = TestSuggestions.service.suggest(
                        agent.clientId, agent.serviceUserId, ids.map { SuggestedClassification(name.id, it, add = true) },
                        Reach.EVERYTHING,
                    )
                    suggest(classifications.take(20))
                    val exactly = agent.asset(name.path).data
                    assertEquals(20, exactly["suggestions"]!!.jsonArray.size)
                    assertNull(exactly["suggestionsTruncated"], "20 is not more than 20")
                    suggest(classifications.takeLast(1))
                    val many = agent.asset(name.path)
                    assertEquals(20, many.data["suggestions"]!!.jsonArray.size)
                    assertTrue(many.data["suggestionsTruncated"]!!.jsonPrimitive.boolean)
                    val newest = many.data["suggestions"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.long }
                    assertEquals(newest.sortedDescending(), newest)
                    assertEquals(21, agent.listed("within" to name.path).int("total"), "list_suggestions has them all")
                }
            }
        }

    @Test
    fun `a read key and a trusted key have none of their own, and a read key still reads how many others have waiting`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val words = marker("WRITERWORDS")
        writer { agent ->
            agent.describe(email, words)
            for (scope in listOf(IntegrationScope.READ, IntegrationScope.TRUSTED)) {
                withMcpAgent(scope) { other ->
                    val none = other.listed()
                    assertEquals(0, none.int("total"))
                    assertEquals(emptyList(), none.items)
                    assertEquals(0, other.listed("status" to "REJECTED").int("total"))
                    val seen = other.asset(email.path)
                    assertEquals(1, seen.int("suggestionsOfOthers"), "$scope")
                    assertNull(seen.data["suggestions"])
                    assertFalse(words in seen.data.toString())
                }
            }
        }
    }

    @Test
    fun `what belongs to a deleted database is in no answer, and a link whose other end is gone keeps the path it remembered`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val doomed = admin.shopDatabase()
            val kept = admin.shopDatabase()
            val here = admin.assetAt(kept.id, "${kept.name}.public.orders.id")
            val there = admin.assetAt(doomed.id, "${doomed.name}.public.customers.id")
            val gone = admin.assetAt(doomed.id, "${doomed.name}.public.customers.name")
            val words = marker("DOOMEDWORDS")
            writer { agent ->
                agent.link("REFERENCES", here.path, there.path)
                agent.describe(gone, "$words waiting")
                agent.describe(admin.assetAt(doomed.id, "${doomed.name}.public.customers.email"), "$words rejected")
                agent.describe(admin.assetAt(doomed.id, "${doomed.name}.public.orders.total"), "$words approved")
                val rows = admin.suggestionsOf(agent.clientId)
                admin.reject(rows.filter { it.text == "$words rejected" }.map { it.id }, "$words reason")
                admin.approve(rows.filter { it.text == "$words approved" || it.kind == SuggestionKind.LINK }.map { it.id })
                assertEquals(listOf(1, 2, 1), allStatuses.map { agent.listed("status" to it).int("total") }, "all of it is there")

                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${doomed.id}").status)

                val after = allStatuses.associateWith { agent.listed("status" to it) }
                after.values.forEach { assertFalse(words in it.data.toString(), "a deleted database's suggestion is listed: ${it.data}") }
                assertEquals(0, after.getValue("PENDING").int("total"))
                assertEquals(0, after.getValue("REJECTED").int("total"))
                val approved = after.getValue("APPROVED").items.single()
                assertEquals("link:REFERENCES:${there.path}", approved.str("fact"), "the end that is gone is named by the path remembered")
                assertEquals(here.path, approved.str("path"))
            }
        }
}
