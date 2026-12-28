package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionDecisionResponse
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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `update_links`: the correction of the note and the transformation of links people or agents entered, suggested by a `write` key
 * and applied by a `trusted` one. What a key reaches is in `McpLinkReachTest`; what an approval makes of the stored row is in
 * `SuggestionLinkChangeTest`.
 */
class McpLinkCorrectionTest {
    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

        fun path(path: String) = "${database.name}.public.$path"

        /** A link a person entered, by default lineage that says COPY and [OLD]. */
        suspend fun link(
            source: String = "order_totals.total",
            target: String = "orders.total",
            kind: LinkKind = LinkKind.DERIVED_FROM,
            note: String? = OLD,
            transformation: LinkTransformation? = LinkTransformation.COPY,
        ): LinkResponse {
            val request = LinkRequest(
                kind,
                asset(source).id,
                asset(target).id,
                transformation.takeIf { kind == LinkKind.DERIVED_FROM },
                note,
            )
            val response = admin.postJson("/api/v1/links", request)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            return response.body<LinkResponse>().also { settle() }
        }

        /** The links of the asset at [path] that the database declares. */
        suspend fun declared(path: String): LinkResponse =
            admin.get("/api/v1/assets/${asset(path).id}/links").body<LinkList>().items
                .single { it.provenance == LinkProvenance.DATABASE }

        suspend fun now(link: LinkResponse): LinkResponse = admin.get("/api/v1/links/${link.id}").body()

        suspend fun changes(link: LinkResponse) = listOf(link.source.id, link.target.id)
            .map { end -> admin.assetEvents(end).filter { it.type == AssetEventType.LINK_CHANGED } }

        suspend fun rows(agent: McpAgent, status: SuggestionStatus = SuggestionStatus.PENDING): List<SuggestionResponse> {
            val response = admin.get(
                "/api/v1/suggestions?databaseId=${database.id}&clientId=${agent.clientId}&status=$status&sort=id&pageSize=100",
            )
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<SuggestionPage>().items
        }

        /** A person's bulk approval of the suggestion [id]. */
        suspend fun approve(id: UInt): SuggestionDecisionResponse {
            val response = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(id)))
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun delete(link: LinkResponse) {
            val response = admin.delete("/api/v1/links/${link.id}")
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
        }

        suspend fun edit(link: LinkResponse, note: String?, transformation: LinkTransformation? = link.transformation) {
            val response = admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(transformation, note))
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
        }
    }

    private suspend fun ApplicationTestBuilder.shop(): Shop {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        return Shop(admin, admin.shopDatabase())
    }

    private suspend fun ApplicationTestBuilder.writer(block: suspend (McpAgent) -> Unit) = withMcpAgent(IntegrationScope.WRITE, block)

    private suspend fun ApplicationTestBuilder.trusted(block: suspend (McpAgent) -> Unit) = withMcpAgent(IntegrationScope.TRUSTED, block)

    private fun change(link: LinkResponse, vararg fields: Pair<String, Any?>): Map<String, Any?> = change(link.id, *fields)

    private fun change(id: UInt, vararg fields: Pair<String, Any?>): Map<String, Any?> = mapOf("linkId" to id.toLong()) + fields

    private suspend fun McpAgent.update(vararg links: Map<String, Any?>) = call("update_links", mcpArgs("links" to links.toList()))

    private suspend fun McpAgent.remove(link: LinkResponse) = call("remove_link", mcpArgs("linkId" to link.id.toLong()))

    private suspend fun McpAgent.withdraw(vararg ids: UInt) = call("withdraw_suggestions", mcpArgs("ids" to ids.map { it.toInt() }))

    private fun McpOutcome.counts() = listOf("suggested", "alreadyWaiting", "unchanged", "withdrawn", "pending").map(::int)

    private fun McpOutcome.applied() = listOf("changed", "unchanged").map(::int)

    private fun McpOutcome.assertOk() = assertFalse(isError, "$code: $message")

    @Test
    fun `an unreadable call is a BAD_REQUEST before any link is looked for, and stores nothing`() = testApplication {
        val shop = shop()
        val link = shop.link()
        val good = change(link, "note" to "Better")
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withMcpAgent(scope) { agent ->
                agent.call("update_links").assertFailed("BAD_REQUEST", "links is required")
                agent.update().assertFailed("BAD_REQUEST", "between 1 and 100")
                agent.update(*Array(101) { good }).assertFailed("BAD_REQUEST", "between 1 and 100")
                agent.update(good, mapOf("note" to "x")).assertFailed("BAD_REQUEST", "links[1]")
                for (id in listOf(0L, -1L, 3_000_000_000L)) {
                    agent.update(mapOf("linkId" to id, "note" to "x")).assertFailed("BAD_REQUEST", "links[0]: linkId must be between")
                }
                agent.update(change(link, "note" to "x", "source" to "a.b")).assertFailed("BAD_REQUEST", "links[0]")
                agent.update(change(link, "transformation" to "COPIED")).assertFailed("BAD_REQUEST", "links[0].transformation")
                // Neither field: said of the call, also where the link is not there.
                for (neither in listOf(change(link), change(2_000_000_000u), change(link, "note" to null))) {
                    agent.update(good, neither).assertFailed("BAD_REQUEST", "links[1]: give transformation, note or both")
                }
                assertEquals(link, shop.now(link))
                assertEquals(emptyList(), shop.rows(agent))
            }
        }
    }

    @Test
    fun `the answers come in their order over the whole call, and one wrong item stores nothing`() = testApplication {
        val shop = shop()
        val good = shop.link()
        val reference = shop.link("order_totals.customer_id", "customers.id", LinkKind.REFERENCES)
        val inactive = shop.link("order_totals.customer_id", "orders.customer_id")
        val declared = shop.declared("orders.customer_id")
        val missing = 2_000_000_000u
        val hidden = "plainwords\u202Emore"
        // `orders.customer_id` leaves the database: the link that ends there is inactive.
        val orders = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filterNot { it.name == "customer_id" }, references = emptyList())
        shop.admin.importSchemas(shop.database.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, orders, ORDER_TOTALS_VIEW)))
        // The foreign key went with its column; that the view reads `orders` is still the database's word.
        val kept = shop.declared("order_totals")
        assertNotEquals(declared.id, kept.id)
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withMcpAgent(scope) { agent ->
                val first = change(good, "note" to "Better")
                // Every link is looked for before any is judged: not found first, then the database's, then what is said of it.
                agent.update(first, change(missing, "note" to hidden)).assertFailed("NOT_FOUND", "Link not found")
                agent.update(change(kept, "note" to "x"), change(missing, "note" to "x")).assertFailed("NOT_FOUND")
                agent.update(change(reference, "transformation" to "COPY"), change(kept, "note" to hidden))
                    .assertFailed("CONFLICT", "The link comes from the database")
                agent.update(first, change(reference, "transformation" to "COPY"))
                    .assertFailed("BAD_REQUEST", "transformation is only for DERIVED_FROM links")
                agent.update(first, change(inactive, "note" to hidden))
                    .assertFailed("BAD_REQUEST", "${shop.path("orders.customer_id")} is no longer in its database")
                agent.update(first, change(reference, "note" to hidden)).run {
                    assertFailed("BAD_REQUEST", "note", "U+202E")
                    assertFalse("plainwords" in message, message)
                }
                agent.update(first, change(reference, "note" to "y".repeat(2_001)))
                    .assertFailed("BAD_REQUEST", "note must be at most 2000 characters")
                // Clearing what a link of this kind cannot have changes nothing, and is no mistake.
                agent.update(change(reference, "transformation" to "")).assertOk()
                assertEquals(good, shop.now(good))
                assertEquals(emptyList(), shop.rows(agent))
                assertEquals(listOf(emptyList(), emptyList()), shop.changes(good))
            }
        }
    }

    @Test
    fun `no correction is stored of a database's link, nor with a transformation on a link that is not lineage`() = testApplication {
        val shop = shop()
        val reference = shop.link("order_totals.customer_id", "customers.id", LinkKind.REFERENCES)
        val duplicate = shop.link("order_totals.total", "orders.total", LinkKind.DUPLICATES)
        val declared = listOf(shop.declared("orders.customer_id"), shop.declared("order_totals"))
        writer { agent ->
            // Either would be a row that no approval can write, and that would fail every bulk approval it is part of.
            for (link in declared) {
                for (fields in listOf("note" to "Mine", "note" to "", "transformation" to "")) {
                    agent.update(change(link, fields)).assertFailed("CONFLICT", "The link comes from the database")
                }
            }
            for (link in listOf(reference, duplicate)) {
                for (transformation in LinkTransformation.entries) {
                    agent.update(change(link, "note" to "Mine", "transformation" to transformation.name))
                        .assertFailed("BAD_REQUEST", "transformation is only for DERIVED_FROM links")
                }
            }
            assertEquals(emptyList(), shop.rows(agent))
            // The note of such a link is corrected like any other, and its row has no transformation.
            agent.update(change(reference, "note" to "Mine"), change(duplicate, "note" to "Mine", "transformation" to "")).assertOk()
            assertEquals(listOf<LinkTransformation?>(null, null), shop.rows(agent).map { it.transformation })
        }
    }

    @Test
    fun `a write key's correction waits with the whole state the link would have, and nothing of the link changes`() = testApplication {
        val shop = shop()
        val link = shop.link()
        val other = shop.link("order_totals.customer_id", "orders.customer_id")
        val third = shop.link("orders.total", "customers.id", note = "Third")
        val revision = shop.admin.revision(link.source.id)
        val canary = "canary-${UUID.randomUUID()}"
        val root = LogCapture("ROOT")
        try {
            writer { agent ->
                withAuditCapture { audit ->
                    val outcome = agent.update(
                        change(link, "note" to "  $canary  "),
                        change(other, "transformation" to "AGGREGATED"),
                        change(third, "note" to "", "transformation" to ""),
                    )

                    outcome.assertOk()
                    assertEquals("suggested", outcome.text("mode"))
                    assertEquals(listOf(3, 0, 0, 0, 3), outcome.counts())
                    assertEquals(2_000, outcome.int("limit"))
                    assertEquals(0, outcome.data["refused"]!!.jsonArray.size)
                    assertContains(outcome.text("message").orEmpty(), "3 of your suggestions wait for a person to approve them")
                    assertNull(outcome.data["changed"])
                    val rows = shop.rows(agent).associateBy { it.linkId }
                    // What is left out is the link's own, what is empty is cleared.
                    assertEquals(
                        listOf(
                            canary to LinkTransformation.COPY,
                            OLD to LinkTransformation.AGGREGATED,
                            null to null,
                        ),
                        listOf(link, other, third).map { rows.getValue(it.id).text to rows.getValue(it.id).transformation },
                    )
                    assertEquals(setOf(SuggestionAction.CHANGE), rows.values.map { it.action }.toSet())
                    assertEquals(setOf<SuggestionCondition?>(SuggestionCondition.OK), rows.values.map { it.condition }.toSet())
                    for (before in listOf(link, other, third)) assertEquals(before, shop.now(before))
                    assertEquals(revision, shop.admin.revision(link.source.id))
                    assertEquals(listOf(emptyList(), emptyList()), shop.changes(link))

                    assertNotNull(audit.awaitEvent { it.message == "suggestion.created" && it.byAgent(agent) })
                    val created = audit.events.single { it.message == "suggestion.created" && it.byAgent(agent) }
                    assertTrue(created.hasKeyValue("suggested", 3) && created.hasKeyValue("withdrawn", 0))
                    assertFalse(audit.events.any { it.message == "link.updated" && it.byAgent(agent) })
                    assertFalse(audit.events.any { event -> canary in event.fields() })
                }
            }
            assertFalse(canary in root.text(), "no note in a log")
        } finally {
            root.detach()
        }
    }

    @Test
    fun `a repeat waits already, other words replace the row, and what the link says takes it back`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            val same = agent.update(change(link, "note" to OLD, "transformation" to "COPY"))
            assertEquals(listOf(0, 0, 1, 0, 0), same.counts())
            assertContains(same.text("message").orEmpty(), "the catalog already says it")

            assertEquals(listOf(1, 0, 0, 0, 1), agent.update(change(link, "note" to "Better")).counts())
            val first = shop.rows(agent).single()
            assertEquals(listOf(0, 1, 0, 0, 1), agent.update(change(link, "note" to "Better")).counts())
            assertEquals(first.id, shop.rows(agent).single().id, "the same row, not a new one")

            settle()
            assertEquals(listOf(1, 0, 0, 0, 1), agent.update(change(link, "note" to "Better still")).counts())
            val second = shop.rows(agent).single()
            assertNotEquals(first.id, second.id)
            assertEquals(first.createdAt, second.createdAt, "a correction keeps when the fact was first suggested")

            val back = agent.update(change(link, "note" to OLD))
            assertEquals(listOf(0, 0, 0, 1, 0), back.counts())
            assertContains(back.text("message").orEmpty(), "Taken back")
            assertEquals(emptyList(), shop.rows(agent))
        }
    }

    @Test
    fun `a replacement after a hand edit is changed since, and one sent after a withdrawal is not`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            agent.update(change(link, "note" to "Better")).assertOk()
            settle()
            shop.edit(link, "Edited by hand")
            settle()

            agent.update(change(link, "note" to "Better still")).assertOk()
            val replaced = shop.rows(agent).single()
            assertEquals(SuggestionCondition.CHANGED_SINCE, replaced.condition)

            // The way the tool's text names: take it back, then send it again.
            assertEquals(1, agent.withdraw(replaced.id).int("withdrawn"))
            agent.update(change(link, "note" to "Better still")).assertOk()
            assertEquals(SuggestionCondition.OK, shop.rows(agent).single().condition)
        }
    }

    @Test
    fun `a correction replaces the key's waiting removal of the link, and a removal its waiting correction`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            assertEquals(listOf(1, 0, 0, 0, 1), agent.remove(link).counts())
            val removal = shop.rows(agent).single()
            settle()

            assertEquals(listOf(1, 0, 0, 0, 1), agent.update(change(link, "note" to "Better")).counts())
            val correction = shop.rows(agent).single()
            assertEquals(SuggestionAction.CHANGE, correction.action)
            assertEquals(removal.createdAt, correction.createdAt)

            assertEquals(listOf(1, 0, 0, 0, 1), agent.remove(link).counts())
            assertEquals(SuggestionAction.REMOVE, shop.rows(agent).single().action)

            // A correction that says what the link says is a fact the catalog has: the waiting removal is taken back.
            assertEquals(listOf(0, 0, 0, 1, 0), agent.update(change(link, "note" to OLD)).counts())
            assertEquals(emptyList(), shop.rows(agent))
        }
    }

    @Test
    fun `the same link twice in one call counts once, and the first is what counts`() = testApplication {
        val shop = shop()
        val link = shop.link()
        val twice = arrayOf(change(link, "note" to "first"), change(link, "note" to "second", "transformation" to "TRANSFORMED"))
        writer { agent ->
            assertEquals(listOf(1, 0, 0, 0, 1), agent.update(*twice).counts())
            val row = shop.rows(agent).single()
            assertEquals("first" to LinkTransformation.COPY, row.text to row.transformation)
        }
        trusted { agent ->
            assertEquals(listOf(1, 0), agent.update(*twice).applied())
            val now = shop.now(link)
            assertEquals("first" to LinkTransformation.COPY, now.note to now.transformation)
        }
    }

    @Test
    fun `what a person rejected is refused for the same words and transformation, and other words are not`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            agent.update(change(link, "note" to "Sum of the lines")).assertOk()
            val rejected = shop.admin.postJson(
                "/api/v1/suggestions/reject",
                SuggestionRejectRequest(listOf(shop.rows(agent).single().id), "It is not a sum"),
            )
            assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())

            val again = agent.update(change(link, "note" to "Sum   of the lines"))
            assertEquals(listOf(0, 0, 0, 0, 0), again.counts())
            val refused = again.data["refused"]!!.jsonArray.single().jsonObject
            assertEquals(
                listOf(link.source.path, "change:${link.id}", "CHANGE", "It is not a sum"),
                listOf("path", "fact", "action", "reason").map { refused[it]!!.jsonPrimitive.content },
            )
            assertContains(again.text("message").orEmpty(), "a person rejected the same before")
            assertEquals(emptyList(), shop.rows(agent))

            val otherWay = agent.update(change(link, "note" to "Sum of the lines", "transformation" to "AGGREGATED"))
            assertEquals(listOf(1, 0, 0, 0, 1), otherWay.counts())
            assertEquals(listOf(1, 0, 0, 0, 1), agent.update(change(link, "note" to "The total of the order")).counts())
        }
    }

    @Test
    fun `a suggested correction is read back by its key, and a person's approval edits the link in place`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            agent.update(change(link, "note" to "Better", "transformation" to "TRANSFORMED")).assertOk()

            val own = agent.call("list_suggestions").items.single()
            assertEquals(
                listOf("change:${link.id}", "CHANGE", "Better", "TRANSFORMED", "OK", link.source.path),
                listOf("fact", "action", "text", "transformation", "condition", "path").map { own[it]!!.jsonPrimitive.content },
            )
            val about = agent.call("get_asset", mcpArgs("path" to link.source.path)).data
            assertEquals("change:${link.id}", about.entries("suggestions").single()["fact"]!!.jsonPrimitive.content)
            val shown = about.entries("links").single { it["linkId"]!!.jsonPrimitive.content == link.id.toString() }
            assertEquals(OLD, shown["note"]!!.jsonPrimitive.content, "nothing waiting is merged in")

            val approved = shop.admin.postJson(
                "/api/v1/suggestions/approve",
                SuggestionApproveRequest(listOf(shop.rows(agent).single().id)),
            )
            assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
            assertEquals(1, approved.body<SuggestionDecisionResponse>().decided)

            assertEquals(link.copy(note = "Better", transformation = LinkTransformation.TRANSFORMED), shop.now(link))
            for (changes in shop.changes(link)) assertEquals(agent.name, changes.single().params["suggestedBy"])
            val listed = agent.call("list_links", mcpArgs("within" to link.source.path)).items.single()
            assertEquals("Better", listed["note"]!!.jsonPrimitive.content)
            // What the link says now is a fact of the catalog: a rerun stores nothing.
            val rerun = agent.update(change(link, "note" to "Better", "transformation" to "TRANSFORMED"))
            assertEquals(listOf(0, 0, 1, 0, 0), rerun.counts())
        }
    }

    @Test
    fun `a trusted key's corrections apply at once, as a person's edit, and only what changed is audited`() = testApplication {
        val shop = shop()
        val link = shop.link()
        val other = shop.link("order_totals.customer_id", "orders.customer_id")
        val canary = "canary-${UUID.randomUUID()}"
        val root = LogCapture("ROOT")
        try {
            trusted { agent ->
                withAuditCapture { audit ->
                    val outcome = agent.update(
                        change(link, "note" to canary),
                        change(other, "note" to OLD, "transformation" to "COPY"),
                    )

                    outcome.assertOk()
                    assertEquals("applied", outcome.text("mode"))
                    assertEquals(listOf(1, 1), outcome.applied())
                    assertNull(outcome.data["suggested"])
                    // Id, provenance, author and creation time stay; what was left out too.
                    assertEquals(link.copy(note = canary), shop.now(link))
                    assertEquals(other, shop.now(other))
                    val changes = shop.changes(link)
                    assertEquals(List(2) { listOf(agent.serviceUserId) }, changes.map { side -> side.map { it.userId } })
                    assertEquals(listOf("OUT", "IN"), changes.map { it.single().params["direction"] })
                    assertEquals(emptyList(), shop.rows(agent))

                    assertNotNull(audit.awaitEvent { it.message == "link.updated" && it.byAgent(agent) })
                    val updated = audit.events.filter { it.message == "link.updated" && it.byAgent(agent) }
                    assertEquals(1, updated.size)
                    assertTrue(updated.single().hasKeyValue("linkId", link.id.toLong()))
                    assertFalse(audit.events.any { it.message == "suggestion.created" && it.byAgent(agent) })
                    assertFalse(audit.events.any { event -> canary in event.fields() })

                    val cleared = agent.update(change(link, "note" to "  ", "transformation" to ""))
                    assertEquals(listOf(1, 0), cleared.applied())
                    assertEquals(link.copy(note = null, transformation = null), shop.now(link))
                }
            }
            assertFalse(canary in root.text(), "no note in a log")
        } finally {
            root.detach()
        }
    }

    @Test
    fun `corrections count towards the 2000 a key may have waiting, after everything else is judged`() = testApplication {
        val shop = shop()
        val link = shop.link()
        val other = shop.link("order_totals.customer_id", "orders.customer_id")
        val email = shop.asset("customers.email")
        writer { agent ->
            agent.update(change(link, "note" to "Mine")).assertOk()
            executeSql(
                """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, status, created_at)
                   SELECT ${agent.clientId}, ${agent.serviceUserId}, ${email.id}, '${email.path}', 'CLASSIFICATION', 'ADD',
                          'classification:' || (900000000 + n), 'PENDING', 1
                     FROM generate_series(1, 1999) AS n""",
            )
            // A replacement adds nothing to what waits.
            assertEquals(listOf(1, 0, 0, 0, 2_000), agent.update(change(link, "note" to "Mine, reworded")).counts())
            agent.update(change(other, "note" to "One too many")).assertFailed("CONFLICT", "at most 2000")
            agent.update(change(other, "note" to "x\u200B")).assertFailed("BAD_REQUEST", "U+200B")
        }
    }

    // --- Held interleavings --------------------------------------------------------------------------------------------------

    @Test
    fun `an edit made while a correction is being stored counts as a change since, so approving cannot undo it`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            // The call has read the link and waits for the key's lock.
            val held = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.suggestions'), ${agent.clientId})")
            try {
                coroutineScope {
                    val call = async { agent.update(change(link, "note" to "Better")) }
                    awaitBlockedBy(held.pid)
                    shop.edit(link, OLD, LinkTransformation.AGGREGATED)
                    held.release()
                    call.await().assertOk()
                }
            } finally {
                held.release()
            }
            val row = shop.rows(agent).single()
            assertEquals(LinkTransformation.COPY, row.transformation, "what the link said when the call read it")
            assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
        }
    }

    @Test
    fun `a link deleted while the call waits for its database is not found`() = testApplication {
        val shop = shop()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val link = shop.link()
            withMcpAgent(scope) { agent ->
                val held = holdLocks("SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val call = async { agent.update(change(link, "note" to "Better")) }
                        awaitBlockedBy(held.pid)
                        held.commitAfter("DELETE FROM asset_links WHERE id = ${link.id}")
                        call.await().assertFailed("NOT_FOUND", "Link not found")
                    }
                } finally {
                    held.release()
                }
                assertEquals(emptyList(), shop.rows(agent))
            }
        }
    }

    @Test
    fun `a trusted key's correction keeps what the link says under the lock, not what it said before`() = testApplication {
        val shop = shop()
        val link = shop.link()
        trusted { agent ->
            val held = holdLocks("SELECT id FROM asset_links WHERE id = ${link.id} FOR UPDATE")
            try {
                coroutineScope {
                    val call = async { agent.update(change(link, "note" to "Better")) }
                    awaitBlockedBy(held.pid)
                    held.commitAfter("UPDATE asset_links SET transformation = 'AGGREGATED' WHERE id = ${link.id}")
                    assertEquals(listOf(1, 0), call.await().applied())
                }
            } finally {
                held.release()
            }
            val now = shop.now(link)
            assertEquals("Better" to LinkTransformation.AGGREGATED, now.note to now.transformation)
        }
    }

    @Test
    fun `a trusted key's corrections lock their link rows in id order, whatever the order of the call`() = testApplication {
        val shop = shop()
        val lower = shop.link()
        val higher = shop.link("order_totals.customer_id", "orders.customer_id")
        assertTrue(lower.id < higher.id)
        trusted { agent ->
            val held = holdLocks("SELECT id FROM asset_links WHERE id = ${lower.id} FOR UPDATE")
            try {
                coroutineScope {
                    val call = async { agent.update(change(higher, "note" to "b"), change(lower, "note" to "a")) }
                    awaitBlockedBy(held.pid)
                    // Queued at the lower id, the call holds nothing of the higher one.
                    holdLocks("SELECT id FROM asset_links WHERE id = ${higher.id} FOR UPDATE NOWAIT").release()
                    held.release()
                    assertEquals(listOf(2, 0), call.await().applied())
                }
            } finally {
                held.release()
            }
        }
    }

    @Test
    fun `an edit that is not committed yet when a correction is read counts as a change, so approving cannot undo it`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            writer { agent ->
                whileHeld(link.target.id, { shop.edit(link, OLD, LinkTransformation.AGGREGATED) }) {
                    agent.update(change(link, "note" to "Better")).assertOk()
                }
                val row = shop.rows(agent).single()
                assertEquals(0, shop.approve(row.id).decided)
                val now = shop.now(link)
                assertEquals(OLD to LinkTransformation.AGGREGATED, now.note to now.transformation, "the edit is not undone")
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(agent).single().condition)
            }
        }

    @Test
    fun `another key's correction that is being approved counts as a change, so approving the next one cannot undo it`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            writer { first ->
                writer { second ->
                    first.update(change(link, "transformation" to "AGGREGATED")).assertOk()
                    val earlier = shop.rows(first).single()
                    whileHeld(link.target.id, { assertEquals(1, shop.approve(earlier.id).decided) }) {
                        second.update(change(link, "note" to "Better")).assertOk()
                    }
                    val row = shop.rows(second).single()
                    assertEquals(0, shop.approve(row.id).decided)
                    val now = shop.now(link)
                    assertEquals(OLD to LinkTransformation.AGGREGATED, now.note to now.transformation, "nothing is undone")
                    assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(second).single().condition)
                }
            }
        }

    @Test
    fun `a correction is judged by what its link says, whatever the clock of whoever wrote the history said`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            agent.update(change(link, "note" to "Better")).assertOk()
            val row = shop.rows(agent).single()
            settle()
            shop.edit(link, OLD, LinkTransformation.AGGREGATED)
            // As an instance with a clock behind would have written it: the edit reads as older than the suggestion.
            executeSql("UPDATE asset_events SET created_at = ${row.createdAt - 1_000} WHERE event_type = 'LINK_CHANGED' " +
                "AND asset_id IN (${link.source.id}, ${link.target.id})")

            assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(agent).single().condition)
            assertEquals(0, shop.approve(row.id).decided)

            // Changed back, the link is what the correction saw.
            shop.edit(link, OLD, LinkTransformation.COPY)
            assertEquals(SuggestionCondition.OK, shop.rows(agent).single().condition)
        }
    }

    @Test
    fun `no note and an empty one are not the same to a waiting correction`() = testApplication {
        val shop = shop()
        val link = shop.link(note = null)
        writer { agent ->
            agent.update(change(link, "note" to "Better")).assertOk()
            executeSql("UPDATE asset_links SET note = '' WHERE id = ${link.id}")

            assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(agent).single().condition)
        }
    }

    @Test
    fun `a correction that replaces a waiting removal remembers the link as it reads it, not as the removal saw it`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            writer { agent ->
                agent.remove(link).assertOk()
                settle()
                shop.edit(link, "Edited by hand")

                agent.update(change(link, "note" to "Better")).assertOk()

                assertEquals(SuggestionCondition.OK, shop.rows(agent).single().condition)
            }
        }

    @Test
    fun `an edit that is not committed yet when a removal is suggested counts as a change, so approving cannot remove it`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            writer { agent ->
                whileHeld(link.target.id, { shop.edit(link, "Edited by hand") }) { agent.remove(link).assertOk() }

                val row = shop.rows(agent).single()
                assertEquals(0, shop.approve(row.id).decided)
                assertEquals("Edited by hand", shop.now(link).note, "the edited link is not removed")
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(agent).single().condition)
            }
        }

    @Test
    fun `a replacement made while the link said something else stays changed since, also once the link is changed back`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            val other = shop.link("order_totals.customer_id", "orders.customer_id")
            writer { agent ->
                suspend fun row(of: LinkResponse) = shop.rows(agent).single { it.linkId == of.id }
                // The replacement keeps the transformation of the one and the note of the other from a newer reading.
                agent.update(change(link, "note" to "Better"), change(other, "transformation" to "AGGREGATED")).assertOk()
                shop.edit(link, OLD, LinkTransformation.AGGREGATED)
                shop.edit(other, "By a person")
                agent.update(change(link, "note" to "Better still"), change(other, "transformation" to "TRANSFORMED")).assertOk()
                shop.edit(link, OLD, LinkTransformation.COPY)
                shop.edit(other, OLD)

                for (of in listOf(link, other)) {
                    assertEquals(SuggestionCondition.CHANGED_SINCE, row(of).condition)
                    assertEquals(0, shop.approve(row(of).id).decided)
                    assertEquals(OLD to LinkTransformation.COPY, shop.now(of).let { it.note to it.transformation })
                }

                // Taken back and sent again, it is a judgement of the link as it is.
                agent.withdraw(row(link).id).assertOk()
                agent.update(change(link, "note" to "Better still")).assertOk()
                assertEquals(SuggestionCondition.OK, row(link).condition)
                assertEquals(LinkTransformation.COPY, row(link).transformation)
            }
        }

    @Test
    fun `a removal stored without a hash is judged by the history alone`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            agent.remove(link).assertOk()
            // As 0.25.2 stored it.
            executeSql("UPDATE suggestions SET base_hash = NULL WHERE client_id = ${agent.clientId}")
            executeSql("UPDATE asset_links SET note = 'Changed past the history' WHERE id = ${link.id}")
            assertEquals(SuggestionCondition.OK, shop.rows(agent).single().condition)

            settle()
            shop.edit(link, "Edited by hand")

            assertEquals(SuggestionCondition.CHANGED_SINCE, shop.rows(agent).single().condition)
        }
    }

    @Test
    fun `an approval of the key's waiting correction and the call that replaces it wait for each other in either order`() =
        testApplication {
            val shop = shop()
            val link = shop.link()
            writer { agent ->
                agent.update(change(link, "note" to "First")).assertOk()
                val first = shop.rows(agent).single()
                // The call holds its waiting row, and the approval queues behind it.
                whileHeld(link.target.id, { agent.update(change(link, "note" to "Second")).assertOk() }) {
                    assertEquals(0, shop.approve(first.id).decided, "replaced while the approval waited")
                }
                val second = shop.rows(agent).single()
                // The approval holds the row and waits for the link, and the call queues behind it for the row.
                val held = holdLocks("SELECT id FROM asset_links WHERE id = ${link.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val approving = async(Dispatchers.IO) { shop.approve(second.id) }
                        awaitBlockedBy(held.pid)
                        val call = async(Dispatchers.IO) { agent.update(change(link, "note" to "Third")) }
                        awaitBlockedBehindWaiterOf(held.pid)
                        held.release()
                        assertEquals(1, approving.await().decided)
                        call.await().assertOk()
                    }
                } finally {
                    held.release()
                }
                assertEquals("Second", shop.now(link).note)
                assertEquals("Third", shop.rows(agent).single().text)
            }
        }

    @Test
    fun `an import and a deletion that meet a correction being stored end, and so does it`() = testApplication {
        val shop = shop()
        val link = shop.link()
        writer { agent ->
            // The import waits for the call's hold on the database.
            whileHeld(link.target.id, { agent.update(change(link, "note" to "Better")).assertOk() }) {
                shop.admin.importSchemas(shop.database.id, shopSchema())
            }
            assertEquals(SuggestionCondition.OK, shop.rows(agent).single().condition)
            // A deletion that is not committed yet: the call reads the link as it was, and the row then says it is gone.
            whileHeld(link.target.id, { shop.delete(link) }) { agent.update(change(link, "note" to "Still better")).assertOk() }
            assertEquals(SuggestionCondition.LINK_GONE, shop.rows(agent).single().condition)
        }
    }

    /**
     * Runs [first] until it needs the row of the asset [assetId], which is held: an edit of a link stops after the history line of
     * the other end, a suggestion at its insert. Then starts [second], and lets both go once it waits too, for the held row or for
     * [first].
     */
    private suspend fun whileHeld(assetId: UInt, first: suspend () -> Unit, second: suspend () -> Unit) {
        val held = holdLocks("SELECT id FROM assets WHERE id = $assetId FOR UPDATE")
        try {
            coroutineScope {
                val one = async(Dispatchers.IO) { first() }
                awaitBlockedBy(held.pid)
                val two = async(Dispatchers.IO) { second() }
                awaitTwoWaiting(held.pid)
                held.release()
                one.await()
                two.await()
            }
        } finally {
            held.release()
        }
    }

    /** Waits until two backends wait for the holder [holderPid], directly or behind one that does. */
    private suspend fun awaitTwoWaiting(holderPid: Int) = withContext(Dispatchers.IO) {
        holdLocks().let { observer ->
            try {
                withTimeout(15_000) {
                    observer.connection.prepareStatement(
                        """WITH first AS (SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))
                           SELECT count(*) FROM pg_stat_activity w
                            WHERE ? = ANY(pg_blocking_pids(w.pid)) OR pg_blocking_pids(w.pid) && ARRAY(SELECT pid FROM first)""",
                    ).use { query ->
                        query.setInt(1, holderPid)
                        query.setInt(2, holderPid)
                        while (query.executeQuery().use { it.next(); it.getInt(1) } < 2) delay(25)
                    }
                }
            } finally {
                observer.release()
            }
        }
    }

    /** Runs [sql] in the holder's transaction and commits it, which lets go of its locks. */
    private suspend fun LockHolder.commitAfter(sql: String) = withContext(Dispatchers.IO) {
        connection.createStatement().use { it.executeUpdate(sql) }
        connection.commit()
    }

    private fun ch.qos.logback.classic.spi.ILoggingEvent.byAgent(agent: McpAgent) = hasKeyValue("clientId", agent.clientId.toLong())

    private fun ch.qos.logback.classic.spi.ILoggingEvent.fields() =
        formattedMessage + keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }

    private fun JsonObject.entries(name: String) = get(name)!!.jsonArray.map { it.jsonObject }

    private companion object {
        const val OLD = "Old words"
    }
}
