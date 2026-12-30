package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetEventResponse
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkRemoval
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionLinkSeen
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Suggested links: what an agent may suggest (a link to add or to remove, validated as a direct write), what each condition says
 * about one, how a person's approval enters the link (the approver's, USER, history on both ends naming the key), what rows of one
 * batch do among themselves, and that the locks of a link approval meet the writers around it in the order the persistence document
 * promises. Suggestions are made through the service and decided through the routes.
 */
class SuggestionLinkTest {
    private class Stored(
        val id: UInt,
        val status: String,
        val assetId: UInt,
        val targetId: UInt?,
        val subject: String,
        val action: String,
        val text: String?,
        val transformation: String?,
        val linkId: UInt?,
        val targetPath: String?,
        val edited: Boolean,
        val decidedBy: UInt?,
    )

    private class Shop(val admin: HttpClient, val adminId: UInt, val database: DatabaseResponse) {
        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun id(path: String) = asset(path).id

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        block(Shop(admin, adminId, admin.shopDatabase()))
    }

    private fun link(kind: LinkKind, source: UInt, target: UInt, transformation: LinkTransformation? = null, note: String? = null) =
        SuggestedLink(LinkRequest(kind, source, target, transformation, note))

    private suspend fun stored(key: SuggestingKey): List<Stored> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT * FROM suggestions WHERE client_id = ").bind(key.clientId).sql(" ORDER BY id").rows {
            Stored(
                it.id("id"), it.text("status"), it.id("asset_id"), it.idOrNull("target_id"), it.text("subject"), it.text("action"),
                it.textOrNull("text_value"), it.textOrNull("transformation"), it.idOrNull("link_id"), it.textOrNull("target_path"),
                it.bool("edited"), it.idOrNull("decided_by"),
            )
        }
    }

    private suspend fun status(id: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT status FROM suggestions WHERE id = ").bind(id).rows { it.text("status") }.single()
    }

    private suspend fun HttpClient.approve(ids: List<UInt>): HttpResponse =
        postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))

    private suspend fun HttpClient.approved(ids: List<UInt>): SuggestionDecisionResponse {
        val response = approve(ids)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.rejected(ids: List<UInt>, reason: String? = null): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.approveOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()) =
        postJson("/api/v1/suggestions/$id/approve", asRead(id, request))

    /** The answer must be [status], and for a `409` the problem type must be `urn:hypatia:suggestion-[why]`. */
    private suspend fun HttpResponse.assertRefused(status: HttpStatusCode, why: String? = null) {
        val text = bodyAsText()
        assertEquals(status, this.status, text)
        if (why != null) {
            assertEquals("urn:hypatia:suggestion-$why", kotlinx.serialization.json.Json.decodeFromString<ProblemDetail>(text).type, text)
        }
    }

    private suspend fun HttpClient.linksOf(assetId: UInt): List<LinkResponse> {
        val response = get("/api/v1/assets/$assetId/links")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<LinkList>().items
    }

    private fun skipped(vararg skips: Pair<UInt, SuggestionSkipReason>) = skips.map { SuggestionSkip(it.first, it.second) }

    private suspend fun HttpClient.linkEvents(asset: UInt, type: AssetEventType) = assetEvents(asset).filter { it.type == type }

    private fun AssetEventResponse.paramsOf(vararg names: String) = names.map { params[it] }

    /** An import that no longer finds the view: its columns are REMOVED. */
    private suspend fun HttpClient.dropTheView(databaseId: UInt) =
        importSchemas(databaseId, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

    private suspend fun HttpClient.declaredLaterDatabase(): DatabaseResponse {
        val plain = addDatabase(freshName("plain"))
        importSchemas(plain.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE.copy(references = emptyList()))))
        return plain
    }

    /**
     * A transaction that has inserted a link as a hand-made one is, and has not committed: what a direct create is in the middle of.
     * Whoever inserts the same edge waits for it ([awaitBlockedBy]); [commit] lets them go.
     */
    private suspend fun Shop.holdLinkInsert(kind: LinkKind, source: UInt, target: UInt): LockHolder = holdLocks(
        "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, created_by, created_at) " +
            "SELECT '${kind.name}', s.id, t.id, COALESCE(s.table_id, s.id), COALESCE(t.table_id, t.id), 'USER', $adminId, " +
            "CAST(extract(epoch FROM clock_timestamp()) * 1000 AS bigint) FROM assets s, assets t WHERE s.id = $source AND t.id = $target",
    )

    private suspend fun LockHolder.commit() = withContext(Dispatchers.IO) { connection.commit() }

    /** Runs [block] while an insert of a link whose note is [note] fails inside the database, and removes the trigger afterwards. */
    private suspend fun <T> whileLinksWithNoteFail(note: String, block: suspend () -> T): T {
        val name = "fail_link_" + UUID.randomUUID().toString().replace("-", "")
        suspend fun ddl(vararg statements: String) = withContext(NonCancellable + Dispatchers.IO) {
            java.sql.DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)
                .use { connection -> connection.createStatement().use { statement -> statements.forEach(statement::execute) } }
        }
        ddl(
            "CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN IF NEW.note = '$note' THEN " +
                "RAISE EXCEPTION 'a link that must fail'; END IF; RETURN NEW; END \$\$",
            "CREATE TRIGGER $name BEFORE INSERT ON asset_links FOR EACH ROW EXECUTE FUNCTION $name()",
        )
        try {
            return block()
        } finally {
            ddl("DROP TRIGGER $name ON asset_links", "DROP FUNCTION $name()")
        }
    }

    private fun removed(first: UInt, second: UInt) =
        skipped(first to SuggestionSkipReason.ASSET_REMOVED, second to SuggestionSkipReason.ASSET_REMOVED)

    @Test
    fun `a symmetric link is one suggestion whichever end is named first, and two keys that suggest it do not rival`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val email = shop.id("customers.email")
                    val name = shop.id("customers.name")
                    val (low, high) = listOf(email, name).sorted()

                    assertEquals(1, first.suggest(link(LinkKind.DUPLICATES, high, low, note = "Same data")).suggested)
                    val row = stored(first).single()
                    assertEquals(listOf(low, high), listOf(row.assetId, row.targetId))
                    assertEquals("link:DUPLICATES:$high", row.subject)

                    // The other order is the same fact: nothing new, and a call that names both stores one.
                    val again = first.suggest(link(LinkKind.DUPLICATES, low, high, note = "Same data"))
                    assertEquals(listOf(0, 1), listOf(again.suggested, again.alreadyWaiting))
                    assertEquals(1, stored(first).size)
                    assertEquals(
                        1,
                        second.suggest(link(LinkKind.DUPLICATES, low, high), link(LinkKind.DUPLICATES, high, low)).suggested,
                    )
                    val sameContent = second.suggest(link(LinkKind.DUPLICATES, high, low))
                    assertEquals(1, sameContent.alreadyWaiting)

                    // Another note is another content, so the two keys are rivals; the same one would not be.
                    assertEquals(
                        listOf(SuggestionCondition.RIVAL, SuggestionCondition.RIVAL),
                        shop.list("&kind=LINK").items.map { it.condition },
                    )
                    val third = stored(second).single()
                    assertEquals(listOf(low, high), listOf(third.assetId, third.targetId))
                }
            }
        }
    }

    @Test
    fun `an approved link is the approver's, entered as USER, with history on both ends that names the key`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.asset("orders.total")
                val target = shop.asset("order_totals.total")
                key.suggest(link(LinkKind.DERIVED_FROM, source.id, target.id, LinkTransformation.AGGREGATED, "  summed per customer  "))
                val id = key.ids().single()
                val item = shop.list().items.single()
                assertEquals(listOf(SuggestionKind.LINK, SuggestionAction.ADD), listOf(item.kind, item.action))
                assertEquals(listOf(source.id, target.id), listOf(item.asset.id, item.target?.id))
                assertEquals(
                    listOf("summed per customer", LinkTransformation.AGGREGATED, SuggestionCondition.OK),
                    listOf(item.text, item.transformation, item.condition),
                )
                assertEquals(emptyList(), shop.admin.linksOf(source.id))
                val person = reviewer()
                val revisions = listOf(source.id, target.id).map { shop.admin.revision(it) }
                val events = listOf(source.id, target.id).map { shop.admin.eventCount(it) }

                val answer = person.client.approved(listOf(id))

                // Two assets changed: a link is a history line for each of its ends, and takes no revision.
                assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), answer)
                val made = shop.admin.linksOf(source.id).single()
                assertEquals(
                    listOf(LinkProvenance.USER, person.name, LinkTransformation.AGGREGATED, "summed per customer"),
                    listOf(made.provenance, made.createdByName, made.transformation, made.note),
                )
                assertEquals(listOf(made), shop.admin.linksOf(target.id))
                for ((end, direction) in listOf(source to "OUT", target to "IN")) {
                    val event = shop.admin.lastEvent(end.id)
                    assertEquals(listOf(AssetEventType.LINK_ADDED, person.id), listOf(event.type, event.userId))
                    assertEquals(listOf(direction, key.name, "AGGREGATED"), event.paramsOf("direction", "suggestedBy", "transformation"))
                    assertFalse("suggestionEdited" in event.params)
                }
                assertEquals(revisions, listOf(source.id, target.id).map { shop.admin.revision(it) })
                assertEquals(events.map { it + 1 }, listOf(source.id, target.id).map { shop.admin.eventCount(it) })
                assertEquals(listOf("APPROVED", person.id), stored(key).single().let { listOf(it.status, it.decidedBy) })
                // The agent's note is the person's now, and nowhere else: the list keeps the agent's row as it was.
                assertEquals("summed per customer", shop.list("&status=APPROVED").items.single().text)
            }
        }
    }

    @Test
    fun `an edge that is there already is ALREADY_SO whoever entered it and whatever it says, and is approved with nothing written`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val source = shop.id("orders.id")
                    val target = shop.id("customers.id")
                    key.suggest(link(LinkKind.REFERENCES, source, target, note = "Suggested note"))
                    val id = key.ids().single()
                    assertEquals(SuggestionCondition.OK, shop.list().items.single().condition)

                    val existing = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                    val events = shop.admin.eventCount(source)
                    // Its note is not the agent's, and nobody changes it: that is what editing a link is for.
                    assertEquals(SuggestionCondition.ALREADY_SO, shop.list().items.single().condition)
                    val answer = reviewer().client.approved(listOf(id))

                    assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), answer)
                    assertEquals(listOf(existing), shop.admin.linksOf(source))
                    assertNull(shop.admin.linksOf(source).single().note)
                    assertEquals(events, shop.admin.eventCount(source))
                    assertEquals("APPROVED", status(id))

                    // Suggesting what is there stores nothing, and takes the key's own pending row back.
                    val email = shop.id("customers.email")
                    assertEquals(1, key.suggest(link(LinkKind.REFERENCES, source, email)).suggested)
                    shop.admin.addLink(LinkKind.REFERENCES, source, email)
                    val taken = key.suggest(link(LinkKind.REFERENCES, source, email, note = "Again"))
                    assertEquals(listOf(0, 1, 0), listOf(taken.suggested, taken.withdrawn, taken.pending))
                    val nothing = key.suggest(link(LinkKind.REFERENCES, source, email))
                    assertEquals(listOf(0, 1, 0), listOf(nothing.suggested, nothing.unchanged, nothing.pending))
                    assertEquals(0, stored(key).count { it.status == "PENDING" })
                }
            }
        }

    @Test
    fun `a link the database declares is already so when suggested, not an error, and ALREADY_SO once the database declares it`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    // Declared: orders.customer_id refers to customers.id. Like any edge that is there, nothing is stored for it, and
                    // the rest of the call goes in.
                    val declared = link(LinkKind.REFERENCES, shop.id("orders.customer_id"), shop.id("customers.id"))
                    val held = SuggestedDescription(shop.id("orders.id"), "Held")
                    val outcome = key.suggest(held, declared)
                    assertEquals(listOf(1, 1), listOf(outcome.suggested, outcome.unchanged))
                    assertEquals(listOf("description"), stored(key).map { it.subject })

                    val plain = shop.admin.declaredLaterDatabase()
                    val orders = shop.admin.assetAt(plain.id, "${plain.name}.public.orders.customer_id")
                    val customers = shop.admin.assetAt(plain.id, "${plain.name}.public.customers.id")
                    key.suggest(link(LinkKind.REFERENCES, orders.id, customers.id))
                    val id = key.ids().last()
                    suspend fun pending() =
                        shop.admin.get("/api/v1/suggestions?databaseId=${plain.id}").body<SuggestionPage>().items.single()
                    assertEquals(SuggestionCondition.OK, pending().condition)

                    shop.admin.importSchemas(plain.id, shopSchema())
                    assertEquals(SuggestionCondition.ALREADY_SO, pending().condition)
                    assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), reviewer().client.approved(listOf(id)))
                    assertEquals(listOf(LinkProvenance.DATABASE), shop.admin.linksOf(orders.id).map { it.provenance })
                }
            }
        }

    @Test
    fun `a link is judged as when entered by hand, all or none, and a removal needs a link people or agents entered`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                val table = shop.id("customers")
                val held = SuggestedDescription(shop.id("orders.id"), "Held back")
                val bad = listOf(
                    link(LinkKind.REFERENCES, email, email),
                    link(LinkKind.REFERENCES, email, table),
                    link(LinkKind.REFERENCES, email, name, LinkTransformation.COPY),
                    link(LinkKind.REFERENCES, email, 2_000_000_000u),
                    link(LinkKind.REFERENCES, 2_000_000_000u, name),
                )
                for (fact in bad) assertFailsWith<BadRequestException> { key.suggest(held, fact) }
                assertEquals(emptyList(), stored(key))

                assertFailsWith<NotFoundException> { key.suggest(held, SuggestedLinkRemoval(2_000_000_000u)) }
                val declared = shop.admin.linksOf(shop.id("orders.customer_id")).single { it.provenance == LinkProvenance.DATABASE }
                val refused = assertFailsWith<ConflictException> { key.suggest(held, SuggestedLinkRemoval(declared.id)) }
                assertTrue("comes from the database" in refused.message.orEmpty())
                assertEquals(emptyList(), stored(key))

                // An end that has left its database: a link to it cannot be added (400), nor one to it taken away (400, naming it).
                val made = shop.admin.addLink(LinkKind.DERIVED_FROM, shop.id("order_totals.total"), shop.id("orders.total"))
                shop.admin.dropTheView(shop.database.id)
                assertFailsWith<BadRequestException> { key.suggest(link(LinkKind.REFERENCES, email, made.source.id)) }
                val gone = assertFailsWith<BadRequestException> { key.suggest(SuggestedLinkRemoval(made.id)) }
                assertEquals("${made.source.path} is no longer in its database", gone.message)
                assertEquals(emptyList(), stored(key))
            }
        }
    }

    @Test
    fun `a removal is approved as a person's delete with history on both ends and is ALREADY_SO once the link is gone`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.id")
                val target = shop.id("customers.id")
                val gone = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                val noted = shop.admin.putJson("/api/v1/links/${gone.id}", LinkUpdateRequest(note = "Entered by a person"))
                assertEquals(HttpStatusCode.NoContent, noted.status)
                val kept = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.total"), shop.id("customers.name"))
                settle()
                key.suggest(SuggestedLinkRemoval(gone.id), SuggestedLinkRemoval(kept.id))
                val (removal, other) = key.ids()
                val row = stored(key).first()
                assertEquals(
                    listOf(SuggestionAction.REMOVE.name, "unlink:${gone.id}", gone.id, source, target),
                    listOf(row.action, row.subject, row.linkId, row.assetId, row.targetId),
                )
                val item = shop.list().items.first()
                assertEquals(
                    listOf(SuggestionKind.LINK, SuggestionAction.REMOVE, LinkKind.REFERENCES),
                    listOf(item.kind, item.action, item.linkKind),
                )
                assertEquals(gone.id, item.linkId)
                assertEquals(SuggestionCondition.OK, item.condition)
                assertEquals("Entered by a person", item.current.text, "the note the removal would delete")
                val person = reviewer()

                val answer = person.client.approved(listOf(removal))

                assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), answer)
                assertEquals(emptyList(), shop.admin.linksOf(source).filter { it.id == gone.id })
                for ((end, direction) in listOf(source to "OUT", target to "IN")) {
                    val event = shop.admin.lastEvent(end)
                    assertEquals(listOf(AssetEventType.LINK_REMOVED, person.id), listOf(event.type, event.userId))
                    assertEquals(listOf(direction, key.name), listOf(event.params["direction"], event.params["suggestedBy"]))
                    assertEquals("Entered by a person", event.params["note"])
                }

                // A removal somebody made already is so, and writes nothing.
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${kept.id}").status)
                assertEquals(SuggestionCondition.ALREADY_SO, shop.list().items.single().condition)
                val events = shop.admin.eventCount(kept.source.id)
                assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), person.client.approved(listOf(other)))
                assertEquals(events, shop.admin.eventCount(kept.source.id))
            }
        }
    }

    @Test
    fun `a link added and taken back, or a link to remove that was changed, is changed since`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.id")
                val target = shop.id("customers.id")
                val noted = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.total"), shop.id("customers.name"))
                settle()
                key.suggest(link(LinkKind.REFERENCES, source, target), SuggestedLinkRemoval(noted.id))
                val (addition, removal) = key.ids()
                val person = reviewer()
                assertEquals(listOf(SuggestionCondition.OK, SuggestionCondition.OK), shop.list().items.map { it.condition })

                // A person enters the link and takes it away again: the edge is as it was, and not as the agent saw it.
                val entered = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${entered.id}").status)
                // Somebody gives the link of the removal a note: the agent judged another link.
                val noting = shop.admin.putJson("/api/v1/links/${noted.id}", LinkUpdateRequest(note = "Kept"))
                assertEquals(HttpStatusCode.NoContent, noting.status)

                val conditions = shop.list().items.associate { it.id to it.condition }
                assertEquals(SuggestionCondition.CHANGED_SINCE, conditions.getValue(addition))
                assertEquals(SuggestionCondition.CHANGED_SINCE, conditions.getValue(removal))
                val answer = person.client.approved(listOf(addition, removal))
                assertEquals(
                    SuggestionDecisionResponse(
                        0, 0, skipped(addition to SuggestionSkipReason.CHANGED_SINCE, removal to SuggestionSkipReason.CHANGED_SINCE),
                    ),
                    answer,
                )
                assertEquals(listOf(noted.id), shop.admin.linksOf(noted.source.id).map { it.id })

                // One at a time a person may still approve it over what happened, knowing the revision they saw.
                person.client.approveOne(removal).assertRefused(HttpStatusCode.Conflict, "changed-since")
                val forced = SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(noted.source.id))
                val seen = forced.copy(linkSeen = SuggestionLinkSeen("Kept", null))
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(removal, seen).status)
                assertEquals(emptyList(), shop.admin.linksOf(noted.source.id))
                val addingForced = forced.copy(revision = shop.admin.revision(source))
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(addition, addingForced).status)
                assertEquals(listOf(source), shop.admin.linksOf(source).map { it.source.id })
            }
        }
    }

    @Test
    fun `force does not pass a link that was added and taken off again since the person looked`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.id")
                val target = shop.id("customers.id")
                settle()
                key.suggest(link(LinkKind.REFERENCES, source, target))
                val id = key.ids().single()
                val person = reviewer().client
                suspend fun addAndTakeOff() {
                    val entered = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${entered.id}").status)
                }
                suspend fun seen() = SuggestionApproveOneRequest(
                    force = true,
                    revision = shop.admin.revision(source),
                    conditionStamp = person.listedStamp(id),
                )
                addAndTakeOff()
                val before = seen()
                addAndTakeOff()
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.list().items.single().condition, "the same name as before")

                person.approveOne(id, before).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                assertEquals("PENDING", status(id))
                assertEquals(emptyList(), shop.admin.linksOf(source))

                assertEquals(HttpStatusCode.NoContent, person.approveOne(id, seen()).status)
                assertEquals(listOf(source), shop.admin.linksOf(source).map { it.source.id })
            }
        }
    }

    @Test
    fun `force does not pass an edge the database declared while the removal was changed since already`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("order_totals.total")
                val entered = shop.admin.addLink(LinkKind.DERIVED_FROM, source, shop.id("orders.total"))
                settle()
                key.suggest(SuggestedLinkRemoval(entered.id))
                val id = key.ids().single()
                val noting = shop.admin.putJson("/api/v1/links/${entered.id}", LinkUpdateRequest(note = "Kept"))
                assertEquals(HttpStatusCode.NoContent, noting.status)
                val person = reviewer().client
                suspend fun seen() = SuggestionApproveOneRequest(
                    force = true,
                    revision = shop.admin.revision(source),
                    conditionStamp = person.listedStamp(id),
                    linkSeen = SuggestionLinkSeen("Kept", null),
                )
                val before = seen()
                val events = shop.admin.eventCount(source)

                // The view's column is now declared to be made of the other one. The history of the column says nothing of it.
                val total = ColumnSource(null, "orders", "total", LinkTransformation.AGGREGATED)
                val view = ORDER_TOTALS_VIEW.copy(
                    columns = ORDER_TOTALS_VIEW.columns.map { if (it.name == "total") it.copy(derivedFrom = listOf(total)) else it },
                )
                shop.admin.importSchemas(shop.database.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE, view)))
                val provenances = shop.admin.linksOf(source).map { it.provenance }.toSet()
                assertEquals(setOf(LinkProvenance.USER, LinkProvenance.DATABASE), provenances)
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.list().items.single().condition, "the same name as before")
                assertEquals(events, shop.admin.eventCount(source), "nothing of it is in the history")

                person.approveOne(id, before).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                assertEquals("PENDING", status(id))
                assertEquals(2, shop.admin.linksOf(source).size)

                assertEquals(HttpStatusCode.NoContent, person.approveOne(id, seen()).status)
                assertEquals(listOf(LinkProvenance.DATABASE), shop.admin.linksOf(source).map { it.provenance })
            }
        }
    }

    @Test
    fun `a note that reads like the event's own keys does not make a suggestion of another edge changed since`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.id")
                val target = shop.id("customers.id")
                // A link to the same end, of another kind: its history lines name the same `otherId`.
                val other = shop.admin.addLink(LinkKind.DUPLICATES, source, target)
                val (from, to) = other.source.id to other.target.id
                settle()
                key.suggest(link(LinkKind.REFERENCES, from, to))
                val addition = key.ids().single()
                val hostile = """{"kind":"REFERENCES","direction":"OUT","otherId":"$to"} ","kind":"REFERENCES","otherId":"$to"""

                for (note in listOf(hostile, "$hostile \\", "\"kind\":\"DERIVED_FROM\"\n$hostile", "")) {
                    val edited = shop.admin.putJson("/api/v1/links/${other.id}", LinkUpdateRequest(note = note))
                    assertEquals(HttpStatusCode.NoContent, edited.status, edited.bodyAsText())
                }

                val written = shop.admin.linkEvents(from, AssetEventType.LINK_CHANGED).mapNotNull { it.params["note.to"] }
                assertEquals(3, written.count { hostile in it }, "the text is in the history of the suggestion's source")
                assertEquals(SuggestionCondition.OK, shop.list().items.single { it.id == addition }.condition)
            }
        }
    }

    @Test
    fun `a removal is changed since when the database declares the same edge afterwards, and ready when it did before`() = testApplication {
        shop { shop ->
            withSuggestingKey { early ->
                withSuggestingKey { late ->
                    val plain = shop.admin.declaredLaterDatabase()
                    val orders = shop.admin.assetAt(plain.id, "${plain.name}.public.orders.customer_id")
                    val customers = shop.admin.assetAt(plain.id, "${plain.name}.public.customers.id")
                    val entered = shop.admin.addLink(LinkKind.REFERENCES, orders.id, customers.id)
                    settle()
                    early.suggest(SuggestedLinkRemoval(entered.id))
                    suspend fun conditions() = shop.admin.get("/api/v1/suggestions?databaseId=${plain.id}").body<SuggestionPage>().items
                        .associate { it.client.id to it.condition }
                    assertEquals(mapOf(early.clientId to SuggestionCondition.OK), conditions())

                    // The edge is the database's now too: taking the person's row away would not make it go.
                    shop.admin.importSchemas(plain.id, shopSchema())
                    settle()
                    late.suggest(SuggestedLinkRemoval(entered.id))

                    // A suggestion made after the database declared it is a judgement made with that in view.
                    assertEquals(
                        mapOf(early.clientId to SuggestionCondition.CHANGED_SINCE, late.clientId to SuggestionCondition.OK),
                        conditions(),
                    )
                    val rows = early.ids() + late.ids()
                    val answer = reviewer().client.approved(rows)
                    assertEquals(SuggestionDecisionResponse(1, 2, skipped(rows.first() to SuggestionSkipReason.CHANGED_SINCE)), answer)
                    assertEquals(listOf(LinkProvenance.DATABASE), shop.admin.linksOf(orders.id).map { it.provenance })
                }
            }
        }
    }

    @Test
    fun `rows that make the same link make it once, whether two keys added it or took it away`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val email = shop.id("customers.email")
                    val name = shop.id("customers.name")
                    first.suggest(link(LinkKind.DUPLICATES, email, name))
                    second.suggest(link(LinkKind.DUPLICATES, name, email))
                    val both = first.ids() + second.ids()
                    val person = reviewer()

                    val answer = person.client.approved(both)

                    // Two rows, one link: both are approved, the link and its two lines of history are made once.
                    assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), answer)
                    assertEquals(1, shop.admin.linksOf(email).size)
                    assertEquals(1, shop.admin.linkEvents(email, AssetEventType.LINK_ADDED).size)
                    assertEquals("${first.name}, ${second.name}", shop.admin.lastEvent(email).params["suggestedBy"])

                    // The same removal from two keys, in one request: one removal, two approvals, and no error for the second.
                    val made = shop.admin.linksOf(email).single()
                    settle()
                    first.suggest(SuggestedLinkRemoval(made.id))
                    second.suggest(SuggestedLinkRemoval(made.id))
                    val removals = first.ids().drop(1) + second.ids().drop(1)
                    assertEquals(listOf(SuggestionCondition.OK, SuggestionCondition.OK), shop.list().items.map { it.condition })
                    assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), person.client.approved(removals))
                    assertEquals(1, shop.admin.linkEvents(email, AssetEventType.LINK_REMOVED).size)
                }
            }
        }
    }

    @Test
    fun `an edge that a pending removal takes away is rival, and a removal and an unrelated addition go together`() = testApplication {
        shop { shop ->
            withSuggestingKey { adder ->
                withSuggestingKey { remover ->
                    val source = shop.id("orders.id")
                    val target = shop.id("customers.id")
                    val other = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.total"), shop.id("customers.name"))
                    adder.suggest(link(LinkKind.REFERENCES, source, target))
                    // Somebody enters the edge meanwhile; the second key finds a link to remove, the first still has its addition.
                    val entered = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                    settle()
                    remover.suggest(SuggestedLinkRemoval(entered.id))
                    val (addition, removal) = adder.ids() + remover.ids()
                    val person = reviewer()
                    val conditions = shop.list().items.associate { it.id to it.condition }
                    assertEquals(SuggestionCondition.ALREADY_SO, conditions.getValue(addition))
                    assertEquals(SuggestionCondition.RIVAL, conditions.getValue(removal))

                    // What is already so is approved; the contested removal is judged on its own next time, never picked here.
                    val answer = person.client.approved(listOf(addition, removal))
                    assertEquals(SuggestionDecisionResponse(1, 0, skipped(removal to SuggestionSkipReason.RIVAL)), answer)
                    assertEquals(listOf(entered.id), shop.admin.linksOf(source).map { it.id })
                    assertEquals(SuggestionCondition.OK, shop.list().items.single().condition)

                    // A removal and an addition of different edges in one request are both applied, in either order of their ids.
                    remover.suggest(SuggestedLinkRemoval(other.id))
                    adder.suggest(link(LinkKind.DUPLICATES, shop.id("customers.email"), shop.id("customers.name")))
                    val together = person.client.approved(listOf(adder.ids().last(), removal, remover.ids().last()))
                    assertEquals(SuggestionDecisionResponse(3, 5, emptyList()), together)
                    assertEquals(emptyList(), shop.admin.linksOf(source))
                    assertEquals(emptyList(), shop.admin.linksOf(other.source.id))
                    assertEquals(1, shop.admin.linksOf(shop.id("customers.email")).size)
                }
            }
        }
    }

    @Test
    fun `links are added in the order of their edges, whatever the order of the suggestions that make them`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val low = shop.id("orders.id") to shop.id("customers.id")
                val high = shop.id("orders.total") to shop.id("customers.name")
                assertTrue(low.first < high.first)
                // Two approvals that overlap would otherwise insert the same two edges in opposite orders, each waiting for the
                // other's uncommitted one.
                key.suggest(link(LinkKind.REFERENCES, high.first, high.second), link(LinkKind.REFERENCES, low.first, low.second))
                assertEquals(SuggestionDecisionResponse(2, 4, emptyList()), reviewer().client.approved(key.ids()))
                val ofLow = shop.admin.linksOf(low.first).single().id
                val ofHigh = shop.admin.linksOf(high.first).single().id
                assertTrue(ofLow < ofHigh, "the link of the lower edge was inserted first")
            }
        }
    }

    @Test
    fun `a person may change the transformation of a link to add, and nothing else of a link`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.asset("orders.total")
                val target = shop.asset("order_totals.total")
                val reference = link(LinkKind.REFERENCES, shop.id("orders.id"), shop.id("customers.id"))
                key.suggest(link(LinkKind.DERIVED_FROM, source.id, target.id, LinkTransformation.COPY, "From the view"), reference)
                val (derived, referencing) = key.ids()
                val person = reviewer()

                person.client.approveOne(derived, SuggestionApproveOneRequest(text = "Other words"))
                    .assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(derived, SuggestionApproveOneRequest(origin = ch.nokillswit.catalog.DataOrigin.CALCULATED))
                    .assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(referencing, SuggestionApproveOneRequest(transformation = LinkTransformation.COPY))
                    .assertRefused(HttpStatusCode.BadRequest)
                assertEquals(listOf("PENDING", "PENDING"), listOf(status(derived), status(referencing)))

                val edit = SuggestionApproveOneRequest(transformation = LinkTransformation.AGGREGATED)
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(derived, edit).status)

                val made = shop.admin.linksOf(source.id).single()
                assertEquals(
                    listOf(LinkTransformation.AGGREGATED, "From the view", person.name),
                    listOf(made.transformation, made.note, made.createdByName),
                )
                for (end in listOf(source.id, target.id)) {
                    val event = shop.admin.lastEvent(end)
                    val named = event.paramsOf("suggestedBy", "suggestionEdited", "transformation")
                    assertEquals(listOf(key.name, "true", "AGGREGATED"), named)
                }
                val row = stored(key).first()
                assertEquals(listOf("APPROVED", true, "COPY", person.id), listOf(row.status, row.edited, row.transformation, row.decidedBy))
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(referencing).status)
                assertFalse(stored(key).last().edited)

                // A removal takes no transformation, and a person cannot approve a decided one again.
                val removal = shop.admin.linksOf(shop.id("orders.id")).single().id
                settle()
                key.suggest(SuggestedLinkRemoval(removal))
                person.client.approveOne(key.ids().last(), edit).assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(derived).assertRefused(HttpStatusCode.Conflict, "not-pending")
            }
        }
    }

    @Test
    fun `an end that left its database makes a link unapprovable, forced or not, and a pending removal says so too`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.customer_id")
                val target = shop.id("order_totals.customer_id")
                val removable = shop.admin.addLink(LinkKind.DERIVED_FROM, shop.id("order_totals.total"), shop.id("orders.total"))
                settle()
                key.suggest(link(LinkKind.DERIVED_FROM, source, target), SuggestedLinkRemoval(removable.id))
                val (addition, removal) = key.ids()
                shop.admin.dropTheView(shop.database.id)

                assertEquals(List(2) { SuggestionCondition.ASSET_REMOVED }, shop.list().items.map { it.condition })
                val person = reviewer()
                assertEquals(
                    SuggestionDecisionResponse(0, 0, removed(addition, removal)),
                    person.client.approved(listOf(addition, removal)),
                )
                // Unlike a text, nothing makes a link to or from what is gone, and force does not pass it.
                val forced = SuggestionApproveOneRequest(force = true, revision = 1)
                person.client.approveOne(addition).assertRefused(HttpStatusCode.Conflict, "asset-removed")
                person.client.approveOne(addition, forced).assertRefused(HttpStatusCode.Conflict, "asset-removed")
                val seen = forced.copy(linkSeen = SuggestionLinkSeen(null, null))
                person.client.approveOne(removal, seen).assertRefused(HttpStatusCode.Conflict, "asset-removed")
                assertEquals(listOf("PENDING", "PENDING"), listOf(status(addition), status(removal)))
            }
        }
    }

    @Test
    fun `a rejected link is refused again with the reason whatever its note, and another transformation is not`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { other ->
                    val source = shop.id("orders.total")
                    val target = shop.id("order_totals.total")
                    val kept = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.id"), shop.id("customers.id"))
                    settle()
                    val first = link(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, "First words")
                    key.suggest(first, SuggestedLinkRemoval(kept.id))
                    val person = reviewer()
                    assertEquals(SuggestionDecisionResponse(2, 0, emptyList()), person.client.rejected(key.ids(), "No, it is not so"))

                    // The note is words about the link, not part of what was said no to.
                    val copy = link(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, "Other words")
                    val again = other.suggest(copy, SuggestedLinkRemoval(kept.id))
                    assertEquals(listOf(0, 2), listOf(again.suggested, again.refused.size))
                    assertEquals(listOf("No, it is not so", "No, it is not so"), again.refused.map { it.reason })
                    assertEquals(listOf(SuggestionKind.LINK, SuggestionKind.LINK), again.refused.map { it.kind })
                    assertEquals(listOf("link:DERIVED_FROM:$target", "unlink:${kept.id}"), again.refused.map { it.subject })
                    assertEquals(emptyList(), stored(other))

                    // Another transformation is another suggestion; another note of a row the key has waiting is a correction of it.
                    val aggregated = link(LinkKind.DERIVED_FROM, source, target, LinkTransformation.AGGREGATED, "First")
                    assertEquals(1, other.suggest(aggregated).suggested)
                    val corrected = other.suggest(link(LinkKind.DERIVED_FROM, source, target, LinkTransformation.AGGREGATED, "Second"))
                    assertEquals(listOf(1, 1), listOf(corrected.suggested, corrected.pending))
                    assertEquals(listOf("Second"), stored(other).filter { it.status == "PENDING" }.map { it.text })
                }
            }
        }
    }

    @Test
    fun `deleting the database of the other end closes a link suggestion, which keeps the path it remembers`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val elsewhere = shop.admin.shopDatabase()
                val here = shop.id("orders.id")
                val there = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.id")
                val named = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.name")
                val entered = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.total"), named.id)
                settle()
                key.suggest(link(LinkKind.REFERENCES, here, there.id), SuggestedLinkRemoval(entered.id))
                val (addition, removal) = key.ids()
                assertEquals(2L, shop.list().total)
                assertEquals(listOf(there.path, named.path), stored(key).map { it.targetPath })

                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${elsewhere.id}").status)

                // The link between the two went with the database, and what was suggested about it is closed, not decided.
                assertEquals(listOf("OBSOLETE", "OBSOLETE"), listOf(status(addition), status(removal)))
                assertEquals(0L, shop.list().total)
                val closed = shop.list("&status=OBSOLETE").items.associateBy { it.id }
                assertNull(closed.getValue(addition).target)
                assertEquals(there.path, closed.getValue(addition).suggestedTargetPath)
                assertEquals(named.path, closed.getValue(removal).suggestedTargetPath)
                assertNull(closed.getValue(removal).condition)
                assertEquals(
                    SuggestionDecisionResponse(
                        0, 0, skipped(addition to SuggestionSkipReason.NOT_PENDING, removal to SuggestionSkipReason.NOT_PENDING),
                    ),
                    reviewer().client.approved(listOf(addition, removal)),
                )
                // What is closed no longer counts towards the key's limit.
                assertEquals(1, key.suggest(SuggestedDescription(here, "Stays")).pending)
            }
        }
    }

    @Test
    fun `approving a link audits what a person's link edit audits, with ids and counts, and never the note`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val secret = "secret-${UUID.randomUUID()}"
                val gone = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.id"), shop.id("customers.id"))
                settle()
                val noted = link(LinkKind.DERIVED_FROM, shop.id("orders.total"), shop.id("order_totals.total"), note = "Note $secret")
                key.suggest(noted, SuggestedLinkRemoval(gone.id))
                val ids = key.ids()
                val person = reviewer()
                val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    withAuditCapture { capture ->
                        person.client.approved(ids)
                        val created = assertNotNull(capture.awaitEvent { it.message == "link.created" })
                        assertTrue(created.hasKeyValue("byUserId", person.id.toLong()))
                        val made = shop.admin.linksOf(shop.id("orders.total")).single()
                        assertTrue(created.hasKeyValue("linkId", made.id.toLong()))
                        val deleted = assertNotNull(capture.awaitEvent { it.message == "link.deleted" })
                        assertTrue(deleted.hasKeyValue("linkId", gone.id.toLong()))
                        val approved = assertNotNull(
                            capture.awaitEvent { it.message == "suggestion.approved" && it.hasKeyValue("suggestions", 2) },
                        )
                        assertTrue(approved.hasKeyValue("changed", 4))
                        // Links change no metadata: no metadata event is made up for them.
                        assertEquals(0, capture.events.count { it.message == "asset.metadata_bulk_updated" })
                        val rendered = capture.events.joinToString("\n") { event ->
                            event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                        }
                        assertFalse(secret in rendered)
                    }
                    assertFalse(secret in everything.text(), "a note reached a log")
                } finally {
                    everything.detach()
                }
            }
        }
    }

    @Test
    fun `a link approval does not wait for the asset rows that an edit holds`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val email = shop.asset("customers.email")
                val name = shop.asset("customers.name")
                val classification = shop.admin.addClassification()
                key.suggest(link(LinkKind.DUPLICATES, email.id, name.id))
                val id = key.ids().single()
                val person = reviewer()
                // What stalls the edit midway: it holds the asset row `FOR NO KEY UPDATE`, as an approval of a description does, and
                // waits for the classification it hands out. The link's inserts share the keys of both assets in an order of their own.
                val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val handEdit = async(Dispatchers.IO) {
                            shop.admin.annotateAsset(email, description = "By hand", classificationIds = listOf(classification.id))
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                            val answer = try {
                                withTimeout(15_000) { person.client.approved(listOf(id)) }
                            } catch (waited: TimeoutCancellationException) {
                                holder.release()
                                throw AssertionError("a link approval waited for the asset rows of an edit", waited)
                            }
                            assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), answer)
                        } finally {
                            holder.release()
                        }
                        handEdit.await()
                    }
                    assertEquals("By hand", shop.admin.assetDetail(email.id).asset.description)
                    assertEquals(1, shop.admin.linksOf(email.id).size)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `two approvals that remove the same links in opposite orders queue on the first link and cannot deadlock`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val one = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.id"), shop.id("customers.id"))
                    val two = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.total"), shop.id("customers.name"))
                    assertTrue(one.id < two.id)
                    settle()
                    first.suggest(SuggestedLinkRemoval(one.id), SuggestedLinkRemoval(two.id))
                    second.suggest(SuggestedLinkRemoval(two.id), SuggestedLinkRemoval(one.id))
                    val firstIds = first.ids()
                    val secondIds = second.ids()
                    val firstPerson = reviewer()
                    val secondPerson = reviewer()
                    // A direct edit of the FIRST link, in the middle of its work: the database shared, the link row held. Both approvals
                    // queue behind it. Were they to take the links in the order of their suggestions, the second would take the second
                    // link and wait for the first while the first, let go by the holder, waits for the second: a deadlock.
                    val holder = holdLocks(
                        "SELECT id FROM databases WHERE id = ${shop.database.id} FOR SHARE",
                        "SELECT id FROM asset_links WHERE id = ${one.id} FOR UPDATE",
                    )
                    try {
                        coroutineScope {
                            val early = async(Dispatchers.IO) { firstPerson.client.approved(firstIds) }
                            awaitBlockedBy(holder.pid)
                            val late = async(Dispatchers.IO) { secondPerson.client.approved(secondIds) }
                            try {
                                // The second is behind the first, which is behind the holder.
                                awaitBlockedBehindWaiterOf(holder.pid)
                                // Neither holds the second link meanwhile (a lock that is taken fails at once, with no wait).
                                holdLocks("SELECT id FROM asset_links WHERE id = ${two.id} FOR UPDATE NOWAIT").release()
                            } finally {
                                holder.release()
                            }
                            assertEquals(SuggestionDecisionResponse(2, 4, emptyList()), early.await())
                            assertEquals(SuggestionDecisionResponse(2, 0, emptyList()), late.await())
                        }
                        assertEquals(emptyList(), shop.admin.linksOf(one.source.id))
                        assertEquals(emptyList(), shop.admin.linksOf(two.source.id))
                        assertEquals(1, shop.admin.linkEvents(one.source.id, AssetEventType.LINK_REMOVED).size)
                    } finally {
                        holder.release()
                    }
                }
            }
        }
    }

    @Test
    fun `an approval waits for the delete of the link's other database, and is then told not pending`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val elsewhere = shop.admin.shopDatabase()
                val there = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.id")
                key.suggest(link(LinkKind.REFERENCES, shop.id("orders.id"), there.id))
                val id = key.ids().single()
                val person = reviewer()
                // The delete of the target's database in the middle of its work: its row, until it commits.
                val holder = holdLocks("SELECT id FROM databases WHERE id = ${elsewhere.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val approving = async(Dispatchers.IO) { person.client.approve(listOf(id)) }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate("UPDATE suggestions SET status = 'OBSOLETE', decided_at = 42 WHERE id = $id")
                                    it.executeUpdate("UPDATE assets SET state = 'DELETED' WHERE database_id = ${elsewhere.id}")
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        val response = approving.await()
                        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        assertEquals(
                            SuggestionDecisionResponse(0, 0, listOf(SuggestionSkip(id, SuggestionSkipReason.NOT_PENDING))),
                            response.body<SuggestionDecisionResponse>(),
                        )
                    }
                    assertEquals("OBSOLETE", status(id))
                    assertEquals(emptyList(), shop.admin.linksOf(shop.id("orders.id")).filter { it.provenance == LinkProvenance.USER })
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a pending removal is a rival of an addition only while its link is there`() = testApplication {
        shop { shop ->
            withSuggestingKey { remover ->
                withSuggestingKey { adder ->
                    val source = shop.id("orders.id")
                    val target = shop.id("customers.id")
                    val entered = shop.admin.addLink(LinkKind.REFERENCES, source, target)
                    settle()
                    remover.suggest(SuggestedLinkRemoval(entered.id))
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${entered.id}").status)
                    settle()
                    adder.suggest(link(LinkKind.REFERENCES, source, target))
                    val (removal, addition) = remover.ids() + adder.ids()

                    // The link the removal named is gone, so it is already so and takes nothing away from the addition.
                    val conditions = shop.list().items.associate { it.id to it.condition }
                    assertEquals(mapOf(removal to SuggestionCondition.ALREADY_SO, addition to SuggestionCondition.OK), conditions)
                    val person = reviewer()
                    assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), person.client.approved(listOf(removal, addition)))
                    val made = shop.admin.linksOf(source).single()
                    assertEquals(listOf(LinkProvenance.USER, person.name), listOf(made.provenance, made.createdByName))
                    assertTrue(made.id > entered.id)
                }
            }
        }
    }

    @Test
    fun `two approvals of the same new edge both succeed, and the one that waited writes nothing`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val shared = shop.id("orders.id") to shop.id("customers.id")
                    val later = shop.id("orders.total") to shop.id("customers.name")
                    assertTrue(shared.first < later.first)
                    val sharedEdge = link(LinkKind.REFERENCES, shared.first, shared.second)
                    first.suggest(sharedEdge, link(LinkKind.REFERENCES, later.first, later.second))
                    second.suggest(sharedEdge)
                    val firstIds = first.ids()
                    val secondIds = second.ids()
                    val firstPerson = reviewer()
                    val secondPerson = reviewer()
                    // A hand-made link of the LATER edge, not committed yet. The first approval inserts the shared edge, then waits for
                    // it; the second wants the shared edge and waits for the first. Neither can have been told "already exists".
                    val holder = shop.holdLinkInsert(LinkKind.REFERENCES, later.first, later.second)
                    try {
                        withAuditCapture { capture ->
                            coroutineScope {
                                val early = async(Dispatchers.IO) { firstPerson.client.approved(firstIds) }
                                awaitBlockedBy(holder.pid)
                                val behind = async(Dispatchers.IO) { secondPerson.client.approved(secondIds) }
                                try {
                                    awaitBlockedBehindWaiterOf(holder.pid)
                                    holder.commit()
                                } finally {
                                    holder.release()
                                }
                                // The first made one link; the later edge was made by hand; the second made none: all three are decided.
                                assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), early.await())
                                assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), behind.await())
                            }
                            assertNotNull(capture.awaitEvent { it.message == "suggestion.approved" && it.hasKeyValue("suggestions", 1) })
                            assertEquals(1, capture.events.count { it.message == "link.created" })
                        }
                        assertEquals(listOf("APPROVED", "APPROVED"), stored(first).map { it.status })
                        assertEquals(listOf("APPROVED"), stored(second).map { it.status })
                        val made = shop.admin.linksOf(shared.first).single()
                        assertEquals(firstPerson.name, made.createdByName)
                        assertEquals(1, shop.admin.linkEvents(shared.first, AssetEventType.LINK_ADDED).size)
                        assertEquals(first.name, shop.admin.lastEvent(shared.first).params["suggestedBy"])
                        assertEquals(1, shop.admin.linksOf(later.first).size)
                        assertEquals(0, shop.admin.linkEvents(later.first, AssetEventType.LINK_ADDED).size)
                    } finally {
                        holder.release()
                    }
                }
            }
        }
    }

    @Test
    fun `an approval that meets a link made by hand meanwhile finds it there, bulk or single, and drops no edit silently`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val bulk = shop.id("orders.id") to shop.id("customers.id")
                    val edited = shop.id("orders.total") to shop.id("order_totals.total")
                    val plain = shop.id("customers.email") to shop.id("customers.name")
                    key.suggest(
                        link(LinkKind.REFERENCES, bulk.first, bulk.second),
                        link(LinkKind.DERIVED_FROM, edited.first, edited.second, LinkTransformation.COPY),
                        link(LinkKind.DUPLICATES, plain.first, plain.second),
                    )
                    val (bulkId, editedId, plainId) = key.ids()
                    val person = reviewer()
                    suspend fun <T> racing(kind: LinkKind, edge: Pair<UInt, UInt>, approve: suspend () -> T): T {
                        val holder = shop.holdLinkInsert(kind, edge.first, edge.second)
                        try {
                            return coroutineScope {
                                val approving = async(Dispatchers.IO) { approve() }
                                awaitBlockedBy(holder.pid)
                                holder.commit()
                                approving.await()
                            }
                        } finally {
                            holder.release()
                        }
                    }

                    assertEquals(
                        SuggestionDecisionResponse(1, 0, emptyList()),
                        racing(LinkKind.REFERENCES, bulk) { person.client.approved(listOf(bulkId)) },
                    )
                    // A person who changed the transformation asked for something the link that is there does not have.
                    val edit = SuggestionApproveOneRequest(transformation = LinkTransformation.AGGREGATED)
                    racing(LinkKind.DERIVED_FROM, edited) { person.client.approveOne(editedId, edit) }
                        .assertRefused(HttpStatusCode.Conflict, "already-so")
                    assertEquals("PENDING", status(editedId))
                    assertNull(shop.admin.linksOf(edited.first).single().transformation)
                    // Without an edit nothing is lost: approved, nothing written.
                    assertEquals(
                        HttpStatusCode.NoContent,
                        racing(LinkKind.DUPLICATES, plain) { person.client.approveOne(plainId) }.status,
                    )

                    assertEquals(listOf("APPROVED", "PENDING", "APPROVED"), stored(key).map { it.status })
                    for (asset in listOf(bulk.first, bulk.second, edited.first, plain.first, plain.second)) {
                        assertEquals(0, shop.admin.linkEvents(asset, AssetEventType.LINK_ADDED).size)
                    }
                    assertEquals(listOf(LinkProvenance.USER), shop.admin.linksOf(bulk.first).map { it.provenance })
                    // The refused one is now already so, and approved as that without an edit.
                    assertEquals(SuggestionCondition.ALREADY_SO, shop.list().items.single().condition)
                    assertEquals(HttpStatusCode.NoContent, person.client.approveOne(editedId).status)
                    assertEquals(0, stored(key).count { it.edited })
                }
            }
        }

    @Test
    fun `a person who changes a link that is there already is told so, and one who changes nothing is not`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.total")
                val target = shop.id("order_totals.total")
                key.suggest(link(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY))
                val id = key.ids().single()
                val existing = shop.admin.addLink(LinkKind.DERIVED_FROM, source, target)
                val person = reviewer()

                val edit = SuggestionApproveOneRequest(transformation = LinkTransformation.AGGREGATED)
                person.client.approveOne(id, edit).assertRefused(HttpStatusCode.Conflict, "already-so")
                assertEquals("PENDING", status(id))
                assertEquals(listOf(existing), shop.admin.linksOf(source))

                // The agent's own transformation is no edit, and no edit is a plain approval of what is already so.
                val same = SuggestionApproveOneRequest(transformation = LinkTransformation.COPY)
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, same).status)
                assertEquals(listOf("APPROVED", false), stored(key).single().let { listOf(it.status, it.edited) })
                assertEquals(listOf(existing), shop.admin.linksOf(source))
            }
        }
    }

    @Test
    fun `a revision that is sent is checked for a link as for any suggestion, against its source`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.asset("orders.id")
                key.suggest(link(LinkKind.REFERENCES, source.id, shop.id("customers.id")))
                val id = key.ids().single()
                val person = reviewer()
                val seen = shop.admin.revision(source.id)
                shop.admin.annotateAsset(source, description = "Typed since")

                person.client.approveOne(id, SuggestionApproveOneRequest(revision = seen))
                    .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                assertEquals("PENDING", status(id))
                assertEquals(emptyList(), shop.admin.linksOf(source.id))

                val now = shop.admin.revision(source.id)
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, SuggestionApproveOneRequest(revision = now)).status)
                assertEquals(1, shop.admin.linksOf(source.id).size)
                // A link takes no revision: the one that was sent is still the asset's.
                assertEquals(now, shop.admin.revision(source.id))
            }
        }
    }

    @Test
    fun `a failure while the links are applied takes the metadata half of the same batch back`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val note = "fails-${UUID.randomUUID()}"
                val orders = shop.asset("orders.id")
                key.suggest(
                    SuggestedDescription(orders.id, "Would be written"),
                    link(LinkKind.REFERENCES, shop.id("orders.total"), shop.id("customers.name"), note = note),
                )
                val ids = key.ids()
                val person = reviewer()
                val before = listOf(shop.admin.revision(orders.id), shop.admin.eventCount(orders.id).toLong())

                whileLinksWithNoteFail(note) {
                    // The description is written first, then the link is refused by the database: the whole approval is undone.
                    assertFails { TestSuggestions.service.approve(ids, person.id) }
                }

                assertEquals(before, listOf(shop.admin.revision(orders.id), shop.admin.eventCount(orders.id).toLong()))
                assertNull(shop.admin.assetDetail(orders.id).asset.description)
                assertEquals(listOf("PENDING", "PENDING"), ids.map { status(it) })
                assertEquals(emptyList(), shop.admin.linksOf(shop.id("orders.total")))
                // Nothing else was wrong with them: without the failure the same call goes through.
                assertEquals(SuggestionDecisionResponse(2, 3, emptyList()), person.client.approved(ids))
                assertEquals("Would be written", shop.admin.assetDetail(orders.id).asset.description)
            }
        }
    }

    @Test
    fun `a link suggestion leaves the catalog as it was and a service account cannot approve it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.asset("customers.email")
                val target = shop.asset("customers.name")
                val events = listOf(source.id, target.id).map { shop.admin.eventCount(it) }
                val revisions = listOf(source.id, target.id).map { shop.admin.revision(it) }
                key.suggest(link(LinkKind.DUPLICATES, source.id, target.id))

                assertEquals(emptyList(), shop.admin.linksOf(source.id))
                assertEquals(events, listOf(source.id, target.id).map { shop.admin.eventCount(it) })
                assertEquals(revisions, listOf(source.id, target.id).map { shop.admin.revision(it) })
                assertEquals(1, stored(key).size)
                assertEquals(SuggestionStatus.PENDING.name, stored(key).single().status)
                assertFailsWith<ForbiddenException> {
                    TestSuggestions.service.approve(key.ids(), key.serviceUserId)
                }
                assertEquals(SuggestionStatus.PENDING.name, status(key.ids().single()))
            }
        }
    }
}
