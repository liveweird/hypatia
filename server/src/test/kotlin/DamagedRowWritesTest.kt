package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.ClassificationList
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.OwnerList
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.sync.SyncRunResponse
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What is left out of every read is left out of every write that names it by id (`.claude/docs/persistence.md` "A damaged row"): the
 * asset of a database whose engine was overwritten is not found, as by its path, and a suggestion that cannot be read is not decided.
 */
class DamagedRowWritesTest {
    private val leaked = "LEAKED"

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    @Test
    fun `an asset of a damaged database is not found by id for metadata, bulk edits, references and decisions`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val made = agent.call(
                    "annotate_assets",
                    mcpArgs(
                        "items" to listOf(
                            mapOf("path" to s.goodAmount.path, "description" to "healthy"),
                            mapOf("path" to s.goodAmount.path, "originNote" to "damaged suggestion"),
                            mapOf("path" to s.badAmount.path, "description" to "in the damaged database"),
                        ),
                    ),
                )
                assertFalse(made.isError, made.message)
                val path = "/api/v1/suggestions?clientId=${agent.clientId}&status=PENDING&sort=id&pageSize=100"
                val pending = client.ok(path).body<SuggestionPage>().items
                assertEquals(3, pending.size)
                val (healthy, unreadable, inBad) = pending.map { it.id }
                val badBefore = client.detail(s.badAmount.id).asset

                DamagedRows.forget()
                damage("suggestions", "kind = '${leaked}_KIND'", unreadable)
                damage("databases", "engine = '${leaked}_ENGINE'", s.bad.id)

                val edit = AssetMetadataRequest("by id", null, null, emptyList(), badBefore.revision, null)
                assertEquals(HttpStatusCode.NotFound, client.putJson("/api/v1/assets/${s.badAmount.id}/metadata", edit).status)
                // A bulk edit that names one is refused whole: the healthy asset in it is not changed either.
                val bulk = AssetBulkMetadataRequest(assetIds = listOf(s.goodAmount.id, s.badAmount.id), origin = DataOrigin.CALCULATED)
                assertEquals(HttpStatusCode.NotFound, client.postJson("/api/v1/assets/metadata", bulk).status)
                assertNull(client.detail(s.goodAmount.id).asset.origin)
                val reference = ToadieReferenceRequest(ToadieReferenceKind.SAME, "blueprint", "identifier")
                val referenced = client.postJson("/api/v1/assets/${s.badOrders.id}/toadie-references", reference)
                assertEquals(HttpStatusCode.NotFound, referenced.status)

                // One decision about the three: the healthy one is approved, the others say why they were not.
                val decided = client.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(healthy, unreadable, inBad)))
                assertEquals(HttpStatusCode.OK, decided.status, decided.bodyAsText())
                val answer = decided.body<SuggestionDecisionResponse>()
                assertEquals(1, answer.decided)
                assertEquals(
                    mapOf(unreadable to SuggestionSkipReason.NOT_PENDING, inBad to SuggestionSkipReason.ASSET_REMOVED),
                    answer.skipped.associate { it.id to it.why },
                )
                assertEquals("healthy", client.detail(s.goodAmount.id).asset.description)
                val one = client.postJson("/api/v1/suggestions/$inBad/approve", SuggestionApproveOneRequest())
                assertEquals(HttpStatusCode.Conflict, one.status, one.bodyAsText())
                // `force` carries a person over an asset that was removed, not over one whose database cannot be told.
                // The list leaves the row out, so there is no stamp to read: the refusal comes before one is looked at.
                val over = SuggestionApproveOneRequest(force = true, revision = badBefore.revision, conditionStamp = "unread")
                val forced = client.postJson("/api/v1/suggestions/$inBad/approve", over)
                assertEquals(HttpStatusCode.Conflict, forced.status, forced.bodyAsText())
                assertTrue("suggestion-asset-removed" in forced.bodyAsText(), forced.bodyAsText())
                val unread = client.postJson("/api/v1/suggestions/$unreadable/approve", SuggestionApproveOneRequest())
                assertEquals(HttpStatusCode.NotFound, unread.status)

                damage("databases", "engine = 'POSTGRESQL'", s.bad.id)
                damage("suggestions", "kind = 'ORIGIN_NOTE'", unreadable)
                assertEquals(badBefore.description, client.detail(s.badAmount.id).asset.description)
                assertEquals(setOf(inBad, unreadable), client.ok(path).body<SuggestionPage>().items.map { it.id }.toSet())
            }
            assertFalse(leaked in logs.text(), "a log never holds what a damaged column held: ${logs.text()}")
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `a suggestion with any of its six names damaged is in no list and no total, whichever the name`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val mark = client.ok("/api/v1/classifications").body<ClassificationList>().items.first().key
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val customers = "${s.good.name}.public.customers_${s.tag}"
                val made = agent.call(
                    "annotate_assets",
                    mcpArgs(
                        "items" to listOf(
                            mapOf("path" to "$customers.email", "description" to "a description"),
                            mapOf("path" to "$customers.email", "origin" to "MANUAL_INPUT"),
                            mapOf("path" to "$customers.id", "addClassifications" to listOf(mark)),
                        ),
                    ),
                )
                assertFalse(made.isError, made.message)
                val linked = agent.call(
                    "add_links",
                    mcpArgs(
                        "links" to listOf(
                            mapOf(
                                "kind" to "DERIVED_FROM",
                                "source" to s.goodAmount.path,
                                "target" to "$customers.id",
                                "transformation" to "AGGREGATED",
                            ),
                        ),
                    ),
                )
                assertFalse(linked.isError, linked.message)
                val toToadie = ToadieReferenceRequest(ToadieReferenceKind.USED_BY, "blueprint", "identifier")
                val adding = listOf(SuggestedReferenceAddition(client.orders(s).id, toToadie))
                assertEquals(1, TestSuggestions.service.suggest(agent.clientId, agent.serviceUserId, adding, Reach.EVERYTHING).suggested)
                val path = "/api/v1/suggestions?clientId=${agent.clientId}&status=PENDING&sort=id&pageSize=100"
                val all = client.ok(path).body<SuggestionPage>()
                assertEquals(5, all.items.size)
                val classification = all.items.single { it.kind == SuggestionKind.CLASSIFICATION }.id
                val origin = all.items.single { it.kind == SuggestionKind.ORIGIN }.id
                val link = all.items.single { it.kind == SuggestionKind.LINK }.id
                val description = all.items.single { it.kind == SuggestionKind.DESCRIPTION }.id
                val reference = all.items.single { it.kind == SuggestionKind.REFERENCE }.id
                val damaged = listOf(
                    "action" to classification,
                    "origin" to origin,
                    "link_kind" to link,
                    "transformation" to link,
                    "kind" to description,
                    "toadie_kind" to reference,
                )
                for ((column, id) in damaged) {
                    val kept = stored("suggestions", column, id)
                    DamagedRows.forget()
                    damage("suggestions", "$column = '${leaked}_X'", id)
                    try {
                        val page = client.ok(path).body<SuggestionPage>()
                        assertEquals(all.items.map { it.id }.toSet() - id, page.items.map { it.id }.toSet(), column)
                        assertEquals(page.items.size.toLong(), page.total, "$column: the total is what the page lists")
                        assertEquals(page.items.size, agent.call("list_suggestions").items.size, column)
                    } finally {
                        damage("suggestions", "$column = ${kept?.let { "'$it'" } ?: "NULL"}", id)
                    }
                }
                assertEquals(all.items.map { it.id }, client.ok(path).body<SuggestionPage>().items.map { it.id })
            }
            assertFalse(leaked in logs.text(), "a log never holds what a damaged column held: ${logs.text()}")
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `an import run whose source is damaged is left out, and one whose problem is damaged is read without it`() = testApplication {
        enabled()
        val s = shops()
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val client = s.client
            client.importSchemas(s.good.id, schemaOf(s.tag))
            val path = "/api/v1/databases/${s.good.id}/sync-runs?pageSize=100"
            val runs = client.ok(path).body<PageResponse<SyncRunResponse>>().items
            assertEquals(2, runs.size)
            val (first, second) = runs.map { it.id }.sorted()
            DamagedRows.forget()
            damage("sync_runs", "source = '${leaked}_SRC'", second)
            damage("sync_runs", "problem = '${leaked}_PROBLEM'", first)
            val after = client.ok(path).body<PageResponse<SyncRunResponse>>()
            assertEquals(listOf(first), after.items.map { it.id })
            assertEquals(1L, after.total)
            assertNull(after.items.single().problem)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/databases/${s.good.id}/sync-runs/$second").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/databases/${s.good.id}/sync-runs/$first").status)
            val told = logs.events.map { it.formattedMessage }
            assertEquals(1, told.count { it == "Sync run $first is read without its problem: it was damaged outside the app" }, "$told")
            assertEquals(1, told.count { it == "Sync run $second is left out: its source or status was damaged outside the app" }, "$told")
            assertFalse(leaked in logs.text(), "a log never holds what a damaged column held: ${logs.text()}")
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `what is counted for a classification is what its assets list shows, and deleting it still counts every asset`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        val classification = client.addClassification()
        try {
            client.annotateAsset(s.goodAmount, classificationIds = listOf(classification.id))
            client.annotateAsset(s.badAmount, classificationIds = listOf(classification.id))
            suspend fun shown() = client.ok("/api/v1/classifications").body<ClassificationList>().items
                .single { it.id == classification.id }.assetCount
            assertEquals(2L, shown())
            assertEquals(1, client.assets("COLUMN", s.tag).items.count { it.databaseId == s.good.id && it.classifications.isNotEmpty() })

            damage("databases", "engine = '${leaked}_ENGINE'", s.bad.id)
            try {
                assertEquals(1L, shown())
                val linked = client.ok("/api/v1/assets?kind=COLUMN&linked=DERIVED_FROM&q=${s.tag}").body<AssetPage>()
                assertEquals(0L, linked.total, "the link has an end that is left out: ${linked.items.map { it.path }}")
                val refused = client.delete("/api/v1/classifications/${classification.id}")
                assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                assertTrue("in use by 2 assets" in refused.bodyAsText(), refused.bodyAsText())
            } finally {
                damage("databases", "engine = 'POSTGRESQL', tls = NULL", s.bad.id)
            }
            assertEquals(2L, shown())
        } finally {
            client.annotateAsset(s.goodAmount)
            client.annotateAsset(s.badAmount)
            client.delete("/api/v1/classifications/${classification.id}")
            s.drop()
        }
    }

    @Test
    fun `a link with an end in a damaged database is not found to edit or remove, and is as it was once mended`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        try {
            damage("databases", "engine = '${leaked}_ENGINE'", s.bad.id)
            try {
                val edit = client.putJson("/api/v1/links/${s.across.id}", LinkUpdateRequest(note = "changed"))
                assertEquals(HttpStatusCode.NotFound, edit.status, edit.bodyAsText())
                assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/links/${s.across.id}").status)
            } finally {
                damage("databases", "engine = 'POSTGRESQL', tls = NULL", s.bad.id)
            }
            val links = client.linksOf(s.goodAmount.id).items
            assertEquals(listOf(s.across.id), links.map { it.id })
            assertNull(links.single().note)
        } finally {
            s.drop()
        }
    }

    @Test
    fun `a person can reject a suggestion nobody can read, which is the way out of it`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        try {
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val said = mapOf("path" to s.goodAmount.path, "description" to "x")
                val made = agent.call("annotate_assets", mcpArgs("items" to listOf(said)))
                assertFalse(made.isError, made.message)
                val id = client.ok("/api/v1/suggestions?clientId=${agent.clientId}&status=PENDING").body<SuggestionPage>().items.single().id
                damage("suggestions", "kind = '${leaked}_KIND'", id)
                val rejected = client.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id)))
                assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())
                assertEquals(1, rejected.body<SuggestionDecisionResponse>().decided)
                assertEquals("REJECTED", stored("suggestions", "status", id))
            }
        } finally {
            s.drop()
        }
    }

    @Test
    fun `what is counted for an owner is what its assets list shows, and deleting it still counts every asset`() = testApplication {
        enabled()
        val s = shops()
        val client = s.client
        val key = "dmg-owner-${s.tag}"
        val created = client.postJson("/api/v1/owners", OwnerRequest(key, "Name of $key"))
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val owner = created.body<OwnerResponse>()
        val tables = listOf(client.orders(s).id, s.badOrders.id)
        try {
            val bulk = client.postJson("/api/v1/assets/metadata", AssetBulkMetadataRequest(assetIds = tables, ownerId = owner.id))
            assertEquals(HttpStatusCode.OK, bulk.status, bulk.bodyAsText())
            suspend fun shown() = client.ok("/api/v1/owners").body<OwnerList>().items.single { it.id == owner.id }.assetCount
            assertEquals(2L, shown())
            damage("databases", "engine = '${leaked}_ENGINE'", s.bad.id)
            try {
                assertEquals(1L, shown())
                val refused = client.delete("/api/v1/owners/${owner.id}")
                assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                assertTrue("in use by 2 assets" in refused.bodyAsText(), refused.bodyAsText())
            } finally {
                damage("databases", "engine = 'POSTGRESQL', tls = NULL", s.bad.id)
            }
            assertEquals(2L, shown())
        } finally {
            client.postJson("/api/v1/assets/metadata", AssetBulkMetadataRequest(assetIds = tables, clearOwner = true))
            client.delete("/api/v1/owners/${owner.id}")
            s.drop()
        }
    }
}
