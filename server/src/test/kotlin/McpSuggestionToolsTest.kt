package ch.nokillswit

import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestedGraphLinks
import ch.nokillswit.suggestions.SuggestedGraphLinksRequest
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionCounts
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * What the write tools do for a `write` key: what it enters about assets and links is only SUGGESTED, and for a `trusted` key (in
 * `McpCatalogToolsTest`) it applies at once. Importing a schema and creating a database apply at once for both. People decide through
 * `/api/v1/suggestions`; a key never does.
 */
class McpSuggestionToolsTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.writer(block: suspend (McpAgent) -> Unit) = withMcpAgent(IntegrationScope.WRITE, block)

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = mcpArgs(*pairs)

    private fun annotation(path: String, vararg fields: Pair<String, Any?>): Map<String, Any?> = mapOf("path" to path) + fields

    private suspend fun McpAgent.annotate(vararg items: Map<String, Any?>) = call("annotate_assets", args("items" to items.toList()))

    private fun link(kind: String, source: String, target: String, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("kind" to kind, "source" to source, "target" to target) + fields

    private suspend fun McpAgent.link(vararg links: Map<String, Any?>) = call("add_links", args("links" to links.toList()))

    private suspend fun HttpClient.linksOf(assetId: UInt): List<LinkResponse> = get("/api/v1/assets/$assetId/links").body<LinkList>().items

    /** The suggestions of [agent] about [database], whatever their status, newest last. */
    private suspend fun HttpClient.suggestionsOf(
        agent: McpAgent,
        database: DatabaseResponse,
        status: SuggestionStatus = SuggestionStatus.PENDING,
    ) = get("/api/v1/suggestions?databaseId=${database.id}&clientId=${agent.clientId}&status=$status&sort=id&pageSize=100").run {
        assertEquals(HttpStatusCode.OK, this.status, bodyAsText())
        body<SuggestionPage>().items
    }

    private suspend fun HttpClient.rejectAll(ids: List<UInt>, reason: String?) {
        val response = postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun McpAgent.withdraw(ids: List<UInt>) = call("withdraw_suggestions", args("ids" to ids.map { it.toInt() }))

    private fun McpOutcome.notWaiting(): List<UInt> = data["notWaiting"]!!.jsonArray.map { it.jsonPrimitive.content.toUInt() }

    private suspend fun HttpClient.waitingAbout(assetId: UInt): Int =
        get("/api/v1/suggestions/counts?assetId=$assetId").body<SuggestionCounts>().items.single().pending

    private fun McpOutcome.message(name: String): String = text(name).orEmpty()

    private fun McpOutcome.refused(): List<JsonObject> = data["refused"]!!.jsonArray.map { it.jsonObject }

    private fun McpOutcome.counts() = listOf("suggested", "alreadyWaiting", "unchanged", "withdrawn", "pending").map(::int)

    @Test
    fun `a write key's annotations wait for a person, and nothing the catalog says changes`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val before = admin.assetDetail(email.id).asset
        writer { agent ->
            withAuditCapture { capture ->
                val outcome = agent.annotate(
                    annotation(
                        email.path,
                        "description" to "  The address people log in with  ",
                        "origin" to "MANUAL_INPUT",
                        "originNote" to "the sign-up form",
                        "addClassifications" to listOf(classification.key),
                    ),
                    annotation(customers.path, "description" to "The people"),
                )

                assertFalse(outcome.isError, outcome.message)
                assertEquals("suggested", outcome.text("mode"))
                assertEquals(listOf(5, 0, 0, 0, 5), outcome.counts())
                assertEquals(2_000, outcome.int("limit"))
                assertEquals(emptyList(), outcome.refused())
                assertNull(outcome.data["changed"], "nothing was changed, so no count says it was")
                assertTrue("wait" in outcome.text("message").orEmpty(), "the answer says the entries wait for approval")

                val after = admin.assetDetail(email.id).asset
                assertNull(after.description)
                assertNull(after.origin)
                assertNull(after.originNote)
                assertEquals(emptyList(), after.classifications)
                assertEquals(before.revision, after.revision, "a suggestion is no revision")
                assertEquals(emptyList(), admin.assetEvents(email.id))
                assertNull(admin.assetDetail(customers.id).asset.description)

                val waiting = admin.suggestionsOf(agent, db)
                assertEquals(5, waiting.size)
                assertEquals(
                    setOf(email.id to "The address people log in with", customers.id to "The people"),
                    waiting.filter { it.kind == SuggestionKind.DESCRIPTION }.map { it.asset.id to it.text }.toSet(),
                )
                val byKind = waiting.filter { it.asset.id == email.id }.associateBy { it.kind }
                assertEquals(DataOrigin.MANUAL_INPUT, byKind.getValue(SuggestionKind.ORIGIN).origin)
                assertEquals("the sign-up form", byKind.getValue(SuggestionKind.ORIGIN_NOTE).text)
                assertEquals(classification.key, byKind.getValue(SuggestionKind.CLASSIFICATION).classification?.key)
                assertEquals(setOf(agent.name), waiting.map { it.client.name }.toSet())

                fun ours(event: String) = { logged: ch.qos.logback.classic.spi.ILoggingEvent ->
                    logged.message == event && logged.hasKeyValue("clientId", agent.clientId.toLong())
                }
                assertNotNull(capture.awaitEvent(ours("suggestion.created")))
                val created = capture.events.single(ours("suggestion.created"))
                assertTrue(created.hasKeyValue("suggested", 5) && created.hasKeyValue("withdrawn", 0))
                assertTrue(created.hasKeyValue("byUserId", agent.serviceUserId.toLong()))
                val fields = created.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                assertFalse("log in with" in fields, "counts only, never the text")
                assertFalse(capture.events.any(ours("asset.metadata_bulk_updated")))
            }
        }
    }

    @Test
    fun `a field left out is no suggestion, an empty text clears, and a call with nothing to say stores nothing`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.annotateAsset(total, "Gross", DataOrigin.CALCULATED, "the nightly job")
        writer { agent ->
            val nothing = agent.annotate(annotation(total.path))
            assertFalse(nothing.isError, nothing.message)
            assertEquals(listOf(0, 0, 0, 0, 0), nothing.counts())

            val clearing = agent.annotate(annotation(total.path, "description" to "", "origin" to "", "originNote" to "  "))
            assertEquals(listOf(3, 0, 0, 0, 3), clearing.counts())
            val waiting = admin.suggestionsOf(agent, db)
            assertEquals(setOf(SuggestionAction.CLEAR), waiting.map { it.action }.toSet())
            assertEquals(
                setOf(SuggestionKind.DESCRIPTION, SuggestionKind.ORIGIN, SuggestionKind.ORIGIN_NOTE),
                waiting.map { it.kind }.toSet(),
            )
            val shown = admin.assetDetail(total.id).asset
            assertEquals("Gross", shown.description, "a clearing that waits clears nothing")
            assertEquals(DataOrigin.CALCULATED, shown.origin)
        }
    }

    @Test
    fun `a repeat of a waiting suggestion is alreadyWaiting, a correction replaces, a catalog's word takes it back`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        writer { agent ->
            assertEquals(listOf(1, 0, 0, 0, 1), agent.annotate(annotation(name.path, "description" to "The full name")).counts())
            val first = admin.suggestionsOf(agent, db).single()

            val repeat = agent.annotate(annotation(name.path, "description" to "The full name"))
            assertEquals(listOf(0, 1, 0, 0, 1), repeat.counts())
            assertEquals(first.id, admin.suggestionsOf(agent, db).single().id, "the same row, not a new one")

            val corrected = agent.annotate(annotation(name.path, "description" to "The full name of the customer"))
            assertEquals(listOf(1, 0, 0, 0, 1), corrected.counts())
            val replaced = admin.suggestionsOf(agent, db).single()
            assertTrue(replaced.id != first.id)
            assertEquals("The full name of the customer", replaced.text)

            admin.annotateAsset(name, "The full name of the customer")
            val taken = agent.annotate(annotation(name.path, "description" to "The full name of the customer"))
            assertEquals(listOf(0, 0, 0, 1, 0), taken.counts(), "the catalog says it now: the waiting row goes")
            assertEquals(emptyList(), admin.suggestionsOf(agent, db))
            val repeated = agent.annotate(annotation(name.path, "description" to "The full name of the customer"))
            assertEquals(listOf(0, 0, 1, 0, 0), repeated.counts())
        }
    }

    @Test
    fun `a call with one wrong item stores nothing`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val classification = admin.addClassification()
        writer { agent ->
            val good = annotation(email.path, "description" to "Fine")
            agent.annotate(good, annotation("${db.name}.public.nowhere", "description" to "x")).assertFailed("NOT_FOUND", "No asset at")
            agent.annotate(good, annotation(email.path, "addClassifications" to listOf("no-such-key")))
                .assertFailed("BAD_REQUEST", "no-such-key")
            agent.annotate(good, annotation(email.path, "origin" to "MAGIC")).assertFailed("BAD_REQUEST", "origin")
            agent.annotate(good, annotation(email.path, "description" to "d".repeat(10_001))).assertFailed("BAD_REQUEST", "description")
            agent.annotate(
                good,
                annotation(
                    email.path,
                    "addClassifications" to listOf(classification.key),
                    "removeClassifications" to listOf(classification.key),
                ),
            ).assertFailed("BAD_REQUEST", "in addClassifications and in removeClassifications")
            agent.link(
                link("DUPLICATES", email.path, "${db.name}.public.customers.name"),
                link("DUPLICATES", email.path, "${db.name}.public.customers"),
            ).assertFailed("BAD_REQUEST", "two tables or two columns")

            assertEquals(emptyList(), admin.suggestionsOf(agent, db))
        }
    }

    @Test
    fun `a rejected suggestion comes back as refused, with the path, the fact and the reason a person gave`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val classification = admin.addClassification()
        writer { agent ->
            agent.annotate(
                annotation(email.path, "description" to "Not quite right", "addClassifications" to listOf(classification.key)),
            )
            val waiting = admin.suggestionsOf(agent, db)
            admin.rejectAll(waiting.filter { it.kind == SuggestionKind.DESCRIPTION }.map { it.id }, "It is the login name, not the address")
            admin.rejectAll(waiting.filter { it.kind == SuggestionKind.CLASSIFICATION }.map { it.id }, null)

            val again = agent.annotate(
                annotation(email.path, "description" to "Not quite right", "addClassifications" to listOf(classification.key)),
            )
            assertEquals(listOf(0, 0, 0, 0, 0), again.counts(), "nothing is stored a second time")
            val refused = again.refused().associateBy { it["fact"]!!.jsonPrimitive.content }
            assertEquals(setOf("description", "classification:${classification.key}"), refused.keys)
            val description = refused.getValue("description")
            assertEquals(email.path, description["path"]!!.jsonPrimitive.content)
            assertEquals("SET", description["action"]!!.jsonPrimitive.content)
            assertEquals("It is the login name, not the address", description["reason"]!!.jsonPrimitive.content)
            assertTrue(description["rejectedAt"]!!.jsonPrimitive.long > 0)
            val mark = refused.getValue("classification:${classification.key}")
            assertEquals("ADD", mark["action"]!!.jsonPrimitive.content)
            assertNull(mark["reason"], "no reason given: no member, never a null")

            val reworded = agent.annotate(annotation(email.path, "description" to "The address people sign in with"))
            assertEquals(listOf(1, 0, 0, 0, 1), reworded.counts())
            assertEquals(emptyList(), reworded.refused())

            writer { other ->
                val asked = other.annotate(annotation(email.path, "description" to "Not quite right"))
                assertEquals(1, asked.refused().size, "what a person rejected is refused for every key")
            }
        }
    }

    @Test
    fun `a write key suggests links, and one the database declares is unchanged and never fails the call`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val source = assets.getValue("${db.name}.public.order_totals.total")
        val target = assets.getValue("${db.name}.public.orders.total")
        writer { agent ->
            val outcome = agent.link(
                link("DERIVED_FROM", source.path, target.path, "transformation" to "AGGREGATED", "note" to "sum per customer"),
                link("DUPLICATES", "${db.name}.public.customers.email", "${db.name}.public.customers.name"),
                link("REFERENCES", "${db.name}.public.orders.customer_id", "${db.name}.public.customers.id"),
            )

            assertFalse(outcome.isError, outcome.message)
            assertEquals("suggested", outcome.text("mode"))
            assertEquals(listOf(2, 0, 1, 0, 2), outcome.counts(), "the foreign key is the database's: nothing to suggest")
            assertEquals(emptyList(), admin.linksOf(source.id).filter { it.provenance != LinkProvenance.DATABASE })
            assertEquals(emptyList(), admin.assetEvents(source.id))
            val waiting = admin.suggestionsOf(agent, db)
            assertEquals(setOf(LinkKind.DERIVED_FROM, LinkKind.DUPLICATES), waiting.map { it.linkKind }.toSet())
            assertEquals(2, waiting.size)

            assertEquals(listOf(0, 2, 0, 0, 2), agent.link(
                link("DERIVED_FROM", source.path, target.path, "transformation" to "AGGREGATED", "note" to "sum per customer"),
                link("DUPLICATES", "${db.name}.public.customers.name", "${db.name}.public.customers.email"),
            ).counts(), "a repeat, DUPLICATES with its ends the other way round included")
        }
    }

    @Test
    fun `remove_link of a write key is a suggestion and the link stays, refusals as for a direct removal`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val email = assets.getValue("${db.name}.public.customers.email")
        val byPerson = admin.addLink(LinkKind.DUPLICATES, email.id, assets.getValue("${db.name}.public.customers.name").id)
        val declared = admin.linksOf(assets.getValue("${db.name}.public.orders").id).first { it.provenance == LinkProvenance.DATABASE }
        writer { agent ->
            val outcome = agent.call("remove_link", args("linkId" to byPerson.id.toInt()))
            assertFalse(outcome.isError, outcome.message)
            assertEquals("suggested", outcome.text("mode"))
            assertEquals(listOf(1, 0, 0, 0, 1), outcome.counts())
            assertNull(outcome.data["removed"])
            assertEquals(HttpStatusCode.OK, admin.get("/api/v1/links/${byPerson.id}").status, "the link stays until a person approves")
            val waiting = admin.suggestionsOf(agent, db).single()
            assertEquals(SuggestionAction.REMOVE, waiting.action)
            assertEquals(byPerson.id, waiting.linkId)
            assertEquals(listOf(0, 1, 0, 0, 1), agent.call("remove_link", args("linkId" to byPerson.id.toInt())).counts())

            agent.call("remove_link", args("linkId" to declared.id.toInt())).assertFailed("CONFLICT", "comes from the database")
            agent.call("remove_link", args("linkId" to 2_000_000_000)).assertFailed("NOT_FOUND", "Link not found")
            agent.call("remove_link").assertFailed("BAD_REQUEST", "linkId is required")
            assertEquals(1, admin.suggestionsOf(agent, db).size)
        }
    }

    @Test
    fun `a removal a person rejected is refused with the fact, the reason and the path of one end`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val email = assets.getValue("${db.name}.public.customers.email")
        val name = assets.getValue("${db.name}.public.customers.name")
        val byPerson = admin.addLink(LinkKind.DUPLICATES, email.id, name.id)
        writer { agent ->
            agent.call("remove_link", args("linkId" to byPerson.id.toInt()))
            admin.rejectAll(listOf(admin.suggestionsOf(agent, db).single().id), "They do hold the same data")

            val again = agent.call("remove_link", args("linkId" to byPerson.id.toInt()))
            assertEquals(listOf(0, 0, 0, 0, 0), again.counts())
            val refused = again.refused().single()
            assertEquals("unlink:${byPerson.id}", refused["fact"]!!.jsonPrimitive.content)
            assertEquals("REMOVE", refused["action"]!!.jsonPrimitive.content)
            assertEquals("They do hold the same data", refused["reason"]!!.jsonPrimitive.content)
            assertTrue(refused["path"]!!.jsonPrimitive.content in setOf(email.path, name.path))
        }
    }

    @Test
    fun `a key may have 2000 suggestions waiting, and a call that would leave more is refused whole`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        writer { agent ->
            executeSql(
                """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, status, created_at)
                   SELECT ${agent.clientId}, ${agent.serviceUserId}, ${email.id}, '${email.path}', 'CLASSIFICATION', 'ADD',
                          'classification:' || (900000000 + n), 'PENDING', 1
                     FROM generate_series(1, 2000) AS n""",
            )
            agent.annotate(annotation(email.path, "description" to "One too many")).assertFailed("CONFLICT", "at most 2000")
            agent.link(link("DUPLICATES", email.path, name.path)).assertFailed("CONFLICT", "at most 2000")
            assertEquals(emptyList(), admin.suggestionsOf(agent, db).filter { it.kind != SuggestionKind.CLASSIFICATION })
            val descriptions = admin.get("/api/v1/suggestions?databaseId=${db.id}&clientId=${agent.clientId}&kind=DESCRIPTION")
            assertEquals(0, descriptions.body<SuggestionPage>().total.toInt())
        }
    }

    @Test
    fun `a write key imports and creates databases at once, and the import is no suggestion`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val name = freshName("redis")
        writer { agent ->
            val keyPattern = mapOf(
                "name" to "default",
                "tables" to listOf(
                    mapOf("name" to "session:{id}", "columns" to listOf(mapOf("name" to "user", "dataType" to "string"))),
                ),
            )
            val outcome = agent.call("import_schema", args("database" to name, "engine" to "REDIS", "schemas" to listOf(keyPattern)))
            assertFalse(outcome.isError, outcome.message)
            assertEquals("SUCCEEDED", outcome.text("status"))
            val created = admin.get("/api/v1/databases?q=$name").body<DatabasePage>().items.single { it.name == name }
            assertEquals(1, created.counts.tables, "the document is in the catalog now, not waiting")
            assertEquals(emptyList(), admin.suggestionsOf(agent, created))
        }
    }

    @Test
    fun `a trusted key's entries apply at once and make no suggestion`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val outcome = agent.annotate(annotation(email.path, "description" to "At once"))
            assertEquals("applied", outcome.text("mode"))
            assertEquals(1, outcome.int("changed"))
            assertNull(outcome.data["suggested"])
            assertEquals("At once", admin.assetDetail(email.id).asset.description)
            assertEquals("applied", agent.link(link("DUPLICATES", email.path, name.path)).text("mode"))
            assertEquals(1, admin.linksOf(email.id).count { it.provenance == LinkProvenance.AGENT })
            assertEquals(emptyList(), admin.suggestionsOf(agent, db))
            for (status in SuggestionStatus.entries) assertEquals(emptyList(), admin.suggestionsOf(agent, db, status))
        }
    }

    @Test
    fun `a key that suggests and a key that applies are both refused a text that hides characters, and neither text is in the answer`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val hidden = "plainwords\u202Emore"
            val persian = "می\u200Cخواهم"
            for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
                withMcpAgent(scope) { agent ->
                    val description = agent.annotate(annotation(email.path, "description" to hidden))
                    description.assertFailed("BAD_REQUEST", "description", "U+202E")
                    assertFalse("plainwords" in description.message, description.message)
                    agent.annotate(annotation(email.path, "originNote" to "note\u200B"))
                        .assertFailed("BAD_REQUEST", "originNote", "U+200B")
                    agent.link(link("DUPLICATES", email.path, name.path, "note" to "x${String(Character.toChars(0xE0041))}"))
                        .assertFailed("BAD_REQUEST", "note", "U+E0041")
                    // Nothing of a refused call is stored or applied, and the allowed joiner passes in both.
                    assertEquals(emptyList(), admin.linksOf(email.id))
                    assertNull(admin.assetDetail(email.id).asset.description)
                    assertFalse(agent.annotate(annotation(email.path, "description" to persian)).isError)
                    admin.annotateAsset(email, description = null)
                }
            }
        }

    @Test
    fun `the message says only what is true of the call, whether things wait, needed nothing, were refused or were taken back`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val waits = "wait for a person to approve"
            val refusal = "do not send the same again"
            writer { agent ->
                // Nothing to store because the catalog says it: nothing waits, and the message does not say that it does.
                admin.annotateAsset(name, "Said already")
                val said = agent.annotate(annotation(name.path, "description" to "Said already"))
                assertEquals(listOf(0, 0, 1, 0, 0), said.counts())
                assertContains(said.message("message"), "Nothing new was stored")
                assertContains(said.message("message"), "the catalog already says it")
                assertFalse(waits in said.message("message"), said.message("message"))

                // Nothing new because the key's own suggestion is the same: it does wait.
                agent.annotate(annotation(email.path, "description" to "Mine"))
                val again = agent.annotate(annotation(email.path, "description" to "Mine"))
                assertEquals(listOf(0, 1, 0, 0, 1), again.counts())
                assertContains(again.message("message"), "Nothing new was stored")
                assertContains(again.message("message"), "1 of your suggestions $waits")
                assertFalse("already says" in again.message("message"), again.message("message"))

                // Only refusals: nothing waits because of this call.
                admin.rejectAll(admin.suggestionsOf(agent, db).map { it.id }, "No")
                val refused = agent.annotate(annotation(email.path, "description" to "Mine"))
                assertEquals(listOf(0, 0, 0, 0, 0), refused.counts())
                assertEquals(1, refused.refused().size)
                assertContains(refused.message("message"), refusal)
                assertFalse(waits in refused.message("message"), refused.message("message"))

                // Only taken back: the catalog says it now.
                agent.annotate(annotation(total.path, "description" to "Sum"))
                admin.annotateAsset(total, "Sum")
                val taken = agent.annotate(annotation(total.path, "description" to "Sum"))
                assertEquals(listOf(0, 0, 0, 1, 0), taken.counts())
                assertContains(taken.message("message"), "Taken back")
                assertFalse(waits in taken.message("message"), taken.message("message"))

                // A mix: one stored, one the catalog says, one refused.
                val mix = agent.annotate(
                    annotation(email.path, "description" to "Mine"),
                    annotation(name.path, "description" to "Said already"),
                    annotation(total.path, "description" to "Other sum"),
                )
                assertEquals(listOf(1, 0, 1, 0, 1), mix.counts())
                assertEquals(1, mix.refused().size)
                for (part in listOf("1 of your suggestions $waits", "the catalog already says it", refusal)) {
                    assertContains(mix.message("message"), part)
                }
                assertFalse("Nothing new" in mix.message("message"), mix.message("message"))
            }
        }

    @Test
    fun `the same edge twice in one call is stored once for a write key and added once for a trusted key, the first wins`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
            val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val twice = arrayOf(
                link("DERIVED_FROM", source.path, target.path, "note" to "first"),
                link("DERIVED_FROM", source.path, target.path, "note" to "second"),
            )
            writer { agent ->
                val outcome = agent.link(*twice)
                assertEquals(listOf(1, 0, 0, 0, 1), outcome.counts())
                assertEquals("first", admin.suggestionsOf(agent, db).single().text)
            }
            withMcpAgent(IntegrationScope.TRUSTED) { agent ->
                val outcome = agent.link(*twice)
                assertEquals(1, outcome.int("added"))
                assertEquals(1, outcome.int("alreadyThere"))
                assertEquals(
                    listOf("first"),
                    admin.linksOf(source.id).filter { it.provenance == LinkProvenance.AGENT }.map { it.note },
                )
            }
        }

    @Test
    fun `remove_link of a link whose end left its database is a BAD_REQUEST that names the end, for a write key`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val made = admin.addLink(LinkKind.DERIVED_FROM, source.id, target.id)
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)
        writer { agent ->
            val outcome = agent.call("remove_link", args("linkId" to made.id.toInt()))
            outcome.assertFailed("BAD_REQUEST", "${source.path} is no longer in its database")
            assertFalse("Asset" in outcome.message, outcome.message)
            assertEquals(emptyList(), admin.suggestionsOf(agent, db))
        }
    }

    // --- withdraw_suggestions ------------------------------------------------------------------------------------------

    @Test
    fun `a key takes back two of its three waiting suggestions, and they are gone from its list, the person's and the counts`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val before = admin.assetDetail(email.id).asset
            writer { agent ->
                agent.annotate(
                    annotation(email.path, "description" to "Wrong", "origin" to "CALCULATED", "originNote" to "right"),
                )
                val waiting = admin.suggestionsOf(agent, db).associateBy { it.kind }
                val gone = listOf(SuggestionKind.ORIGIN, SuggestionKind.DESCRIPTION).map { waiting.getValue(it).id }
                val kept = waiting.getValue(SuggestionKind.ORIGIN_NOTE).id
                assertEquals(3, admin.waitingAbout(email.id))

                withAuditCapture { capture ->
                    val outcome = agent.withdraw(gone)

                    assertFalse(outcome.isError, outcome.message)
                    assertEquals(listOf(2, 1, 2_000), listOf("withdrawn", "pending", "limit").map(outcome::int))
                    assertEquals(emptyList(), outcome.notWaiting())
                    assertEquals("Taken back: 2. Your suggestions still waiting for a person: 1.", outcome.text("message"))
                    fun ours(logged: ch.qos.logback.classic.spi.ILoggingEvent) =
                        logged.message == "suggestion.withdrawn" && logged.hasKeyValue("clientId", agent.clientId.toLong())
                    assertNotNull(capture.awaitEvent(::ours))
                    val event = capture.events.single(::ours)
                    assertTrue(event.hasKeyValue("withdrawn", 2) && event.hasKeyValue("byUserId", agent.serviceUserId.toLong()))
                    assertTrue(event.hasKeyValue("suggestionIds", gone.sorted().joinToString(",")))
                }

                assertEquals(listOf(kept), admin.suggestionsOf(agent, db).map { it.id })
                assertEquals(listOf(kept), agent.call("list_suggestions").items.map { it["id"]!!.jsonPrimitive.content.toUInt() })
                for (status in SuggestionStatus.entries - SuggestionStatus.PENDING) {
                    assertEquals(emptyList(), admin.suggestionsOf(agent, db, status), "the rows are deleted, not closed")
                }
                assertEquals(1, admin.waitingAbout(email.id))
                assertEquals(before.revision, admin.assetDetail(email.id).asset.revision)
                assertEquals(emptyList(), admin.assetEvents(email.id), "a suggestion never had history, and its end has none")
            }
        }

    @Test
    fun `another key's, an approved, a rejected and an unknown id are all left and answered alike, and nothing changes`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
            val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
            writer { other ->
                other.annotate(annotation(email.path, "description" to "Theirs"))
                val theirs = admin.suggestionsOf(other, db).single().id
                writer { agent ->
                    agent.annotate(annotation(name.path, "description" to "Approved"), annotation(total.path, "description" to "Rejected"))
                    val waiting = admin.suggestionsOf(agent, db).associate { it.text to it.id }
                    val approved = waiting.getValue("Approved")
                    val rejected = waiting.getValue("Rejected")
                    val approval = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(approved)))
                    assertEquals(HttpStatusCode.OK, approval.status, approval.bodyAsText())
                    admin.rejectAll(listOf(rejected), "No")
                    val ids = listOf(rejected, theirs, 2_000_000_000u, approved)

                    withAuditCapture { capture ->
                        val outcome = agent.withdraw(ids + theirs)

                        assertFalse(outcome.isError, outcome.message)
                        assertEquals(0, outcome.int("withdrawn"))
                        assertEquals(0, outcome.int("pending"))
                        assertEquals(ids, outcome.notWaiting(), "each id once, in the order sent")
                        assertEquals(
                            "Taken back: 0. Left as they were: 4; they are not waiting suggestions of yours, or are about a " +
                                "database this key does not see. Your suggestions still waiting for a person: 0.",
                            outcome.text("message"),
                        )
                        assertNotNull(
                            capture.awaitEvent {
                                it.message == "integration.mcp_call" && it.hasKeyValue("clientId", agent.clientId.toLong()) &&
                                    it.hasKeyValue("tool", "withdraw_suggestions") && it.hasKeyValue("ok", true)
                            },
                        )
                        assertFalse(
                            capture.events.any {
                                it.message == "suggestion.withdrawn" && it.hasKeyValue("clientId", agent.clientId.toLong())
                            },
                        )
                    }

                    assertEquals(listOf(theirs), admin.suggestionsOf(other, db).map { it.id })
                    assertEquals(listOf(approved), admin.suggestionsOf(agent, db, SuggestionStatus.APPROVED).map { it.id })
                    assertEquals(listOf(rejected), admin.suggestionsOf(agent, db, SuggestionStatus.REJECTED).map { it.id })
                    assertEquals("Approved", admin.assetDetail(name.id).asset.description)
                }
            }
        }

    @Test
    fun `what a person rejected stays refused after the key tried to take it back`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        writer { agent ->
            agent.annotate(annotation(email.path, "description" to "Not this"))
            val id = admin.suggestionsOf(agent, db).single().id
            admin.rejectAll(listOf(id), "It is not")

            assertEquals(listOf(id), agent.withdraw(listOf(id)).notWaiting())

            val again = agent.annotate(annotation(email.path, "description" to "Not this"))
            assertEquals(listOf(0, 0, 0, 0, 0), again.counts())
            assertEquals("It is not", again.refused().single()["reason"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `after a withdrawal the same fact is suggested again as a new row, with a new first date`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        writer { agent ->
            agent.annotate(annotation(email.path, "description" to "Again"))
            val first = admin.suggestionsOf(agent, db).single().id
            executeSql("UPDATE suggestions SET created_at = 1 WHERE id = $first")
            assertEquals(1, agent.withdraw(listOf(first)).int("withdrawn"))

            assertEquals(listOf(1, 0, 0, 0, 1), agent.annotate(annotation(email.path, "description" to "Again")).counts())
            val second = admin.suggestionsOf(agent, db).single()
            assertTrue(second.id != first)
            assertEquals(SuggestionCondition.OK, second.condition)
            assertTrue(second.createdAt > 1, "a new first date")
        }
    }

    @Test
    fun `a link suggestion between two databases is taken back and the graph no longer counts it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val other = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.orders")
        val target = admin.assetAt(other.id, "${other.name}.public.orders")
        suspend fun drawn() = admin
            .postJson("/api/v1/graph/suggested-links", SuggestedGraphLinksRequest(GraphLevel.TABLE, listOf(source.id, target.id)))
            .body<SuggestedGraphLinks>().lines.sumOf { it.count }
        writer { agent ->
            agent.link(link("DERIVED_FROM", source.path, target.path))
            val id = admin.suggestionsOf(agent, db).single().id
            assertEquals(1, drawn())

            val outcome = agent.withdraw(listOf(id))

            assertEquals(1, outcome.int("withdrawn"), outcome.message)
            assertEquals(0, drawn())
            assertEquals(0, admin.waitingAbout(target.id))
        }
    }

    @Test
    fun `a read key may not take back, and a trusted key has nothing to take back`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            withAuditCapture { capture ->
                agent.withdraw(listOf(1u)).assertFailed("FORBIDDEN", "read scope", "withdraw_suggestions", "write-scope key")
                assertNotNull(
                    capture.awaitEvent {
                        it.message == "integration.scope_denied" && it.hasKeyValue("tool", "withdraw_suggestions") &&
                            it.hasKeyValue("clientId", agent.clientId.toLong()) && it.hasKeyValue("needs", "write")
                    },
                )
            }
        }
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val outcome = agent.withdraw(listOf(2_000_000_000u))
            assertFalse(outcome.isError, outcome.message)
            assertEquals(0, outcome.int("withdrawn"))
            assertEquals(listOf(2_000_000_000u), outcome.notWaiting())
        }
    }

    @Test
    fun `withdraw_suggestions refuses what is not a list of ids`() = testApplication {
        enabled()
        writer { agent ->
            agent.call("withdraw_suggestions").assertFailed("BAD_REQUEST", "ids is required")
            agent.call("withdraw_suggestions", args("ids" to emptyList<Int>())).assertFailed("BAD_REQUEST", "between 1 and 100")
            agent.call("withdraw_suggestions", args("ids" to listOf("x"))).assertFailed("BAD_REQUEST", "ids items must be integers")
        }
    }
}
