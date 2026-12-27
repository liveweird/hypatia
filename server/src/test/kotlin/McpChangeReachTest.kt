package ch.nokillswit

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetService
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.MetadataEdit
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.integration.AccessOutcome
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.suggestions.SuggestedDescription
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What a key may change of what it sees: `annotate_assets` and the two writes under it. Three databases, one of each: hidden from
 * the key, seen only, and changeable.
 */
class McpChangeReachTest {

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private class Three(
        val admin: HttpClient,
        val adminId: UInt,
        val hidden: DatabaseResponse,
        val seen: DatabaseResponse,
        val changeable: DatabaseResponse,
    ) {
        fun access(scope: IntegrationScope) = KeyAccess(
            scope,
            seesAll = false,
            seesDatabaseIds = listOf(seen.id, changeable.id),
            changesAll = false,
            changesDatabaseIds = listOf(changeable.id),
        )

        /** The reach of [access], as the sign-in of a key would make it. */
        val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(seen.id to false, changeable.id to true))
    }

    private suspend fun ApplicationTestBuilder.three(): Three {
        val (admin, adminId) = catalogAdminAndId()
        return Three(admin, adminId, admin.shopDatabase(), admin.shopDatabase(), admin.shopDatabase())
    }

    private fun email(database: DatabaseResponse) = "${database.name}.public.customers.email"

    private suspend fun Three.emailOf(database: DatabaseResponse): AssetResponse = admin.assetAt(database.id, email(database))

    private suspend fun McpAgent.annotate(vararg items: Map<String, Any?>) = call("annotate_assets", mcpArgs("items" to items.toList()))

    private fun item(path: String, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("path" to path) + (if (fields.isEmpty()) arrayOf("description" to "Said by an agent") else fields)

    /** Suggestions of the key [clientId], whatever their status. */
    private suspend fun suggestionsOf(clientId: UInt): Int = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM suggestions WHERE client_id = ").bind(clientId).long().toInt()
    }

    /** What is stored of the suggestions of the key [clientId], all that a replacement would change. */
    private suspend fun rowsOf(clientId: UInt): List<List<String?>> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT id, status, action, text_value, created_at FROM suggestions WHERE client_id = ").bind(clientId)
            .sql(" ORDER BY id").rows {
                listOf(
                    it.id("id").toString(), it.text("status"), it.text("action"), it.textOrNull("text_value"),
                    it.long("created_at").toString(),
                )
            }
    }

    private fun LogCapture.of(message: String, clientId: UInt) =
        events.filter { it.message == message && it.hasKeyValue("clientId", clientId.toLong()) }

    private fun LogCapture.assertNothingChanged(agent: McpAgent) {
        for (event in listOf("suggestion.created", "asset.metadata_bulk_updated", "asset.metadata_updated")) {
            assertEquals(emptyList(), of(event, agent.clientId), event)
        }
    }

    private fun McpOutcome.assertOutOfReach(path: String) = assertFailed(
        "FORBIDDEN",
        "This key sees $path but may not change it, so nothing of this call was stored.",
    )

    // --- Scope by reach --------------------------------------------------------------------------------------------------------

    @Test
    fun `a read key is refused by its scope, whatever it reaches`() = testApplication {
        enabled()
        val three = three()
        withAuditCapture { capture ->
            withMcpAgent(three.access(IntegrationScope.READ)) { agent ->
                for (database in listOf(three.hidden, three.seen, three.changeable)) {
                    val outcome = agent.annotate(item(email(database)))
                    outcome.assertFailed("FORBIDDEN", "This key has read scope; annotate_assets needs a write-scope key")
                    assertFalse("may not change" in outcome.message, outcome.message)
                }
                assertEquals(emptyList(), capture.of("integration.limit_denied", agent.clientId))
                assertEquals(3, capture.of("integration.scope_denied", agent.clientId).size)
                capture.assertNothingChanged(agent)
            }
        }
    }

    @Test
    fun `a writing key annotates what it may change, is told of what it only sees, and nothing of what it does not`() =
        testApplication {
            enabled()
            val three = three()
            for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
                val trusted = scope == IntegrationScope.TRUSTED
                withAuditCapture { capture ->
                    withMcpAgent(three.access(scope)) { agent ->
                        val hidden = email(three.hidden)
                        agent.annotate(item(hidden)).assertFailed("NOT_FOUND", "No asset at $hidden")
                        val seen = email(three.seen)
                        agent.annotate(item(seen)).assertOutOfReach(seen)
                        // As the caller spelled it, and for the database, the schema and the table as much as for the column.
                        val spelled = listOf(
                            three.seen.name.uppercase(), "${three.seen.name}.PUBLIC", "${three.seen.name}.public.Customers",
                        )
                        for (path in spelled) agent.annotate(item(path)).assertOutOfReach(path)
                        capture.assertNothingChanged(agent)
                        assertEquals(0, suggestionsOf(agent.clientId))

                        val denials = capture.of("integration.limit_denied", agent.clientId)
                        fun value(index: Int, key: String) = denials[index].keyValuePairs.single { it.key == key }.value
                        assertEquals(List(1) { "sees" } + List(4) { "changes" }, denials.indices.map { value(it, "limit") })
                        assertEquals(
                            listOf(three.hidden.id.toLong()) + List(4) { three.seen.id.toLong() },
                            denials.indices.map { value(it, "databaseId") },
                        )
                        assertTrue(denials.all { it.hasKeyValue("tool", "annotate_assets") && it.hasKeyValue("clientName", agent.name) })
                        assertEquals(5, capture.of("integration.mcp_call", agent.clientId).count { it.hasKeyValue("ok", false) })
                        assertEquals(emptyList(), capture.of("integration.scope_denied", agent.clientId))

                        val outcome = agent.annotate(item(email(three.changeable), "description" to "By $scope"))
                        assertFalse(outcome.isError, outcome.message)
                        assertEquals(if (trusted) "applied" else "suggested", outcome.text("mode"))
                        assertEquals(1, outcome.int(if (trusted) "changed" else "suggested"))
                        val event = if (trusted) "asset.metadata_bulk_updated" else "suggestion.created"
                        assertEquals(1, capture.of(event, agent.clientId).size)
                    }
                }
            }
            assertEquals("By TRUSTED", three.admin.assetDetail(three.emailOf(three.changeable).id).asset.description)
            for (database in listOf(three.hidden, three.seen)) {
                assertNull(three.admin.assetDetail(three.emailOf(database).id).asset.description, database.name)
            }
        }

    @Test
    fun `a key that sees every database changes only the chosen ones`() = testApplication {
        enabled()
        val three = three()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val access = KeyAccess(scope, seesAll = true, emptyList(), changesAll = false, listOf(three.changeable.id))
            withMcpAgent(access) { agent ->
                agent.annotate(item(email(three.hidden))).assertOutOfReach(email(three.hidden))
                assertFalse(agent.annotate(item(email(three.changeable), "origin" to "CALCULATED")).isError, scope.name)
            }
        }
    }

    @Test
    fun `a key whose list of changes was emptied changes nothing of what it sees`() = testApplication {
        enabled()
        val three = three()
        val unlisted = three.admin.addDatabase()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val doomed = three.admin.addDatabase()
            val access = KeyAccess(scope, seesAll = true, emptyList(), changesAll = false, listOf(doomed.id))
            val none = KeyAccess(scope, seesAll = false, listOf(three.seen.id), changesAll = false, emptyList())
            withMcpAgent(access) { agent ->
                // Its one chosen database is removed: the list stays chosen, and names none.
                assertEquals(HttpStatusCode.NoContent, three.admin.delete("/api/v1/databases/${doomed.id}").status)
                agent.annotate(item(email(three.changeable))).assertOutOfReach(email(three.changeable))
                agent.annotate(item(three.seen.name)).assertOutOfReach(three.seen.name)
            }
            withMcpAgent(none) { agent ->
                agent.annotate(item(email(three.seen))).assertOutOfReach(email(three.seen))
                agent.annotate(item(unlisted.name)).assertFailed("NOT_FOUND", "No asset at ${unlisted.name}")
                assertEquals(0, suggestionsOf(agent.clientId))
            }
        }
        assertNull(three.admin.assetDetail(three.emailOf(three.seen).id).asset.description)
    }

    // --- The order of answers, and all or none ---------------------------------------------------------------------------------

    @Test
    fun `what is not there comes before what may not be changed, and that before what a value says`() = testApplication {
        enabled()
        val three = three()
        val owner = three.admin.createOwner().key
        val seen = email(three.seen)
        val own = email(three.changeable)
        // Each is refused as a value wherever the asset may be changed.
        val values = listOf<Array<Pair<String, Any?>>>(
            arrayOf("addClassifications" to listOf("no-such-classification")),
            arrayOf("owner" to "no-such-owner"),
            arrayOf("owner" to owner),
            arrayOf("origin" to "NO_SUCH_ORIGIN"),
            arrayOf("description" to "x".repeat(10_001)),
        )
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withMcpAgent(three.access(scope)) { agent ->
                for (fields in values) {
                    agent.annotate(item(own, *fields)).assertFailed("BAD_REQUEST")
                    agent.annotate(item(seen, *fields)).assertOutOfReach(seen)
                    agent.annotate(item(own, *fields), item(seen)).assertOutOfReach(seen)
                }
                for (other in listOf(email(three.hidden), "${three.seen.name}.public.nowhere")) {
                    agent.annotate(item(seen), item(other)).assertFailed("NOT_FOUND", "No asset at $other")
                    agent.annotate(item(other), item(seen)).assertFailed("NOT_FOUND", "No asset at $other")
                }
                // What cannot be read as a call is refused before any path of it is looked at.
                agent.annotate(item(seen, "description" to listOf("a list"))).assertFailed("BAD_REQUEST")
                assertEquals(0, suggestionsOf(agent.clientId))
            }
        }
    }

    @Test
    fun `one asset that may not be changed refuses the whole call`() = testApplication {
        enabled()
        val three = three()
        val own = three.emailOf(three.changeable)
        val events = three.admin.assetEvents(own.id).size
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withAuditCapture { capture ->
                withMcpAgent(three.access(scope)) { agent ->
                    agent.annotate(item(email(three.changeable)), item(email(three.seen))).assertOutOfReach(email(three.seen))
                    agent.annotate(item(email(three.seen)), item(email(three.changeable))).assertOutOfReach(email(three.seen))
                    capture.assertNothingChanged(agent)
                    assertEquals(0, suggestionsOf(agent.clientId))
                }
            }
        }
        assertNull(three.admin.assetDetail(own.id).asset.description)
        assertEquals(events, three.admin.assetEvents(own.id).size)
    }

    @Test
    fun `what would change nothing is refused all the same where the key may not change`() = testApplication {
        enabled()
        val three = three()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withMcpAgent(three.access(scope)) { agent ->
                // Nothing of these databases is described, so an empty description says what the catalog says already.
                agent.annotate(item(email(three.seen), "description" to "")).assertOutOfReach(email(three.seen))
                val own = agent.annotate(item(email(three.changeable), "description" to ""))
                assertEquals(1, own.int("unchanged"), own.message)
            }
        }
    }

    @Test
    fun `a suggestion waiting where the key may no longer change can be neither replaced nor cleared`() = testApplication {
        enabled()
        val three = three()
        val before = KeyAccess(
            IntegrationScope.WRITE,
            seesAll = false,
            seesDatabaseIds = listOf(three.seen.id, three.changeable.id),
            changesAll = true,
            changesDatabaseIds = emptyList(),
        )
        withMcpAgent(before) { agent ->
            val path = email(three.seen)
            assertEquals(1, agent.annotate(item(path, "description" to "First wording")).int("suggested"))
            val waiting = rowsOf(agent.clientId)
            assertContains(waiting.single(), "First wording")
            val lowered = TestIntegrationClients.service.setAccess(agent.clientId, three.access(IntegrationScope.WRITE), revision = 0)
            assertEquals(AccessOutcome.CHANGED, lowered.outcome)
            agent.annotate(item(path, "description" to "Second wording")).assertOutOfReach(path)
            // Where the key may change, clearing it says what the catalog says, and that takes the waiting row back.
            agent.annotate(item(path, "description" to "")).assertOutOfReach(path)
            assertEquals(waiting, rowsOf(agent.clientId))
        }
    }

    // --- The services, without the door ----------------------------------------------------------------------------------------

    @Test
    fun `the direct edit and the suggestion refuse by themselves what the reach does not allow`() = testApplication {
        enabled()
        val three = three()
        val own = three.emailOf(three.changeable)
        val seen = three.emailOf(three.seen)
        val hidden = three.emailOf(three.hidden)
        val assets = AssetService(sharedDatabaseForTests())
        fun edit(asset: AssetResponse) = MetadataEdit(asset.id) { it.copy(description = "By the service") }
        suspend fun direct(vararg of: AssetResponse) = assets.editMetadata(of.map(::edit), three.adminId, three.reach)

        withSuggestingKey { key ->
            suspend fun suggest(vararg of: AssetResponse) = TestSuggestions.service.suggest(
                key.clientId, key.serviceUserId, of.map { SuggestedDescription(it.id, "By the service") }, three.reach,
            )
            val writes: List<suspend (Array<AssetResponse>) -> Any> = listOf({ direct(*it) }, { suggest(*it) })
            for (write in writes) {
                val refused = assertFailsWith<OutOfReachException> { write(arrayOf(own, seen)) }
                assertEquals(three.seen.id, refused.databaseId)
                assertContains(refused.message.orEmpty(), seen.path)
                // A hidden one comes first, wherever it stands, and is not named.
                val unseen = assertFailsWith<OutOfSightException> { write(arrayOf(seen, hidden)) }
                assertEquals(three.hidden.id, unseen.databaseId)
                assertFalse(three.hidden.name in unseen.message.orEmpty(), unseen.message)
                // An unknown one comes before either.
                val unknown = assertFailsWith<NotFoundException> { write(arrayOf(seen, own.copy(id = 2_000_000_000u))) }
                assertFalse(unknown is OutOfSightException, unknown.message)
            }
            // Also what would change nothing: an edit that keeps all as it is, and the clearing of what is not there.
            assertFailsWith<OutOfReachException> {
                assets.editMetadata(listOf(MetadataEdit(seen.id) { it }), three.adminId, three.reach)
            }
            assertFailsWith<OutOfReachException> {
                val nothing = listOf(SuggestedDescription(seen.id, ""))
                TestSuggestions.service.suggest(key.clientId, key.serviceUserId, nothing, three.reach)
            }
            assertEquals(0, suggestionsOf(key.clientId))
            assertNull(three.admin.assetDetail(own.id).asset.description, "none of an edit that was refused")
            suggest(own)
            assertEquals(1, suggestionsOf(key.clientId))
        }
        assertEquals(1, direct(own))
        assertNull(three.admin.assetDetail(seen.id).asset.description)
    }
}
