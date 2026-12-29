package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedOwner
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionKind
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
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * An agent suggests the owner of a database, schema or table (V23): what is stored, how it is judged under every condition (the
 * owner is compared by identity, an inherited owner never counts), how a person decides it (one, edited, in bulk), and what an owner's
 * deletion, an import, a removed asset and a database that leaves the catalog do to it. What a key says through the tools is
 * `McpOwnerSuggestionTest`.
 */
class SuggestionOwnerTest {
    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun conditionOf(id: UInt): SuggestionCondition? = list("&kind=OWNER&pageSize=100").items.single { it.id == id }.condition
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private fun OwnerResponse.ref() = OwnerRef(id, key, name, contact)

    private fun md5(text: String) = MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private suspend fun baseHashOf(id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT base_hash FROM suggestions WHERE id = ").bind(id).rows { it.textOrNull("base_hash") }.single()
    }

    private suspend fun statusOf(id: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT status FROM suggestions WHERE id = ").bind(id).rows { it.text("status") }.single()
    }

    private suspend fun HttpClient.approve(ids: List<UInt>): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.approveOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()) =
        postJson("/api/v1/suggestions/$id/approve", asRead(id, request))

    private suspend fun HttpResponse.assertRefused(status: HttpStatusCode, why: String? = null) {
        val text = bodyAsText()
        assertEquals(status, this.status, text)
        if (why != null) assertEquals("urn:hypatia:suggestion-$why", Json.decodeFromString<ProblemDetail>(text).type, text)
    }

    private suspend fun HttpClient.deleteOwner(owner: OwnerResponse) =
        assertEquals(HttpStatusCode.NoContent, delete("/api/v1/owners/${owner.id}").status)

    @Test
    fun `an owner suggested over another is listed from one to the other, and the catalog stays`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val current = shop.admin.createOwner()
                val suggested = shop.admin.createOwner()
                shop.admin.setOwner(table.id, current.id)
                val revision = shop.admin.revision(table.id)
                val events = shop.admin.eventCount(table.id)

                val outcome = key.suggest(SuggestedOwner(table.id, suggested.id))

                assertEquals(1, outcome.suggested)
                val row = shop.list("&kind=OWNER").items.single()
                assertEquals(listOf(SuggestionKind.OWNER, SuggestionAction.SET), listOf(row.kind, row.action))
                assertEquals(suggested.ref(), row.owner)
                assertEquals(current.ref(), row.current.owner)
                assertEquals(SuggestionCondition.OK, row.condition)
                assertNull(row.text)
                assertEquals(table.id, row.asset.id)
                assertEquals(current.ref(), shop.admin.assetDetail(table.id).asset.owner, "the catalog still says the old owner")
                assertEquals(listOf(revision, events), listOf(shop.admin.revision(table.id), shop.admin.eventCount(table.id)))
                assertEquals(md5(current.id.toString()), baseHashOf(row.id), "the base is the identity of the owner it had")
                assertEquals(emptyList(), shop.list("&kind=DESCRIPTION").items, "the kind filter finds only owners")
            }
        }
    }

    @Test
    fun `an asset that had none has the empty base, which is not the same as no base`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, owner.id))
                val id = key.ids().single()
                assertEquals(md5(""), baseHashOf(id))
                assertEquals(SuggestionCondition.OK, shop.conditionOf(id))

                // A row nobody recorded a base for cannot be shown to be current: it fails closed.
                executeSql("UPDATE suggestions SET base_hash = NULL WHERE id = $id")
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.conditionOf(id))
            }
        }
    }

    @Test
    fun `a database, a schema and a table take a suggested owner and a column is a 400 that names it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val owner = shop.admin.createOwner()
                val database = shop.admin.assetAt(shop.database.id, shop.database.name)
                val schema = shop.admin.assetAt(shop.database.id, "${shop.database.name}.public")
                val table = shop.asset("orders")
                val column = shop.asset("orders.total")

                assertEquals(3,
                    key.suggest(*listOf(database, schema, table).map { SuggestedOwner(it.id, owner.id) }.toTypedArray()).suggested)
                val failure = assertFailsWith<BadRequestException> { key.suggest(SuggestedOwner(column.id, owner.id)) }
                assertContains(failure.message.orEmpty(), column.path)
                assertContains(failure.message.orEmpty(), "no owner")
                assertEquals(3, key.ids().size, "all or none: the column stored nothing")

                // Taking an owner away from a column is no suggestion either: there is nothing it could take.
                assertFailsWith<BadRequestException> { key.suggest(SuggestedOwner(column.id, null)) }
            }
        }
    }

    @Test
    fun `an owner that does not exist or was deleted is a 400, and a key cannot create one`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val gone = shop.admin.createOwner()
                shop.admin.deleteOwner(gone)

                assertFailsWith<BadRequestException> { key.suggest(SuggestedOwner(table.id, gone.id)) }
                assertFailsWith<BadRequestException> { key.suggest(SuggestedOwner(table.id, 999_999_999u)) }
                assertEquals(emptyList(), key.ids())
            }
        }
    }

    @Test
    fun `approving sets the owner as the approver would, with the old one in the history and the key named`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val current = shop.admin.createOwner()
                val suggested = shop.admin.createOwner()
                shop.admin.setOwner(table.id, current.id)
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val person = reviewer()
                val revision = shop.admin.revision(table.id)

                val decision = person.client.approve(listOf(key.ids().single()))

                assertEquals(listOf(1, 1, 0), listOf(decision.decided, decision.changed, decision.skipped.size))
                val detail = shop.admin.assetDetail(table.id).asset
                assertEquals(suggested.ref(), detail.owner)
                assertEquals(listOf(revision + 1, person.name), listOf(detail.revision, detail.annotatedByName))
                val event = shop.admin.lastEvent(table.id)
                assertEquals(listOf(AssetEventType.METADATA_CHANGED, person.id), listOf(event.type, event.userId))
                assertEquals(listOf("owner", current.key, suggested.key),
                    listOf(event.params["changed"], event.params["owner.from"], event.params["owner.to"]))
                assertEquals(key.name, event.params["suggestedBy"])
                assertEquals("APPROVED", statusOf(key.ids().single()))
                assertEquals(1L, shop.admin.get("/api/v1/owners/${suggested.id}").body<OwnerResponse>().assetCount)
            }
        }
    }

    @Test
    fun `taking the owner away removes the asset's own and leaves the one it inherits`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val database = shop.admin.assetAt(shop.database.id, shop.database.name)
                val table = shop.asset("orders")
                val above = shop.admin.createOwner()
                val own = shop.admin.createOwner()
                shop.admin.setOwner(database.id, above.id)
                shop.admin.setOwner(table.id, own.id)

                key.suggest(SuggestedOwner(table.id, null))

                val row = shop.list("&kind=OWNER").items.single()
                assertEquals(listOf(SuggestionAction.CLEAR, null, own.ref()), listOf(row.action, row.owner, row.current.owner))
                reviewer().client.approve(listOf(row.id))
                val detail = shop.admin.assetDetail(table.id).asset
                assertNull(detail.owner)
                assertEquals(above.ref(), detail.inheritedOwner?.owner, "the owner above is untouched")
                val event = shop.admin.lastEvent(table.id)
                assertEquals(listOf(own.key, null), listOf(event.params["owner.from"], event.params["owner.to"]))
            }
        }
    }

    @Test
    fun `an owner is judged by the asset's own, never an inherited one`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val database = shop.admin.assetAt(shop.database.id, shop.database.name)
                val table = shop.asset("orders")
                val above = shop.admin.createOwner()
                shop.admin.setOwner(database.id, above.id)

                // The table has none of its own: taking one away is nothing, and the same owner as the one above is something.
                assertEquals(1, key.suggest(SuggestedOwner(table.id, null)).unchanged)
                assertEquals(1, key.suggest(SuggestedOwner(table.id, above.id)).suggested)
                val id = key.ids().single()
                assertEquals(SuggestionCondition.OK, shop.conditionOf(id))

                reviewer().client.approve(listOf(id))

                assertEquals(above.ref(), shop.admin.assetDetail(table.id).asset.owner, "now it has it of its own")
            }
        }
    }

    @Test
    fun `an owner the asset has already is already so, approved with no history and no revision`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, owner.id))
                shop.admin.setOwner(table.id, owner.id)
                val revision = shop.admin.revision(table.id)
                val events = shop.admin.eventCount(table.id)
                val id = key.ids().single()
                assertEquals(SuggestionCondition.ALREADY_SO, shop.conditionOf(id))

                val decision = reviewer().client.approve(listOf(id))

                assertEquals(listOf(1, 0), listOf(decision.decided, decision.changed))
                assertEquals(listOf(revision, events), listOf(shop.admin.revision(table.id), shop.admin.eventCount(table.id)))
                assertEquals("APPROVED", statusOf(id))
            }
        }
    }

    @Test
    fun `an owner set since makes it changed since, a renamed key does not, a repeat keeps the base`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val first = shop.admin.createOwner()
                val suggested = shop.admin.createOwner()
                val third = shop.admin.createOwner()
                shop.admin.setOwner(table.id, first.id)
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val id = key.ids().single()

                // Renaming the owner the asset had changes nothing about WHO it is.
                val renamed = shop.admin.putJson("/api/v1/owners/${first.id}", OwnerRequest(freshName("renamed"), "Renamed", null, null))
                assertEquals(HttpStatusCode.NoContent, renamed.status, renamed.bodyAsText())
                assertEquals(SuggestionCondition.OK, shop.conditionOf(id))

                // A repeat of the same suggestion stores nothing and keeps the base, so a later change is still seen.
                assertEquals(1, key.suggest(SuggestedOwner(table.id, suggested.id)).alreadyWaiting)
                shop.admin.setOwner(table.id, third.id)
                assertEquals(1, key.suggest(SuggestedOwner(table.id, suggested.id)).alreadyWaiting)
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.conditionOf(id))

                val decision = reviewer().client.approve(listOf(id))
                assertEquals(listOf(0, listOf(SuggestionSkip(id, SuggestionSkipReason.CHANGED_SINCE))),
                    listOf(decision.decided, decision.skipped))
                assertEquals(third.key, shop.admin.assetDetail(table.id).asset.owner?.key)
            }
        }
    }

    @Test
    fun `an owner deleted meanwhile cannot be approved, in bulk, alone, with force or with another owner`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val doomed = shop.admin.createOwner()
                val other = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, doomed.id))
                val id = key.ids().single()
                shop.admin.deleteOwner(doomed)

                val row = shop.list("&kind=OWNER").items.single()
                assertEquals(SuggestionCondition.OWNER_GONE, row.condition)
                assertEquals(doomed.ref(), row.owner, "a page still says which owner it was")
                val person = reviewer()
                val decision = person.client.approve(listOf(id))
                assertEquals(listOf(0, listOf(SuggestionSkip(id, SuggestionSkipReason.OWNER_GONE))),
                    listOf(decision.decided, decision.skipped))
                val revision = shop.admin.revision(table.id)
                person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "owner-gone")
                person.client.approveOne(id, SuggestionApproveOneRequest(force = true, revision = revision))
                    .assertRefused(HttpStatusCode.Conflict, "owner-gone")
                person.client.approveOne(id, SuggestionApproveOneRequest(ownerId = other.id, force = true, revision = revision))
                    .assertRefused(HttpStatusCode.Conflict, "owner-gone")
                assertEquals(listOf("PENDING", revision), listOf(statusOf(id), shop.admin.revision(table.id)))
                assertNull(shop.admin.assetDetail(table.id).asset.owner)
                assertEquals(1, shop.list("&kind=OWNER&condition=OWNER_GONE").items.size, "the condition filters")
            }
        }
    }

    @Test
    fun `an owner in use cannot be deleted and one only waited for can, which leaves the suggestion unapprovable`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val used = shop.admin.createOwner()
                shop.admin.setOwner(shop.asset("customers").id, used.id)
                key.suggest(SuggestedOwner(table.id, used.id))

                assertEquals(HttpStatusCode.Conflict, shop.admin.delete("/api/v1/owners/${used.id}").status,
                    "in use by the customers table")
                assertEquals(SuggestionCondition.OK, shop.list("&kind=OWNER").items.single().condition, "a suggestion is no use")
            }
        }
    }

    @Test
    fun `two keys that name different owners are rivals, and taking the owner away rivals setting it`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val table = shop.asset("orders")
                    val customers = shop.asset("customers")
                    val ownerA = shop.admin.createOwner()
                    val ownerB = shop.admin.createOwner()
                    shop.admin.setOwner(customers.id, ownerA.id)
                    first.suggest(SuggestedOwner(table.id, ownerA.id), SuggestedOwner(customers.id, null))
                    second.suggest(SuggestedOwner(table.id, ownerB.id), SuggestedOwner(customers.id, ownerB.id))
                    val rows = shop.list("&kind=OWNER&pageSize=100").items.associateBy { it.client.id to it.asset.id }

                    assertEquals(SuggestionCondition.RIVAL, rows.getValue(first.clientId to table.id).condition)
                    assertEquals(SuggestionCondition.RIVAL, rows.getValue(second.clientId to table.id).condition)
                    assertEquals(SuggestionCondition.RIVAL, rows.getValue(first.clientId to customers.id).condition,
                        "taking away rivals setting")

                    // Approving one of two rivals leaves the other reading CHANGED_SINCE.
                    reviewer().client.approveOne(rows.getValue(first.clientId to table.id).id,
                        SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(table.id)))
                    assertEquals(
                        SuggestionCondition.CHANGED_SINCE,
                        shop.list("&kind=OWNER&pageSize=100&clientId=${second.clientId}")
                            .items.single { it.asset.id == table.id }.condition,
                    )
                }
            }
        }
    }

    @Test
    fun `two keys that name the same owner are both ready and one approval settles both`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val table = shop.asset("orders")
                    val owner = shop.admin.createOwner()
                    first.suggest(SuggestedOwner(table.id, owner.id))
                    second.suggest(SuggestedOwner(table.id, owner.id))
                    val ids = first.ids() + second.ids()
                    assertEquals(listOf(SuggestionCondition.OK, SuggestionCondition.OK), ids.map { shop.conditionOf(it) })

                    val decision = reviewer().client.approve(ids)

                    assertEquals(listOf(2, 1), listOf(decision.decided, decision.changed))
                    assertEquals(owner.key, shop.admin.assetDetail(table.id).asset.owner?.key)
                    assertEquals("${first.name}, ${second.name}", shop.admin.lastEvent(table.id).params["suggestedBy"])
                }
            }
        }
    }

    @Test
    fun `what a person rejected stays refused, for the same owner and for any key, until somebody approves it`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val table = shop.asset("orders")
                    val owner = shop.admin.createOwner()
                    val other = shop.admin.createOwner()
                    first.suggest(SuggestedOwner(table.id, owner.id))
                    val rejected = shop.admin.postJson(
                        "/api/v1/suggestions/reject",
                        SuggestionRejectRequest(first.ids(), "Not the owner of orders"),
                    )
                    assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())

                    val again = first.suggest(SuggestedOwner(table.id, owner.id))
                    assertEquals(listOf(0, 1), listOf(again.suggested, again.refused.size))
                    assertEquals(listOf("owner", SuggestionAction.SET, "Not the owner of orders"),
                        again.refused.single().let { listOf(it.subject, it.action, it.reason) })
                    assertEquals(1, first.suggest(SuggestedOwner(table.id, other.id)).suggested, "another owner is a new suggestion")

                    // Another key's identical suggestion is not stored either; it is a rival of nothing and refused.
                    assertEquals(1, second.suggest(SuggestedOwner(table.id, owner.id)).refused.size)
                    assertEquals(1, second.suggest(SuggestedOwner(table.id, null)).unchanged, "the table has no own owner: nothing to take")
                }
            }
        }
    }

    @Test
    fun `an owner rejected before is refused for another key too, until a person forces it`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val table = shop.asset("orders")
                    val owner = shop.admin.createOwner()
                    first.suggest(SuggestedOwner(table.id, owner.id))
                    shop.admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(first.ids(), null))
                    // The second key had suggested it before it was rejected; stored by hand, since suggesting it now is refused.
                    executeSql(
                        "INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, owner_id, " +
                        "base_hash, status, created_at) " +
                            "SELECT ${second.clientId}, ${second.serviceUserId}, ${table.id}, '${table.path}', 'OWNER', 'SET', 'owner', " +
                            "${owner.id}, " +
                            "md5(''), 'PENDING', 1",
                    )
                    val id = second.ids().single()
                    assertEquals(SuggestionCondition.REJECTED_BEFORE, shop.conditionOf(id))
                    val person = reviewer()
                    person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "rejected-before")

                    val forced = person.client.approveOne(id,
                        SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(table.id)))

                    assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
                    assertEquals(owner.key, shop.admin.assetDetail(table.id).asset.owner?.key)
                }
            }
        }
    }

    @Test
    fun `a person may pick another owner before approving, and the history says so`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val suggested = shop.admin.createOwner()
                val picked = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val id = key.ids().single()
                val person = reviewer()

                val unknown = person.client.approveOne(id, SuggestionApproveOneRequest(ownerId = 999_999_999u))
                unknown.assertRefused(HttpStatusCode.BadRequest)
                assertEquals("PENDING", statusOf(id))

                val response = person.client.approveOne(id, SuggestionApproveOneRequest(ownerId = picked.id))

                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
                assertEquals(picked.key, shop.admin.assetDetail(table.id).asset.owner?.key)
                val event = shop.admin.lastEvent(table.id)
                assertEquals(listOf(picked.key, "true", key.name),
                    listOf(event.params["owner.to"], event.params["suggestionEdited"], event.params["suggestedBy"]))
                val decided = shop.list("&status=APPROVED&kind=OWNER").items.single()
                assertEquals(listOf(true, suggested.ref()), listOf(decided.edited, decided.owner), "the row keeps what the agent said")
            }
        }
    }

    @Test
    fun `an owner to pick fits only an owner that is set, and the agent's own owner is no edit`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val customers = shop.asset("customers")
                val own = shop.admin.createOwner()
                val owner = shop.admin.createOwner()
                shop.admin.setOwner(customers.id, own.id)
                key.suggest(SuggestedOwner(table.id, owner.id), SuggestedOwner(customers.id, null),
                    SuggestedDescription(table.id, "Orders"))
                val rows = shop.list("&pageSize=100").items.associateBy { it.kind to it.action }
                val person = reviewer()

                person.client.approveOne(rows.getValue(SuggestionKind.OWNER to SuggestionAction.CLEAR).id,
                    SuggestionApproveOneRequest(ownerId = owner.id))
                    .assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(rows.getValue(SuggestionKind.DESCRIPTION to SuggestionAction.SET).id,
                    SuggestionApproveOneRequest(ownerId = owner.id))
                    .assertRefused(HttpStatusCode.BadRequest)
                val same = rows.getValue(SuggestionKind.OWNER to SuggestionAction.SET).id
                person.client.approveOne(same, SuggestionApproveOneRequest(ownerId = owner.id)).assertRefused(HttpStatusCode.NoContent)

                assertEquals(listOf(false), shop.list("&status=APPROVED&kind=OWNER").items.map { it.edited })
                assertTrue("suggestionEdited" !in shop.admin.lastEvent(table.id).params)
            }
        }
    }

    @Test
    fun `an owner picked over one the asset has since is changed since, and one it has already is approved as so`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val suggested = shop.admin.createOwner()
                val picked = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val id = key.ids().single()
                shop.admin.setOwner(table.id, suggested.id)
                val person = reviewer()

                // The agent's owner is there already; the person's would replace what somebody entered since.
                person.client.approveOne(id, SuggestionApproveOneRequest(ownerId = picked.id)).assertRefused(HttpStatusCode.Conflict,
                    "changed-since")

                shop.admin.setOwner(table.id, picked.id)
                val revision = shop.admin.revision(table.id)
                person.client.approveOne(id, SuggestionApproveOneRequest(ownerId = picked.id)).assertRefused(HttpStatusCode.NoContent)
                assertEquals(revision, shop.admin.revision(table.id), "what is there already changes nothing")
            }
        }
    }

    @Test
    fun `the count, the badge filter and the list agree about an owner waiting on a table`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, owner.id))

                val counts = shop.admin.get("/api/v1/suggestions/counts?assetId=${table.id}&assetId=${shop.asset("customers").id}")
                assertEquals(HttpStatusCode.OK, counts.status, counts.bodyAsText())
                assertContains(counts.bodyAsText().replace(" ", ""), """{"assetId":${table.id},"pending":1}""")
                val flagged = shop.admin.get("/api/v1/assets?kind=TABLE&databaseId=${shop.database.id}&hasWaitingSuggestions=true")
                assertEquals(listOf(table.id), flagged.body<ch.nokillswit.catalog.AssetPage>().items.map { it.id })
                assertEquals(1L, shop.list("&tableId=${table.id}").total)
                assertFalse(owner.key in flagged.bodyAsText(), "what was suggested is not in the asset list")
            }
        }
    }

    @Test
    fun `an owner and a description of one asset are decided together with one line of history and one revision`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(table.id, owner.id), SuggestedDescription(table.id, "Orders placed"))
                val revision = shop.admin.revision(table.id)
                val events = shop.admin.eventCount(table.id)

                val decision = reviewer().client.approve(key.ids())

                assertEquals(listOf(2, 1), listOf(decision.decided, decision.changed))
                assertEquals(listOf(revision + 1, events + 1), listOf(shop.admin.revision(table.id), shop.admin.eventCount(table.id)))
                assertEquals("description,owner", shop.admin.lastEvent(table.id).params["changed"]?.split(",")?.sorted()?.joinToString(","))
            }
        }
    }

    @Test
    fun `an import neither changes the owner nor a suggestion for it, and a table it drops is removed with both`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val current = shop.admin.createOwner()
                val suggested = shop.admin.createOwner()
                shop.admin.setOwner(table.id, current.id)
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val id = key.ids().single()

                shop.admin.importSchemas(shop.database.id, shopSchema())
                assertEquals(SuggestionCondition.OK, shop.conditionOf(id))
                assertEquals(current.key, shop.admin.assetDetail(table.id).asset.owner?.key)

                shop.admin.importSchemas(shop.database.id,
                    ch.nokillswit.connectors.SchemaSnapshot("public", "Main schema", listOf(CUSTOMERS_TABLE)))

                assertEquals(AssetState.REMOVED, shop.admin.assetDetail(table.id).asset.state)
                assertEquals(current.key, shop.admin.assetDetail(table.id).asset.owner?.key, "a removed asset keeps its owner")
                assertEquals(SuggestionCondition.ASSET_REMOVED, shop.admin.get("/api/v1/suggestions?assetId=${table.id}&kind=OWNER")
                    .body<SuggestionPage>().items.single().condition)
                val person = reviewer()
                assertEquals(SuggestionSkipReason.ASSET_REMOVED, person.client.approve(listOf(id)).skipped.single().why)
                person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "asset-removed")
                // The metadata of a removed asset is kept like any other, so a person who knows may set it.
                val forced = person.client.approveOne(id,
                    SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(table.id)))
                assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
                assertEquals(suggested.key, shop.admin.assetDetail(table.id).asset.owner?.key)
            }
        }
    }

    @Test
    fun `a database that leaves the catalog closes what waits for an owner of its assets`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(shop.asset("orders").id, owner.id))
                val id = key.ids().single()

                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)

                assertEquals("OBSOLETE", statusOf(id))
                assertEquals(0L,
                    shop.admin.get("/api/v1/suggestions?kind=OWNER&clientId=${key.clientId}&status=OBSOLETE").body<SuggestionPage>().total)
                assertEquals(HttpStatusCode.NotFound, reviewer().client.approveOne(id).status)
                shop.admin.deleteOwner(owner)
            }
        }
    }

    @Test
    fun `a damaged owner row is left out of the list and counts, and a deleted owner breaks no page`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val customers = shop.asset("customers")
                val owner = shop.admin.createOwner()
                val own = shop.admin.createOwner()
                shop.admin.setOwner(customers.id, own.id)
                key.suggest(SuggestedOwner(table.id, owner.id), SuggestedOwner(customers.id, null))
                shop.admin.deleteOwner(owner)
                val damaged = suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("SELECT id FROM suggestions WHERE action = 'CLEAR' AND client_id = ")
                        .bind(key.clientId)
                        .rows { it.id("id") }
                        .single()
                }
                executeSql("UPDATE suggestions SET action = 'CLEARISH' WHERE id = $damaged")
                ch.nokillswit.infra.db.DamagedRows.forget()

                val page = shop.list("&pageSize=100")

                assertEquals(listOf(SuggestionCondition.OWNER_GONE), page.items.map { it.condition })
                assertEquals(1L, page.total)
                assertEquals(HttpStatusCode.OK, shop.admin.get("/api/v1/suggestions/counts?assetId=${customers.id}").status)
                // A person can still reject the row nobody can read.
                assertEquals(
                    HttpStatusCode.OK,
                    shop.admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(damaged), null)).status,
                )
            }
        }
    }

    @Test
    fun `an approval behind a deletion finds the owner gone, and a deletion behind an approval finds it in use`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = Shop(admin, admin.shopDatabase())
        withSuggestingKey { key ->
            val table = shop.asset("orders")
            val owner = admin.createOwner()
            key.suggest(SuggestedOwner(table.id, owner.id))
            val id = key.ids().single()
            val person = reviewer()
            // The deletion has the owner's row and has not yet committed: the approval, which shares it, waits and then reads it gone.
            val deleting = holdLocks("SELECT id FROM owners WHERE id = ${owner.id} AND NOT marked_as_deleted FOR UPDATE")
            try {
                coroutineScope {
                    val approving = async(Dispatchers.IO) { person.client.postJson("/api/v1/suggestions/approve",
                        SuggestionApproveRequest(listOf(id))) }
                    try {
                        awaitBlockedBy(deleting.pid)
                        deleting.connection.createStatement().use {
                            it.execute("UPDATE owners SET marked_as_deleted = TRUE WHERE id = ${owner.id}")
                        }
                        deleting.connection.commit()
                    } finally {
                        deleting.release()
                    }
                    val answer = approving.await().body<SuggestionDecisionResponse>()
                    assertEquals(listOf(0, listOf(SuggestionSkip(id, SuggestionSkipReason.OWNER_GONE))),
                        listOf(answer.decided, answer.skipped))
                }
            } finally {
                deleting.release()
            }
            assertNull(admin.assetDetail(table.id).asset.owner)
            assertEquals("PENDING", statusOf(id))
        }
    }

    @Test
    fun `a deletion that comes while an approval holds the owner waits for it and then finds the owner in use`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = Shop(admin, admin.shopDatabase())
        withSuggestingKey { key ->
            val table = shop.asset("orders")
            val owner = admin.createOwner()
            key.suggest(SuggestedOwner(table.id, owner.id))
            val id = key.ids().single()
            val person = reviewer()
            // What stops the approval after it has locked the owner and before it writes: the asset's `annotated_by` needs the person's
            // row.
            val holder = holdLocks("SELECT id FROM users WHERE id = ${person.id} FOR UPDATE")
            try {
                coroutineScope {
                    val approving = async(Dispatchers.IO) { person.client.postJson("/api/v1/suggestions/approve",
                        SuggestionApproveRequest(listOf(id))) }
                    awaitBlockedBy(holder.pid)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/owners/${owner.id}") }
                    try {
                        awaitBlockedBehindWaiterOf(holder.pid)
                    } finally {
                        holder.release()
                    }
                    assertEquals(1, approving.await().body<SuggestionDecisionResponse>().decided)
                    assertEquals(HttpStatusCode.Conflict, deleting.await().status)
                }
            } finally {
                holder.release()
            }
            assertEquals(owner.key, admin.assetDetail(table.id).asset.owner?.key)
        }
    }

    @Test
    fun `an owner suggestion is listed as it was suggested whichever way the page is sorted and filtered`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val owner = shop.admin.createOwner()
                key.suggest(SuggestedOwner(shop.asset("orders").id, owner.id), SuggestedDescription(shop.asset("customers").id, "Who buys"))

                for (sort in listOf("path", "-path", "id", "-createdAt")) {
                    val page = shop.list("&sort=$sort&pageSize=100")
                    assertEquals(setOf(SuggestionKind.OWNER, SuggestionKind.DESCRIPTION), page.items.map { it.kind }.toSet(), sort)
                }
                assertEquals(
                    listOf(SuggestionStatus.PENDING),
                    shop.list("&kind=OWNER").items.map { it.status },
                )
            }
        }
    }

    /**
     * As a publish of Toadie holds owners: it takes them `FOR NO KEY UPDATE` in id order. [approve] runs while [lowest] is held; an
     * approval that shares its owners in one statement waits for it holding none of the [others], which the publish can then take.
     */
    private suspend fun assertOwnersSharedInOneStep(lowest: OwnerResponse, others: List<OwnerResponse>, approve: suspend () -> Unit) {
        assertTrue(others.all { it.id > lowest.id }, "the held owner must be the first in id order")
        val publish = holdLocks("SELECT id FROM owners WHERE id = ${lowest.id} FOR NO KEY UPDATE")
        try {
            coroutineScope {
                val approval = async { approve() }
                awaitBlockedBy(publish.pid)
                withContext(Dispatchers.IO) {
                    publish.connection.createStatement().use { statement ->
                        val ids = others.joinToString { it.id.toString() }
                        statement.execute("SELECT id FROM owners WHERE id IN ($ids) ORDER BY id FOR NO KEY UPDATE NOWAIT")
                    }
                    publish.connection.commit()
                }
                approval.await()
            }
        } finally {
            publish.release()
        }
    }

    @Test
    fun `an approval shares the owner an asset gives up together with the one it takes`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                for (alone in listOf(false, true)) {
                    val table = shop.asset(if (alone) "customers" else "orders")
                    val current = shop.admin.createOwner()
                    val suggested = shop.admin.createOwner()
                    shop.admin.setOwner(table.id, current.id)
                    key.suggest(SuggestedOwner(table.id, suggested.id))
                    val id = key.ids().last()

                    assertOwnersSharedInOneStep(current, listOf(suggested)) {
                        if (alone) {
                            assertEquals(HttpStatusCode.NoContent, shop.admin.approveOne(id).status)
                        } else {
                            assertEquals(1, shop.admin.approve(listOf(id)).decided)
                        }
                    }

                    assertEquals(suggested.ref(), shop.admin.assetDetail(table.id).asset.owner)
                }
            }
        }
    }

    @Test
    fun `an approval with an owner the person picked shares that one in the same step`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val table = shop.asset("orders")
                val picked = shop.admin.createOwner()
                val current = shop.admin.createOwner()
                val suggested = shop.admin.createOwner()
                shop.admin.setOwner(table.id, current.id)
                key.suggest(SuggestedOwner(table.id, suggested.id))
                val id = key.ids().single()

                assertOwnersSharedInOneStep(picked, listOf(current, suggested)) {
                    val response = shop.admin.approveOne(id, SuggestionApproveOneRequest(ownerId = picked.id))
                    assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
                }

                assertEquals(picked.ref(), shop.admin.assetDetail(table.id).asset.owner)
            }
        }
    }

}
