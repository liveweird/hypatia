package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkChange
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkService
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkChange
import ch.nokillswit.suggestions.SuggestedLinkRemoval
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What a key may do to links: `add_links`, `update_links`, `remove_link` and the writes under them. Three databases, one of each:
 * hidden from the key, seen only, and changeable.
 */
class McpLinkReachTest {

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private enum class At { HIDDEN, SEEN, CHANGEABLE }

    private class Three(
        val admin: HttpClient,
        val adminId: UInt,
        val databases: Map<At, DatabaseResponse>,
        private val assets: Map<At, Map<String, AssetResponse>>,
    ) {
        fun database(at: At) = databases.getValue(at)

        fun path(at: At, path: String) = "${database(at).name}.public.$path"

        fun asset(at: At, path: String) = assets.getValue(at).getValue(path(at, path))

        /** Where a link of a test starts, and where it ends: two columns, so that one database can hold both. */
        fun source(at: At) = path(at, "customers.email")

        fun target(at: At) = path(at, "orders.total")

        fun request(kind: LinkKind, source: At, target: At) =
            LinkRequest(kind, asset(source, "customers.email").id, asset(target, "orders.total").id)

        fun access(scope: IntegrationScope) = KeyAccess(
            scope,
            seesAll = false,
            seesDatabaseIds = listOf(database(At.SEEN).id, database(At.CHANGEABLE).id),
            changesAll = false,
            changesDatabaseIds = listOf(database(At.CHANGEABLE).id),
        )

        /** The reach of [access], as the sign-in of a key would make it. */
        val reach: Reach
            get() = Reach.of(
                seesAll = false,
                changesAll = false,
                listed = mapOf(database(At.SEEN).id to false, database(At.CHANGEABLE).id to true),
            )
    }

    private suspend fun ApplicationTestBuilder.three(): Three {
        val (admin, adminId) = catalogAdminAndId()
        val databases = At.entries.associateWith { admin.shopDatabase() }
        return Three(admin, adminId, databases, databases.mapValues { admin.assetsByPath(it.value.id) })
    }

    /** What the rule says of a link of [kind] that starts in [source] and ends in [target]: an error code, or null. */
    private fun refusal(kind: LinkKind, source: At, target: At): String? = when {
        source == At.HIDDEN || target == At.HIDDEN -> "NOT_FOUND"
        source == At.CHANGEABLE || (kind == LinkKind.DUPLICATES && target == At.CHANGEABLE) -> null
        else -> "FORBIDDEN"
    }

    private val combinations = LinkKind.entries.flatMap { kind ->
        At.entries.flatMap { source -> At.entries.map { target -> Triple(kind, source, target) } }
    }

    private fun link(kind: LinkKind, source: String, target: String, vararg more: Pair<String, Any?>): Map<String, Any?> =
        mapOf("kind" to kind.name, "source" to source, "target" to target) + more

    private suspend fun McpAgent.addLinks(vararg links: Map<String, Any?>) = call("add_links", mcpArgs("links" to links.toList()))

    private suspend fun McpAgent.removeLink(id: UInt) = call("remove_link", mcpArgs("linkId" to id.toLong()))

    private fun corrections(vararg ids: UInt) = mcpArgs("links" to ids.map { mapOf("linkId" to it.toLong(), "note" to "Corrected") })

    private suspend fun McpAgent.correct(vararg ids: UInt) = call("update_links", corrections(*ids))

    private fun McpOutcome.assertOutOfReach(path: String) = assertFailed(
        "FORBIDDEN",
        "This key sees $path but may not change it, so nothing of this call was stored.",
    )

    private suspend fun suggestionsOf(clientId: UInt): Int = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM suggestions WHERE client_id = ").bind(clientId).long().toInt()
    }

    /** The links that start in one of the three databases, the declared ones included. */
    private suspend fun Three.storedLinks(): Int = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE a.database_id = ")
            .bindAnyId(databases.values.map { it.id }).long().toInt()
    }

    private suspend fun Three.entered(request: LinkRequest): LinkResponse {
        val response = admin.postJson("/api/v1/links", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    /** The foreign key the shop schema brings, from `orders.customer_id`. */
    private suspend fun Three.declared(at: At): LinkResponse {
        val column = asset(at, "orders.customer_id")
        return admin.get("/api/v1/assets/${column.id}/links").body<LinkList>().items.single { it.provenance == LinkProvenance.DATABASE }
    }

    private fun LogCapture.of(message: String, clientId: UInt) =
        events.filter { it.message == message && it.hasKeyValue("clientId", clientId.toLong()) }

    private fun LogCapture.denials(clientId: UInt): List<Pair<Any?, Any?>> = of("integration.limit_denied", clientId).map { event ->
        event.keyValuePairs.single { it.key == "limit" }.value to event.keyValuePairs.single { it.key == "databaseId" }.value
    }

    /** The audit's word for a refusal: which limit, and of which database. The hidden end comes first, then where the link starts. */
    private fun Three.denial(code: String, source: At): Pair<Any?, Any?> =
        if (code == "NOT_FOUND") "sees" to database(At.HIDDEN).id.toLong() else "changes" to database(source).id.toLong()

    // --- The rule --------------------------------------------------------------------------------------------------------------

    @Test
    fun `where a link starts must be changeable, either end of a duplicate, and both ends seen`() {
        fun end(database: UInt) = AssetRef(
            id = database, kind = ch.nokillswit.catalog.AssetKind.COLUMN, name = "c", path = "db$database.s.t.c",
            state = AssetState.ACTIVE, databaseId = database, schemaId = null, tableId = null,
        )
        // Sees 1 and 2 (changes 1); and, apart from it, sees everything and changes 1.
        val some = Reach.of(seesAll = false, changesAll = false, listed = mapOf(1u to true, 2u to false))
        val all = Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true))
        for (kind in LinkKind.entries) {
            for (reach in listOf(some, all)) {
                reach.requireLinkChange(kind, end(1u), end(2u))
                reach.requireLinkChange(kind, end(1u), end(1u))
                val refused = assertFailsWith<OutOfReachException> { reach.requireLinkChange(kind, end(2u), end(2u)) }
                assertEquals(2u, refused.databaseId)
                assertContains(refused.message.orEmpty(), "db2.s.t.c")
                Reach.EVERYTHING.requireLinkChange(kind, end(2u), end(3u))
            }
            for ((source, target) in listOf(1u to 3u, 3u to 1u, 2u to 3u)) {
                val unseen = assertFailsWith<OutOfSightException> { some.requireLinkChange(kind, end(source), end(target)) }
                assertEquals(3u, unseen.databaseId)
            }
        }
        for (kind in listOf(LinkKind.REFERENCES, LinkKind.DERIVED_FROM)) {
            assertEquals(2u, assertFailsWith<OutOfReachException> { some.requireLinkChange(kind, end(2u), end(1u)) }.databaseId)
        }
        some.requireLinkChange(LinkKind.DUPLICATES, end(2u), end(1u))
    }

    // --- add_links -------------------------------------------------------------------------------------------------------------

    @Test
    fun `add_links takes each kind from what the key may change, and a duplicate with either end`() = testApplication {
        enabled()
        val three = three()
        val before = three.storedLinks()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val trusted = scope == IntegrationScope.TRUSTED
            withAuditCapture { capture ->
                withMcpAgent(three.access(scope)) { agent ->
                    val denied = mutableListOf<Pair<Any?, Any?>>()
                    var taken = 0
                    for ((kind, source, target) in combinations) {
                        val what = "$scope $kind $source $target"
                        val outcome = agent.addLinks(link(kind, three.source(source), three.target(target)))
                        val code = refusal(kind, source, target)
                        if (code == null) {
                            assertFalse(outcome.isError, "$what: ${outcome.message}")
                            assertEquals(1, outcome.int(if (trusted) "added" else "suggested"), what)
                            taken++
                            continue
                        }
                        denied += three.denial(code, source)
                        if (code == "FORBIDDEN") {
                            outcome.assertOutOfReach(three.source(source))
                        } else {
                            val hidden = if (source == At.HIDDEN) three.source(source) else three.target(target)
                            outcome.assertFailed("NOT_FOUND", "No asset at $hidden")
                        }
                    }
                    assertEquals(7, taken, "two of each directed kind and three duplicates")
                    assertEquals(denied, capture.denials(agent.clientId))
                    assertEquals(if (trusted) 0 else taken, suggestionsOf(agent.clientId))
                    assertEquals(if (trusted) taken else 0, capture.of("link.created", agent.clientId).size)
                    assertEquals(before + if (trusted) taken else 0, three.storedLinks())
                }
            }
        }
    }

    @Test
    fun `one link that may not be added refuses the whole call, before its values and whatever is there already`() = testApplication {
        enabled()
        val three = three()
        val seen = three.source(At.SEEN)
        val own = three.source(At.CHANGEABLE)
        three.entered(three.request(LinkKind.DERIVED_FROM, At.SEEN, At.SEEN))
        val there = link(LinkKind.DERIVED_FROM, seen, three.target(At.SEEN))
        val fine = link(LinkKind.DERIVED_FROM, own, three.target(At.SEEN))
        val hidden = link(LinkKind.DERIVED_FROM, own, three.target(At.HIDDEN))
        // Each is refused as a value wherever the link may be added.
        val values: List<(String) -> Map<String, Any?>> = listOf(
            { link(LinkKind.DUPLICATES, it, it) },
            { link(LinkKind.REFERENCES, it, three.target(At.SEEN), "transformation" to LinkTransformation.COPY.name) },
            { link(LinkKind.DERIVED_FROM, it, three.target(At.SEEN), "note" to "x".repeat(2_001)) },
            { link(LinkKind.DERIVED_FROM, it, three.target(At.SEEN), "note" to "a\u202Eb") },
            { link(LinkKind.DERIVED_FROM, it, three.path(At.SEEN, "orders")) },
        )
        val events = three.admin.assetEvents(three.asset(At.SEEN, "orders.total").id).size
        val links = three.storedLinks()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withAuditCapture { capture ->
                withMcpAgent(three.access(scope)) { agent ->
                    for (value in values) {
                        agent.addLinks(value(own)).assertFailed("BAD_REQUEST")
                        agent.addLinks(value(seen)).assertOutOfReach(seen)
                        agent.addLinks(value(own), there).assertOutOfReach(seen)
                    }
                    // A kind that is none is a call that cannot be read, before any path of it is looked at.
                    agent.addLinks(there, mapOf("kind" to "NO_SUCH", "source" to seen, "target" to own)).assertFailed("BAD_REQUEST")
                    agent.addLinks(there).assertOutOfReach(seen)
                    for (batch in listOf(listOf(fine, there), listOf(there, fine))) {
                        agent.addLinks(*batch.toTypedArray()).assertOutOfReach(seen)
                    }
                    for (batch in listOf(listOf(there, hidden), listOf(hidden, there), listOf(fine, hidden))) {
                        agent.addLinks(*batch.toTypedArray()).assertFailed("NOT_FOUND", "No asset at ${three.target(At.HIDDEN)}")
                    }
                    assertEquals(0, suggestionsOf(agent.clientId))
                    assertEquals(emptyList(), capture.of("link.created", agent.clientId))
                    assertEquals(emptyList(), capture.of("suggestion.created", agent.clientId))
                    assertEquals(links, three.storedLinks())
                }
            }
        }
        assertEquals(events, three.admin.assetEvents(three.asset(At.SEEN, "orders.total").id).size)
    }

    // --- remove_link -----------------------------------------------------------------------------------------------------------

    @Test
    fun `remove_link takes a link by the same rule, and one with a hidden end is one that is not there`() = testApplication {
        enabled()
        val three = three()
        val entered = combinations.associateWith { (kind, source, target) -> three.entered(three.request(kind, source, target)) }
        val missing = 2_000_000_000u
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val trusted = scope == IntegrationScope.TRUSTED
            withAuditCapture { capture ->
                withMcpAgent(three.access(scope)) { agent ->
                    suspend fun whole(id: UInt) = agent.answer("remove_link", mcpArgs("linkId" to id.toLong()))
                    val nothing = whole(missing)
                    agent.removeLink(missing).assertFailed("NOT_FOUND", "Link not found")
                    assertEquals(emptyList(), capture.denials(agent.clientId), "a link that is not there is no denial")

                    val denied = mutableListOf<Pair<Any?, Any?>>()
                    var taken = 0
                    for ((combination, link) in entered) {
                        val (kind, source, target) = combination
                        val what = "$scope $kind $source $target"
                        // Where a duplicate starts is its stored source, whichever end was named first when it was entered.
                        val starts = At.entries.single { link.source.databaseId == three.database(it).id }
                        when (val code = refusal(kind, source, target)) {
                            "NOT_FOUND" -> {
                                assertEquals(nothing, whole(link.id), what)
                                denied += three.denial(code, starts)
                            }
                            "FORBIDDEN" -> {
                                agent.removeLink(link.id).assertOutOfReach(link.source.path)
                                denied += three.denial(code, starts)
                            }
                            else -> {
                                val outcome = agent.removeLink(link.id)
                                assertFalse(outcome.isError, "$what: ${outcome.message}")
                                if (trusted) {
                                    assertEquals("applied", outcome.text("mode"), what)
                                } else {
                                    assertEquals(1, outcome.int("suggested"), what)
                                }
                                taken++
                            }
                        }
                    }
                    assertEquals(7, taken)

                    // A link a database declares: hidden before all, then what may not be changed, and only then the conflict.
                    assertEquals(nothing, whole(three.declared(At.HIDDEN).id))
                    denied += three.denial("NOT_FOUND", At.HIDDEN)
                    val declared = three.declared(At.SEEN)
                    agent.removeLink(declared.id).assertOutOfReach(declared.source.path)
                    denied += three.denial("FORBIDDEN", At.SEEN)
                    agent.removeLink(three.declared(At.CHANGEABLE).id)
                        .assertFailed("CONFLICT", "The link comes from the database")

                    assertEquals(denied, capture.denials(agent.clientId))
                    assertEquals(if (trusted) 0 else taken, suggestionsOf(agent.clientId))
                    assertEquals(if (trusted) taken else 0, capture.of("link.deleted", agent.clientId).size)
                }
            }
        }
        for ((combination, link) in entered) {
            val (kind, source, target) = combination
            val status = if (refusal(kind, source, target) == null) HttpStatusCode.NotFound else HttpStatusCode.OK
            assertEquals(status, three.admin.get("/api/v1/links/${link.id}").status, "$combination")
        }
    }

    @Test
    fun `update_links takes a link by the same rule, and one with a hidden end is one that is not there`() = testApplication {
        enabled()
        val three = three()
        val entered = combinations.associateWith { (kind, source, target) -> three.entered(three.request(kind, source, target)) }
        val missing = 2_000_000_000u
        fun lineage(source: At, target: At) = entered.getValue(Triple(LinkKind.DERIVED_FROM, source, target))
        val changeable = lineage(At.CHANGEABLE, At.SEEN)
        val forbidden = lineage(At.SEEN, At.CHANGEABLE)
        val unseen = lineage(At.CHANGEABLE, At.HIDDEN)
        val declaredHidden = three.declared(At.HIDDEN)
        val declaredSeen = three.declared(At.SEEN)
        val declaredOwn = three.declared(At.CHANGEABLE)
        val allowed = entered.filterKeys { (kind, source, target) -> refusal(kind, source, target) == null }.values.map { it.id }
        assertEquals(7, allowed.size)
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val trusted = scope == IntegrationScope.TRUSTED
            withAuditCapture { capture ->
                withMcpAgent(three.access(scope)) { agent ->
                    suspend fun whole(vararg ids: UInt) = agent.answer("update_links", corrections(*ids))
                    val nothing = whole(missing)
                    agent.correct(missing).assertFailed("NOT_FOUND", "Link not found")
                    assertEquals(emptyList(), capture.denials(agent.clientId), "a link that is not there is no denial")

                    val denied = mutableListOf<Pair<Any?, Any?>>()
                    for ((combination, found) in entered) {
                        val (kind, source, target) = combination
                        val starts = At.entries.single { found.source.databaseId == three.database(it).id }
                        // The changeable ones go in one call, below.
                        val code = refusal(kind, source, target) ?: continue
                        if (code == "NOT_FOUND") {
                            assertEquals(nothing, whole(found.id), "$scope $combination")
                        } else {
                            agent.correct(found.id).assertOutOfReach(found.source.path)
                        }
                        denied += three.denial(code, starts)
                    }

                    // One link of a call that may not be changed refuses all of it, and a hidden one is said before it.
                    assertEquals(nothing, whole(changeable.id, unseen.id))
                    assertEquals(nothing, whole(forbidden.id, unseen.id))
                    denied += three.denial("NOT_FOUND", At.CHANGEABLE)
                    denied += three.denial("NOT_FOUND", At.CHANGEABLE)
                    agent.correct(changeable.id, forbidden.id).assertOutOfReach(forbidden.source.path)
                    denied += three.denial("FORBIDDEN", At.SEEN)
                    // A link a database declares: hidden before all, then what may not be changed, and only then the conflict.
                    assertEquals(nothing, whole(declaredHidden.id))
                    denied += three.denial("NOT_FOUND", At.HIDDEN)
                    agent.correct(declaredSeen.id).assertOutOfReach(declaredSeen.source.path)
                    denied += three.denial("FORBIDDEN", At.SEEN)
                    agent.correct(changeable.id, declaredOwn.id).assertFailed("CONFLICT", "The link comes from the database")

                    assertEquals(denied, capture.denials(agent.clientId))
                    assertEquals(0, suggestionsOf(agent.clientId))
                    assertEquals(0, capture.of("link.updated", agent.clientId).size)

                    val outcome = agent.correct(*allowed.toUIntArray())
                    assertFalse(outcome.isError, "$scope: ${outcome.message}")
                    assertEquals(7, outcome.int(if (trusted) "changed" else "suggested"))
                    assertEquals(if (trusted) 0 else 7, suggestionsOf(agent.clientId))
                    assertEquals(if (trusted) 7 else 0, capture.of("link.updated", agent.clientId).size)
                }
            }
        }
        for (found in entered.values) {
            val note = three.admin.get("/api/v1/links/${found.id}").body<LinkResponse>().note
            assertEquals("Corrected".takeIf { found.id in allowed }, note, "${found.source.path} ${found.target.path}")
        }
    }

    @Test
    fun `a key that sees everything and changes one database starts links only there`() = testApplication {
        enabled()
        val three = three()
        // It ends where the key may change, and starts where it may not.
        val elsewhere = three.entered(three.request(LinkKind.DERIVED_FROM, At.SEEN, At.CHANGEABLE))
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val trusted = scope == IntegrationScope.TRUSTED
            val access = KeyAccess(
                scope,
                seesAll = true,
                seesDatabaseIds = emptyList(),
                changesAll = false,
                changesDatabaseIds = listOf(three.database(At.CHANGEABLE).id),
            )
            // A kind for each scope, so that neither meets what the other entered.
            val kind = if (trusted) LinkKind.REFERENCES else LinkKind.DERIVED_FROM
            val own = three.entered(three.request(kind, At.CHANGEABLE, At.HIDDEN))
            val links = three.storedLinks()
            withMcpAgent(access) { agent ->
                agent.removeLink(elsewhere.id).assertOutOfReach(elsewhere.source.path)
                for (source in listOf(At.HIDDEN, At.SEEN)) {
                    agent.addLinks(link(kind, three.source(source), three.target(At.CHANGEABLE)))
                        .assertOutOfReach(three.source(source))
                }
                assertEquals(links, three.storedLinks())
                assertEquals(0, suggestionsOf(agent.clientId))

                val removed = agent.removeLink(own.id)
                val added = agent.addLinks(link(kind, three.source(At.CHANGEABLE), three.target(At.SEEN)))
                for (outcome in listOf(removed, added)) {
                    assertFalse(outcome.isError, "$scope: ${outcome.message}")
                    assertEquals(if (trusted) "applied" else "suggested", outcome.text("mode"))
                }
                assertEquals(if (trusted) 0 else 2, suggestionsOf(agent.clientId))
                val status = if (trusted) HttpStatusCode.NotFound else HttpStatusCode.OK
                assertEquals(status, three.admin.get("/api/v1/links/${own.id}").status)
            }
        }
    }

    @Test
    fun `a link with an end that left its database is judged by the same rule first`() = testApplication {
        enabled()
        val three = three()
        val own = three.entered(three.request(LinkKind.DERIVED_FROM, At.CHANGEABLE, At.SEEN))
        val seen = three.entered(three.request(LinkKind.DERIVED_FROM, At.SEEN, At.CHANGEABLE))
        val hidden = three.entered(three.request(LinkKind.DERIVED_FROM, At.CHANGEABLE, At.HIDDEN))
        // `orders.total`, where all three end, leaves each of the three databases.
        val orders = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filterNot { it.name == "total" })
        val without = shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, orders, ORDER_TOTALS_VIEW))
        for (at in At.entries) three.admin.importSchemas(three.database(at).id, without)

        withMcpAgent(three.access(IntegrationScope.WRITE)) { agent ->
            agent.removeLink(hidden.id).assertFailed("NOT_FOUND", "Link not found")
            agent.removeLink(seen.id).assertOutOfReach(seen.source.path)
            agent.removeLink(own.id).assertFailed("BAD_REQUEST", "is no longer in its database")
            assertEquals(0, suggestionsOf(agent.clientId))
        }
        withMcpAgent(three.access(IntegrationScope.TRUSTED)) { agent ->
            agent.removeLink(hidden.id).assertFailed("NOT_FOUND", "Link not found")
            agent.removeLink(seen.id).assertOutOfReach(seen.source.path)
            assertFalse(agent.removeLink(own.id).isError)
        }
        assertEquals(HttpStatusCode.NotFound, three.admin.get("/api/v1/links/${own.id}").status)
    }

    @Test
    fun `add_links judges a link of two tables as one of two columns`() = testApplication {
        enabled()
        val three = three()
        fun lineage(source: At, target: At) =
            link(LinkKind.DERIVED_FROM, three.path(source, "orders"), three.path(target, "customers"))
        withMcpAgent(three.access(IntegrationScope.TRUSTED)) { agent ->
            agent.addLinks(lineage(At.CHANGEABLE, At.HIDDEN))
                .assertFailed("NOT_FOUND", "No asset at ${three.path(At.HIDDEN, "customers")}")
            agent.addLinks(lineage(At.SEEN, At.CHANGEABLE)).assertOutOfReach(three.path(At.SEEN, "orders"))
            val added = agent.addLinks(lineage(At.CHANGEABLE, At.SEEN))
            assertFalse(added.isError, added.message)
            assertEquals(1, added.int("added"))
        }
    }

    // --- The services, without the door ----------------------------------------------------------------------------------------

    @Test
    fun `the link writes and the suggestion refuse by themselves what the reach does not allow`() = testApplication {
        enabled()
        val three = three()
        val service = LinkService(sharedDatabaseForTests())
        val hidden = three.entered(three.request(LinkKind.DERIVED_FROM, At.CHANGEABLE, At.HIDDEN))
        val seen = three.entered(three.request(LinkKind.DERIVED_FROM, At.SEEN, At.CHANGEABLE))
        val links = three.storedLinks()
        suspend fun create(vararg of: LinkRequest) =
            service.create(of.toList(), LinkProvenance.AGENT, three.adminId, three.reach, skipExisting = false)

        fun assertUnseen(failure: OutOfSightException) {
            assertEquals(three.database(At.HIDDEN).id, failure.databaseId)
            assertFalse(three.database(At.HIDDEN).name in failure.message.orEmpty(), failure.message)
        }
        val intoHidden = three.request(LinkKind.REFERENCES, At.CHANGEABLE, At.HIDDEN)
        val fromSeen = three.request(LinkKind.REFERENCES, At.SEEN, At.CHANGEABLE)
        // A table and a column do not join, and the link is there already: neither is said before what may not be changed.
        val unfit = LinkRequest(LinkKind.DERIVED_FROM, fromSeen.sourceId, three.asset(At.SEEN, "orders").id)
        val duplicate = three.request(LinkKind.DERIVED_FROM, At.SEEN, At.CHANGEABLE)

        assertUnseen(assertFailsWith<OutOfSightException> { create(fromSeen, intoHidden) })
        for (refused in listOf(fromSeen, unfit, duplicate)) {
            assertEquals(three.database(At.SEEN).id, assertFailsWith<OutOfReachException> { create(refused) }.databaseId)
        }

        assertUnseen(assertFailsWith<OutOfSightException> { service.read(hidden.id, three.reach) })
        assertEquals(seen, service.read(seen.id, three.reach))
        assertNull(service.read(2_000_000_000u, three.reach))
        val declared = At.entries.associateWith { three.declared(it) }

        suspend fun delete(id: UInt) = service.delete(id, three.adminId, three.reach)
        assertUnseen(assertFailsWith<OutOfSightException> { delete(hidden.id) })
        assertUnseen(assertFailsWith<OutOfSightException> { delete(declared.getValue(At.HIDDEN).id) })
        assertFailsWith<OutOfReachException> { delete(seen.id) }
        assertFailsWith<OutOfReachException> { delete(declared.getValue(At.SEEN).id) }
        assertFailsWith<ConflictException> { delete(declared.getValue(At.CHANGEABLE).id) }

        suspend fun update(vararg ids: UInt) =
            service.updateMany(ids.map { LinkChange(it, note = "Corrected") }, three.adminId, three.reach)
        assertUnseen(assertFailsWith<OutOfSightException> { update(seen.id, hidden.id) })
        assertUnseen(assertFailsWith<OutOfSightException> { update(declared.getValue(At.HIDDEN).id) })
        assertFailsWith<OutOfReachException> { update(seen.id) }
        assertFailsWith<OutOfReachException> { update(declared.getValue(At.SEEN).id) }
        assertFailsWith<ConflictException> { update(declared.getValue(At.CHANGEABLE).id) }

        withSuggestingKey { key ->
            suspend fun suggest(vararg of: SuggestedFact) =
                TestSuggestions.service.suggest(key.clientId, key.serviceUserId, of.toList(), three.reach)
            assertUnseen(assertFailsWith<OutOfSightException> { suggest(SuggestedLink(fromSeen), SuggestedLink(intoHidden)) })
            for (refused in listOf(fromSeen, unfit, duplicate)) {
                assertFailsWith<OutOfReachException> { suggest(SuggestedLink(refused)) }
            }
            assertUnseen(assertFailsWith<OutOfSightException> { suggest(SuggestedLinkRemoval(hidden.id)) })
            assertUnseen(
                assertFailsWith<OutOfSightException> { suggest(SuggestedLinkRemoval(declared.getValue(At.HIDDEN).id)) },
            )
            assertFailsWith<OutOfReachException> { suggest(SuggestedLinkRemoval(seen.id)) }
            assertFailsWith<OutOfReachException> { suggest(SuggestedLinkRemoval(declared.getValue(At.SEEN).id)) }
            assertFailsWith<ConflictException> { suggest(SuggestedLinkRemoval(declared.getValue(At.CHANGEABLE).id)) }
            suspend fun correct(id: UInt) = suggest(SuggestedLinkChange(LinkChange(id, note = "Corrected")))
            assertUnseen(assertFailsWith<OutOfSightException> { correct(hidden.id) })
            assertUnseen(assertFailsWith<OutOfSightException> { correct(declared.getValue(At.HIDDEN).id) })
            assertFailsWith<OutOfReachException> { correct(seen.id) }
            assertFailsWith<OutOfReachException> { correct(declared.getValue(At.SEEN).id) }
            assertFailsWith<ConflictException> { correct(declared.getValue(At.CHANGEABLE).id) }
            assertEquals(0, suggestionsOf(key.clientId))

            // A key never waits for a database it does not see: with that one held, it is refused at once.
            val held = holdLocks("SELECT id FROM databases WHERE id = ${three.database(At.HIDDEN).id} FOR UPDATE")
            try {
                withTimeout(10_000) {
                    assertFailsWith<OutOfSightException> { delete(hidden.id) }
                    assertFailsWith<OutOfSightException> { suggest(SuggestedLinkRemoval(hidden.id)) }
                    assertFailsWith<OutOfSightException> { update(seen.id, hidden.id) }
                    assertFailsWith<OutOfSightException> { correct(hidden.id) }
                }
            } finally {
                held.release()
            }
            // Nor for one it may only see, nor for a link it could never change: every link is judged before any lock.
            val others = holdLocks(
                "SELECT id FROM databases WHERE id IN (${three.database(At.SEEN).id}, ${three.database(At.CHANGEABLE).id}) FOR UPDATE",
            )
            try {
                withTimeout(10_000) {
                    assertFailsWith<OutOfReachException> { update(seen.id) }
                    assertFailsWith<OutOfReachException> { correct(seen.id) }
                    assertFailsWith<ConflictException> { update(declared.getValue(At.CHANGEABLE).id) }
                    assertFailsWith<ConflictException> { correct(declared.getValue(At.CHANGEABLE).id) }
                }
            } finally {
                others.release()
            }
        }
        assertEquals(links, three.storedLinks(), "nothing was added or removed")
    }
}
