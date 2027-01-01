package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionRejectRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Writes made while somebody else holds the row of the database they are about, as an import does while it writes: each gives up
 * after about five seconds, says which database, and has changed nothing (`.claude/docs/persistence.md` "Locks and cooperating
 * writers"). The requests that wait are sent at once, so that a test takes one wait and not one for each.
 */
class DatabaseBusyTest {
    private fun busyDetail(database: DatabaseResponse) =
        "The database \"${database.name}\" is being imported or changed. Nothing was changed; try again shortly"

    private suspend fun ApplicationTestBuilder.setUp(vararg overrides: Pair<String, String>): HttpClient {
        configureApp(*overrides)
        startApplication()
        return catalogAdmin()
    }

    private suspend fun holdDatabases(vararg databases: DatabaseResponse, lock: String = "FOR UPDATE") =
        holdLocks("SELECT id FROM databases WHERE id IN (${databases.joinToString { "${it.id}" }}) $lock")

    private suspend fun HttpResponse.assertBusy(database: DatabaseResponse) {
        assertEquals(HttpStatusCode.Conflict, status, bodyAsText())
        val problem = body<ProblemDetail>()
        assertEquals("urn:hypatia:database-busy", problem.type)
        assertEquals(listOf(database.name), problem.databases)
        assertEquals(busyDetail(database), problem.detail)
    }

    /** A shop database with everything a write of the catalog can name: a link, a reference, a decision and suggestions. */
    private class Fixture(
        val database: DatabaseResponse,
        val assets: Map<String, AssetResponse>,
        val link: UInt,
        val reference: UInt,
        val decision: UInt,
        val classification: UInt,
        val suggestions: List<UInt>,
        val rejected: UInt,
    ) {
        fun asset(path: String): AssetResponse = assets.getValue("${database.name}.public.$path")
    }

    private suspend fun HttpClient.fixture(key: SuggestingKey): Fixture {
        val database = shopDatabase()
        val assets = assetsByPath(database.id)
        fun at(path: String) = assets.getValue("${database.name}.public.$path")
        val email = at("customers.email")
        val total = at("orders.total")
        val classification = classificationIds().values.first()
        val marked = AssetMetadataRequest(null, null, null, listOf(classification), email.revision, null)
        assertEquals(HttpStatusCode.NoContent, putJson("/api/v1/assets/${email.id}/metadata", marked).status)
        val link = link(LinkKind.DERIVED_FROM, total.id, email.id)
        link(LinkKind.DERIVED_FROM, at("orders.id").id, email.id)
        val reference = postJson(
            "/api/v1/assets/${at("orders").id}/toadie-references",
            ToadieReferenceRequest(ToadieReferenceKind.USED_BY, "service", "checkout"),
        ).body<ToadieReferenceResponse>().id
        val decision = postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(email.id, total.id, classification))
            .body<LineageExemptionResponse>().id
        key.suggest(
            SuggestedDescription(at("orders").id, "Orders"),
            SuggestedDescription(at("customers").id, "Customers"),
            SuggestedDescription(at("customers.id").id, "Identity"),
            SuggestedDescription(at("orders.customer_id").id, "Who ordered"),
        )
        val ids = key.ids()
        assertEquals(HttpStatusCode.OK, postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(ids.last()))).status)
        return Fixture(database, assets, link, reference, decision, classification, ids.dropLast(1), ids.last())
    }

    /** Everything a write of the fixture could have changed, history included. */
    private suspend fun snapshot(database: DatabaseResponse): List<String> = suspendTransaction(sharedDatabaseForTests()) {
        val id = database.id
        val mine = "SELECT a.id FROM assets a WHERE a.database_id = $id"
        listOf(
            "SELECT concat_ws('|', name, marked_as_deleted) AS v FROM databases WHERE id = $id",
            "SELECT concat_ws('|', id, name, state, revision, description, origin, annotated_at) AS v FROM assets " +
                "WHERE database_id = $id ORDER BY id",
            "SELECT concat_ws('|', asset_id, classification_id) AS v FROM asset_classifications WHERE asset_id IN ($mine) " +
                "ORDER BY asset_id, classification_id",
            "SELECT concat_ws('|', id, note, transformation) AS v FROM asset_links WHERE source_id IN ($mine) ORDER BY id",
            "SELECT concat_ws('|', id, identifier) AS v FROM asset_toadie_references WHERE asset_id IN ($mine) ORDER BY id",
            "SELECT concat_ws('|', id, from_id) AS v FROM lineage_exemptions WHERE to_id IN ($mine) ORDER BY id",
            "SELECT concat_ws('|', id, status, decided_at) AS v FROM suggestions WHERE asset_id IN ($mine) ORDER BY id",
            "SELECT concat_ws('|', count(*), max(id)) AS v FROM asset_events WHERE asset_id IN ($mine)",
        ).flatMap { SqlText(it).rows { row -> row.text("v") } }
    }

    @Test
    fun `every write of an asset, a link or a suggestion gives up on a busy database, names it and changes nothing`() =
        testApplication {
            val admin = setUp()
            withSuggestingKey { key ->
                val f = admin.fixture(key)
                val total = f.asset("orders.total")
                val before = snapshot(f.database)
                val writes: Map<String, suspend () -> HttpResponse> = mapOf(
                    "metadata" to {
                        val edit = AssetMetadataRequest("Edited", null, null, emptyList(), total.revision, null)
                        admin.putJson("/api/v1/assets/${total.id}/metadata", edit)
                    },
                    "bulk" to {
                        val edit = AssetBulkMetadataRequest(listOf(total.id), addClassificationIds = listOf(f.classification))
                        admin.postJson("/api/v1/assets/metadata", edit)
                    },
                    "link create" to {
                        val request = LinkRequest(LinkKind.DUPLICATES, total.id, f.asset("orders.customer_id").id)
                        admin.postJson("/api/v1/links", request)
                    },
                    "link edit" to { admin.putJson("/api/v1/links/${f.link}", LinkUpdateRequest(null, "Edited")) },
                    "link delete" to { admin.delete("/api/v1/links/${f.link}") },
                    "reference add" to {
                        val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, "service", "shop")
                        admin.postJson("/api/v1/assets/${total.id}/toadie-references", request)
                    },
                    "reference remove" to { admin.delete("/api/v1/toadie-references/${f.reference}") },
                    "decide" to {
                        val request = LineageExemptionRequest(f.asset("customers.email").id, f.asset("orders.id").id, f.classification)
                        admin.postJson("/api/v1/lineage/exemptions", request)
                    },
                    "take back" to { admin.delete("/api/v1/lineage/exemptions/${f.decision}") },
                    "approve" to { admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(f.suggestions)) },
                    "approve one" to {
                        admin.postJson("/api/v1/suggestions/${f.suggestions.first()}/approve", SuggestionApproveOneRequest())
                    },
                    "reject" to { admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(f.suggestions)) },
                    "reopen" to { admin.reopen(f.rejected) },
                )
                val holder = holdDatabases(f.database)
                try {
                    coroutineScope {
                        val answers = writes.map { (what, write) -> async(Dispatchers.IO) { what to write() } }
                        awaitBlockedBy(holder.pid)
                        for ((what, response) in answers.awaitAll()) {
                            assertEquals(HttpStatusCode.Conflict, response.status, "$what: ${response.bodyAsText()}")
                            response.assertBusy(f.database)
                        }
                    }
                } finally {
                    holder.release()
                }
                assertEquals(before, snapshot(f.database))
            }
        }

    @Test
    fun `a decision about a flow from another database gives up on that one too, and names it`() = testApplication {
        val admin = setUp()
        withSuggestingKey { key ->
            val source = admin.fixture(key)
            val result = admin.fixture(key)
            val from = source.asset("customers.email").id
            val to = result.asset("orders.customer_id").id
            admin.link(LinkKind.DERIVED_FROM, to, from)
            val request = LineageExemptionRequest(from, to, source.classification)
            val before = snapshot(result.database)
            val holder = holdDatabases(source.database)
            try {
                val refused = admin.postJson("/api/v1/lineage/exemptions", request)
                assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                refused.assertBusy(source.database)
            } finally {
                holder.release()
            }
            assertEquals(before, snapshot(result.database))
            assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/lineage/exemptions", request).status)
        }
    }

    @Test
    fun `an approval of a reference gives up on a publish that writes references, decides nothing and stands in its way with nothing`() =
        testApplication {
            val admin = setUp()
            withSuggestingKey { key ->
                val f = admin.fixture(key)
                val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, "service", "shop")
                key.suggest(SuggestedReferenceRemoval(f.reference), SuggestedReferenceAddition(f.asset("customers").id, request))
                val ids = key.ids().filterNot { it == f.rejected }
                val removal = ids.takeLast(2)
                val before = snapshot(f.database)
                val publish = holdLocks("LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE")
                try {
                    coroutineScope {
                        val answers = listOf(
                            async(Dispatchers.IO) { admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids)) },
                            async(Dispatchers.IO) {
                                admin.postJson("/api/v1/suggestions/${removal.first()}/approve", SuggestionApproveOneRequest())
                            },
                        )
                        awaitBlockedBy(publish.pid)
                        publish.connection.createStatement().use {
                            it.execute("SELECT id FROM asset_toadie_references WHERE id = ${f.reference} FOR UPDATE NOWAIT")
                        }
                        for (response in answers.awaitAll()) {
                            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                            val problem = response.body<ProblemDetail>()
                            assertEquals("urn:hypatia:database-busy", problem.type)
                            assertEquals(emptyList(), problem.databases.orEmpty())
                        }
                    }
                } finally {
                    publish.release()
                }
                assertEquals(before, snapshot(f.database))

                val approved = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))
                assertEquals(ids.size, approved.body<SuggestionDecisionResponse>().decided, approved.bodyAsText())
            }
        }

    @Test
    fun `a person's removal of a reference gives up on a publish that writes references and removes nothing`() = testApplication {
        val admin = setUp()
        val database = admin.shopDatabase()
        val said = admin.sayShop(admin.assetsByPath(database.id).getValue("${database.name}.public.orders").id)
        val before = snapshot(database)
        val publish = holdLocks("LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE")
        try {
            coroutineScope {
                val removal = async(Dispatchers.IO) { admin.delete("/api/v1/toadie-references/$said") }
                awaitBlockedBy(publish.pid)
                val response = removal.await()
                assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                assertEquals("urn:hypatia:database-busy", response.body<ProblemDetail>().type)
            }
        } finally {
            publish.release()
        }
        assertEquals(before, snapshot(database))
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/$said").status)
    }

    @Test
    fun `a save and a removal of a busy database give up, also where edits are what holds it`() = testApplication {
        val admin = setUp()
        val imported = admin.shopDatabase()
        val edited = admin.shopDatabase()
        val before = snapshot(imported) + snapshot(edited)
        val importing = holdDatabases(imported)
        val editing = holdDatabases(edited, lock = "FOR SHARE")
        try {
            coroutineScope {
                val started = TimeSource.Monotonic.markNow()
                val save = async(Dispatchers.IO) {
                    val request = DatabaseRequest(freshName("renamed"), DatabaseEngine.POSTGRESQL, null)
                    admin.putJson("/api/v1/databases/${imported.id}", request)
                }
                val removal = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${edited.id}") }
                awaitBlockedBy(importing.pid)
                awaitBlockedBy(editing.pid)
                save.await().assertBusy(imported)
                removal.await().assertBusy(edited)
                val took = started.elapsedNow()
                // The one wait of five seconds: not cut short, and not left to the statement timeout.
                assertTrue(took >= 4.5.seconds && took < 12.seconds, "took $took")
            }
        } finally {
            importing.release()
            editing.release()
        }
        assertEquals(before, snapshot(imported) + snapshot(edited))
    }

    @Test
    fun `an edit, a decision, a save and a removal succeed when the database is let go within the wait`() = testApplication {
        val admin = setUp()
        withSuggestingKey { key ->
            val edited = admin.shopDatabase()
            val saved = admin.shopDatabase()
            val removed = admin.shopDatabase()
            val assets = admin.assetsByPath(edited.id)
            val orders = assets.getValue("${edited.name}.public.orders")
            key.suggest(SuggestedDescription(assets.getValue("${edited.name}.public.customers").id, "Customers"))
            val holder = holdDatabases(edited, saved, removed)
            try {
                coroutineScope {
                    val edit = async(Dispatchers.IO) {
                        val request = AssetMetadataRequest("Orders", null, null, emptyList(), orders.revision, null)
                        admin.putJson("/api/v1/assets/${orders.id}/metadata", request)
                    }
                    val approval = async(Dispatchers.IO) {
                        admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(key.ids()))
                    }
                    val save = async(Dispatchers.IO) {
                        val request = DatabaseRequest(freshName("renamed"), DatabaseEngine.POSTGRESQL, null)
                        admin.putJson("/api/v1/databases/${saved.id}", request)
                    }
                    val removal = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${removed.id}") }
                    awaitBlockedBy(holder.pid)
                    delay(1.seconds)
                    holder.release()
                    assertEquals(HttpStatusCode.NoContent, edit.await().status)
                    assertEquals(HttpStatusCode.OK, approval.await().status)
                    assertEquals(HttpStatusCode.NoContent, save.await().status)
                    assertEquals(HttpStatusCode.NoContent, removal.await().status)
                }
            } finally {
                holder.release()
            }
        }
    }

    /** The limit is for the database alone: what is locked after it, here the asset's own row, is waited for as before. */
    @Test
    fun `an edit waits for the asset's own row for longer than it waits for a database`() = testApplication {
        val admin = setUp()
        val database = admin.shopDatabase()
        val orders = admin.assetsByPath(database.id).getValue("${database.name}.public.orders")
        val holder = holdLocks("SELECT id FROM assets WHERE id = ${orders.id} FOR UPDATE")
        try {
            coroutineScope {
                val edit = async(Dispatchers.IO) {
                    val request = AssetMetadataRequest("Orders", null, null, emptyList(), orders.revision, null)
                    admin.putJson("/api/v1/assets/${orders.id}/metadata", request)
                }
                awaitBlockedBy(holder.pid)
                delay(6.seconds)
                assertFalse(edit.isCompleted, "the edit gave up on the asset's row")
                holder.release()
                assertEquals(HttpStatusCode.NoContent, edit.await().status)
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `the limit does not stay with the pooled connection, after a wait that ended well or badly`() = testApplication {
        // One connection, so that what is asked afterwards is asked of the very one that waited.
        val admin = setUp("postgres.pool.maxSize" to "1", "postgres.pool.initialSize" to "1")
        val pool = application.attributes[DatabaseKey]
        suspend fun lockTimeout() = suspendTransaction(pool) {
            SqlText("SELECT current_setting('lock_timeout') AS v").rows { it.text("v") }.single()
        }
        suspend fun backend() = suspendTransaction(pool) { SqlText("SELECT pg_backend_pid() AS v").long() }
        val database = admin.shopDatabase()
        val orders = admin.assetsByPath(database.id).getValue("${database.name}.public.orders")
        suspend fun edit(description: String, revision: Long) = admin.putJson(
            "/api/v1/assets/${orders.id}/metadata",
            AssetMetadataRequest(description, null, null, emptyList(), revision, null),
        )
        val before = lockTimeout()
        val connection = backend()
        assertEquals(HttpStatusCode.NoContent, edit("Orders", orders.revision).status)
        assertEquals(before, lockTimeout())
        val holder = holdDatabases(database)
        try {
            coroutineScope {
                val busy = async(Dispatchers.IO) { edit("Again", orders.revision + 1) }
                awaitBlockedBy(holder.pid)
                busy.await().assertBusy(database)
            }
        } finally {
            holder.release()
        }
        assertEquals(before, lockTimeout())
        assertEquals(connection, backend(), "the connection was replaced, so nothing was proven about it")
    }

    private fun McpOutcome.assertBusy(database: DatabaseResponse) = assertFailed("BUSY", busyDetail(database))

    /** A person says that [asset] is the service `shop` of Toadie. */
    private suspend fun HttpClient.sayShop(asset: UInt): UInt = postJson(
        "/api/v1/assets/$asset/toadie-references",
        ToadieReferenceRequest(ToadieReferenceKind.SAME, "service", "shop"),
    ).body<ToadieReferenceResponse>().id

    private fun reference(path: String) =
        mapOf("path" to path, "kind" to "SAME", "blueprint" to "service", "identifier" to "checkout")

    private fun annotation(path: String) = mcpArgs("items" to listOf(mapOf("path" to path, "description" to "By an agent")))

    @Test
    fun `a tool answers BUSY, names the database and stores nothing, whether it applies or suggests`() = testApplication {
        val admin = setUp()
        val database = admin.shopDatabase()
        val assets = admin.assetsByPath(database.id)
        fun path(of: String) = "${database.name}.public.$of"
        val link = admin.link(LinkKind.DERIVED_FROM, assets.getValue(path("orders.total")).id, assets.getValue(path("customers.id")).id)
        val said = admin.sayShop(assets.getValue(path("orders")).id)
        withMcpAgent(IntegrationScope.TRUSTED) { trusted ->
            withMcpAgent(IntegrationScope.WRITE) { writer ->
                val waiting = writer.call("annotate_assets", annotation(path("customers")))
                assertEquals(1, waiting.int("suggested"))
                val ids = writer.call("list_suggestions").items.map { it.getValue("id").toString().toInt() }
                val before = snapshot(database)
                val holder = holdDatabases(database)
                try {
                    coroutineScope {
                        // Four at most are answered at once.
                        val answers = listOf(
                            async(Dispatchers.IO) { trusted.call("annotate_assets", annotation(path("orders"))) },
                            async(Dispatchers.IO) { writer.call("annotate_assets", annotation(path("orders"))) },
                            async(Dispatchers.IO) { trusted.call("remove_link", mcpArgs("linkId" to link.toLong())) },
                            async(Dispatchers.IO) { writer.call("withdraw_suggestions", mcpArgs("ids" to ids)) },
                        )
                        awaitBlockedBy(holder.pid)
                        answers.awaitAll().forEach { it.assertBusy(database) }
                    }
                    coroutineScope {
                        val adding = mcpArgs("items" to listOf(reference(path("customers"))))
                        val removing = mcpArgs("referenceId" to said.toLong())
                        val answers = listOf(trusted, writer).flatMap { agent ->
                            listOf(
                                async(Dispatchers.IO) { agent.call("add_toadie_references", adding) },
                                async(Dispatchers.IO) { agent.call("remove_toadie_reference", removing) },
                            )
                        }
                        awaitBlockedBy(holder.pid)
                        answers.awaitAll().forEach { it.assertBusy(database) }
                    }
                } finally {
                    holder.release()
                }
                assertEquals(before, snapshot(database))
            }
        }
    }

    @Test
    fun `a key neither waits for a database it does not see nor is told its name`() = testApplication {
        val admin = setUp()
        val seen = admin.shopDatabase()
        val hidden = admin.shopDatabase()
        val hiddenAssets = admin.assetsByPath(hidden.id)
        fun hiddenPath(of: String) = "${hidden.name}.public.$of"
        fun hiddenAsset(of: String) = hiddenAssets.getValue(hiddenPath(of))
        val link = admin.link(LinkKind.DERIVED_FROM, hiddenAsset("orders.total").id, hiddenAsset("customers.id").id)
        val said = admin.sayShop(hiddenAsset("orders").id)
        fun access(scope: IntegrationScope) =
            KeyAccess(scope, seesAll = false, seesDatabaseIds = listOf(seen.id), changesAll = true, changesDatabaseIds = emptyList())
        withMcpAgent(access(IntegrationScope.TRUSTED)) { trusted ->
            withMcpAgent(access(IntegrationScope.WRITE)) { writer ->
                // Waiting since the key still saw the database.
                TestSuggestions.service.suggest(
                    writer.clientId, writer.serviceUserId,
                    listOf(SuggestedDescription(hiddenAsset("orders").id, "Orders")), Reach.EVERYTHING,
                )
                val waiting = suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("SELECT id FROM suggestions WHERE client_id = ").bind(writer.clientId).long()
                }
                val holder = holdDatabases(hidden)
                try {
                    val started = TimeSource.Monotonic.markNow()
                    for (agent in listOf(trusted, writer)) {
                        val across = mapOf(
                            "kind" to "DERIVED_FROM",
                            "source" to "${seen.name}.public.orders.total",
                            "target" to hiddenPath("customers.id"),
                        )
                        val correction = mapOf("linkId" to link.toLong(), "note" to "Corrected")
                        val calls = listOf(
                            "annotate_assets" to annotation(hiddenPath("orders")),
                            "add_links" to mcpArgs("links" to listOf(across)),
                            "update_links" to mcpArgs("links" to listOf(correction)),
                            "remove_link" to mcpArgs("linkId" to link.toLong()),
                            "add_toadie_references" to mcpArgs("items" to listOf(reference(hiddenPath("orders")))),
                            "remove_toadie_reference" to mcpArgs("referenceId" to said.toLong()),
                        )
                        for ((tool, arguments) in calls) {
                            val outcome = agent.call(tool, arguments)
                            outcome.assertFailed("NOT_FOUND")
                            // A path says what the key wrote itself; a link it names by number says nothing of the database.
                            val byNumber = tool in setOf("remove_link", "update_links", "remove_toadie_reference")
                            if (byNumber) assertFalse(hidden.name in outcome.message, tool)
                        }
                    }
                    val withdrawn = writer.call("withdraw_suggestions", mcpArgs("ids" to listOf(waiting)))
                    assertFalse(withdrawn.isError, withdrawn.message)
                    assertEquals(0, withdrawn.int("withdrawn"))
                    // Thirteen calls, none of which waited: one wait alone is five seconds.
                    assertTrue(started.elapsedNow() < 4.5.seconds, "took ${started.elapsedNow()}")
                } finally {
                    holder.release()
                }
            }
        }
    }
}
