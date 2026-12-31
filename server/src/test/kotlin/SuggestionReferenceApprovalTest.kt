package ch.nokillswit

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_TOADIE_REFERENCES_PER_ASSET
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.catalog.ToadieReferenceServiceKey
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedOwner
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionLinkSeen
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.suggestions.ToadieOwnerEffect
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * A person approves an agent's suggested reference to Toadie, one or many at once: what is written and who it is by, what is skipped or
 * refused and what `force` passes, the limit, the locks beside a publish, and the owner that would follow, which the list says before.
 * How such a suggestion is stored and judged is `SuggestionReferenceTest`; an approval that gives up on a publish, `DatabaseBusyTest`.
 */
class SuggestionReferenceApprovalTest {
    private val fixture = ToadieOwnerFixture()
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private fun shop(reads: Boolean = true, block: suspend ToadieOwnerFixture.(ReferenceShop) -> Unit) = fixture.referenceShop(reads, block)

    private fun OwnerResponse.ref() = OwnerRef(id, key, name, contact)

    /** An addition with the note [agents] that a person approves with the text [sent]. */
    private data class Case(val path: String, val agents: String?, val sent: String, val note: String?, val edited: Boolean)

    /** [count] references of [asset] that no reading knows, by SQL. */
    private fun fill(asset: UInt, by: UInt, count: Int) = ScheduledCopyDatabase.sql(
        "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_by, created_at) " +
            "SELECT $asset, 'USED_BY', 'filler', 'n' || n, $by, 1 FROM generate_series(1, $count) n",
    )

    // --- What is written ------------------------------------------------------------------------------------------------------

    @Test
    fun `an approved reference is the approver's, with a history line that names the key, and moves no revision`() = shop { shop ->
        with(shop) {
            val store = entity("store").copy(title = "The store")
            toadieSays(store)
            val orders = asset("orders")
            val customers = asset("customers")
            val agent = key()
            agent.suggest(adding(orders.id, store, note = "In its README"), adding(customers.id, store, usedBy))
            val before = admin.revision(orders.id)

            val decision = approve(list("&assetId=${orders.id}").items.single().id)

            assertEquals(listOf(1, 1, 0), listOf(decision.decided, decision.changed, decision.skipped.size))
            val reference = references(orders.id).single()
            assertEquals(listOf(same, "resource", store.identifier), reference.let { listOf(it.kind, it.blueprint, it.identifier) })
            assertEquals(listOf("In its README", "Test", false), reference.let { listOf(it.note, it.createdByName, it.byAgent) })
            assertEquals(listOf("The store", ToadieState.CURRENT), listOf(reference.title, reference.toadieState))
            val line = admin.lastEvent(orders.id)
            assertEquals(AssetEventType.REFERENCE_ADDED.name, line.type.toString())
            assertEquals(listOf(adminId, false), listOf(line.userId, line.byAgent))
            val params = mapOf("kind" to "SAME", "blueprint" to "resource", "identifier" to store.identifier, "suggestedBy" to agent.name)
            assertEquals(params, line.params)
            assertEquals(before, admin.revision(orders.id))

            val other = only()
            assertEquals(HttpStatusCode.NoContent, approveOne(other.id).status)
            assertEquals(usedBy, references(customers.id).single().kind)
            assertEquals(agent.name, admin.lastEvent(customers.id).params["suggestedBy"])
            assertEquals(other.assetRevision, admin.revision(customers.id))
            assertEquals(emptyList(), list().items)
        }
    }

    @Test
    fun `an approved removal takes the reference away, one or in bulk, and its history line names the key`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            val agent = key()
            val first = admin.say(orders.id, store, note = "Said by a person")
            val second = admin.say(orders.id, other)
            val revision = admin.revision(orders.id)
            agent.suggest(SuggestedReferenceRemoval(first.id))

            assertEquals(1, approve(only().id).changed)

            assertEquals(listOf(second.id), references(orders.id).map { it.id })
            val line = admin.lastEvent(orders.id)
            assertEquals(AssetEventType.REFERENCE_REMOVED.name, line.type.toString())
            assertEquals(listOf(store.identifier, agent.name), listOf(line.params["identifier"], line.params["suggestedBy"]))
            assertEquals("Said by a person", line.params["note"])

            agent.suggest(SuggestedReferenceRemoval(second.id))
            assertEquals(HttpStatusCode.NoContent, approveOne(only().id).status)
            assertEquals(emptyList(), references(orders.id))
            assertEquals(revision, admin.revision(orders.id))
        }
    }

    @Test
    fun `two keys that say the same change one reference once, and the line names both`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val said = admin.say(orders.id, leaves)
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "same"), SuggestedReferenceRemoval(said.id))
            two.suggest(
                adding(orders.id, store.copy(identifier = store.identifier.uppercase()), note = "same"), SuggestedReferenceRemoval(said.id),
            )
            val events = admin.eventCount(orders.id)

            val decision = approveAll()

            assertEquals(listOf(4, 1, 0), listOf(decision.decided, decision.changed, decision.skipped.size))
            assertEquals(store.identifier, references(orders.id).single().identifier)
            val lines = admin.assetEvents(orders.id).take(admin.eventCount(orders.id) - events)
            assertEquals(listOf("${one.name}, ${two.name}", "${one.name}, ${two.name}"), lines.map { it.params["suggestedBy"] })
        }
    }

    @Test
    fun `names in two spellings that mean two entities are two references`() = shop { shop ->
        with(shop) {
            val low = entity("Twin")
            val high = entity("TWIN")
            toadieSays(low, high)
            val orders = asset("orders")
            key().suggest(adding(orders.id, low))
            key().suggest(adding(orders.id, high))

            assertEquals(2, approveAll().decided)

            assertEquals(setOf(low.identifier, high.identifier), references(orders.id).map { it.identifier }.toSet())
        }
    }

    @Test
    fun `references are approved in one call with every other kind, and an asset counts once`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val customers = asset("customers")
            val owner = admin.createOwner()
            val revision = admin.revision(orders.id)
            key().suggest(
                SuggestedDescription(orders.id, "Orders"), SuggestedOwner(orders.id, owner.id), adding(orders.id, store),
                SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, orders.id, customers.id)),
            )

            val decision = approveAll()

            assertEquals(listOf(4, 2, 0), listOf(decision.decided, decision.changed, decision.skipped.size))
            assertEquals(revision + 1, admin.revision(orders.id), "the description and the owner, and not the reference")
            assertEquals(owner.key, admin.assetDetail(orders.id).asset.owner?.key)
            assertEquals(1, references(orders.id).size)
        }
    }

    @Test
    fun `a reference that an agent adds at once is marked as one, on the asset and by its id`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val service = app.attributes[ToadieReferenceServiceKey]
            val request = ToadieReferenceRequest(same, store.blueprint, store.identifier)

            val id = service.create(orders.id, request, key().serviceUserId, Reach.EVERYTHING)

            assertTrue(references(orders.id).single().byAgent)
            assertEquals(true, service.read(id)?.byAgent)
        }
    }

    @Test
    fun `an approval emits the event of each reference it added or removed, and its note is in no log`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val customers = asset("customers")
            val secret = "secret-${UUID.randomUUID()}"
            val agent = key()
            val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                withAuditCapture { capture ->
                    suspend fun audited(event: String, reference: UInt) = assertNotNull(
                        capture.awaitEvent { it.message == event && it.hasKeyValue("referenceId", reference.toLong()) },
                    ).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong())) }

                    for (bulk in listOf(true, false)) {
                        val asset = if (bulk) orders.id else customers.id
                        val said = admin.say(asset, leaves)
                        agent.suggest(adding(asset, store, note = secret), SuggestedReferenceRemoval(said.id))
                        if (bulk) approveAll()
                        for (row in list().items) assertEquals(HttpStatusCode.NoContent, approveOne(row.id).status)
                        audited("toadie_reference.created", references(asset).single().id)
                        audited("toadie_reference.deleted", said.id)
                    }
                    assertEquals(0, capture.events.count { it.message.startsWith("asset.metadata") }, "no metadata was changed")
                }
                val rendered = everything.events.joinToString("\n") { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                }
                assertFalse(secret in rendered)
                assertFalse(admin.assetEvents(orders.id).any { event -> event.params.values.any { secret in it } })
            } finally {
                everything.detach()
            }
        }
    }

    // --- What is not approved ---------------------------------------------------------------------------------------------------

    @Test
    fun `no service account approves a reference, one or in bulk`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            agent.suggest(adding(orders.id, store))
            val id = only().id

            assertFailsWith<ForbiddenException> { service.approve(listOf(id), agent.serviceUserId) }
            assertFailsWith<ForbiddenException> { service.approveOne(id, SuggestionApproveOneRequest(), key().serviceUserId) }

            assertEquals(SuggestionCondition.OK, only().condition)
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `what needs a look is skipped in bulk and stays, beside what is ready`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val moves = entity("moves")
            val argued = entity("argued")
            val refused = entity("refused")
            toadieSays(store, moves, argued, refused)
            val orders = asset("orders")
            val totals = asset("order_totals")
            val one = key()
            val two = key()
            two.suggest(adding(orders.id, refused, note = "no"))
            one.suggest(
                adding(orders.id, store), adding(orders.id, moves), adding(orders.id, argued, note = "one"), adding(orders.id, refused),
                adding(totals.id, store),
            )
            reject(of(two).id)
            two.suggest(adding(orders.id, argued, note = "two"))
            // The one that was meant is gone and another has its name.
            toadieSays(store, entity("moves"), argued, refused)
            keepOnlyOrders()

            val decision = approve(*list("&clientId=${one.clientId}").items.map { it.id }.toUIntArray())

            assertEquals(listOf(1, 1), listOf(decision.decided, decision.changed))
            val left = setOf(
                SuggestionSkipReason.CHANGED_SINCE, SuggestionSkipReason.RIVAL, SuggestionSkipReason.REJECTED_BEFORE,
                SuggestionSkipReason.ASSET_REMOVED,
            )
            assertEquals(left, decision.skipped.map { it.why }.toSet())
            assertEquals(4, list("&clientId=${one.clientId}").items.size)
            assertEquals(listOf(store.identifier), references(orders.id).map { it.identifier })
        }
    }

    @Test
    fun `force passes names that changed and a rejection, and the names then mean what they mean now`() = shop { shop ->
        with(shop) {
            val taken = entity("taken")
            val gone = entity("gone")
            val refused = entity("refused")
            toadieSays(taken, gone, refused)
            val orders = asset("orders")
            val one = key()
            val two = key()
            two.suggest(adding(orders.id, refused))
            one.suggest(adding(orders.id, taken), adding(orders.id, gone), adding(orders.id, refused, note = "again"))
            reject(of(two).id)
            two.suggest(adding(orders.id, gone, note = "a rival"))
            val heir = entity("taken").copy(title = "The heir")
            toadieSays(heir, refused)

            for (row in list("&clientId=${one.clientId}").items) {
                val why = if (row.condition == SuggestionCondition.REJECTED_BEFORE) "rejected-before" else "changed-since"
                approveOne(row.id).assertConflict(why)
                approveOne(row.id, SuggestionApproveOneRequest(force = true, revision = row.assetRevision + 1))
                    .assertConflict("revision-changed")
                val forced = force(row.id)
                assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
            }

            val now = references(orders.id).associate { it.identifier to (it.title to it.toadieState) }
            val expected = mapOf(
                heir.identifier to ("The heir" to ToadieState.CURRENT),
                refused.identifier to (null to ToadieState.CURRENT),
                gone.identifier to (null to ToadieState.NOT_READ),
            )
            assertEquals(expected, now)
            assertEquals(SuggestionCondition.ALREADY_SO, of(two).condition, "the rival still waits, and the asset says it now")
        }
    }

    @Test
    fun `force does not pass a reference that was added and taken off again since the person looked`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            one.suggest(adding(orders.id, store))
            suspend fun addAndTakeOff() {
                val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, store.blueprint, store.identifier, null)
                val response = admin.postJson("/api/v1/assets/${orders.id}/toadie-references", request)
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val added = response.body<ToadieReferenceResponse>()
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${added.id}").status)
            }
            addAndTakeOff()
            val before = only()
            addAndTakeOff()
            assertEquals(SuggestionCondition.CHANGED_SINCE, only().condition, "the same name as before")

            val stale = SuggestionApproveOneRequest(force = true, revision = before.assetRevision, conditionStamp = before.conditionStamp)
            approveOne(before.id, stale).assertConflict("condition-changed")
            assertEquals(emptyList(), references(orders.id))
            assertEquals(before.id, only().id, "it still waits")

            val forced = force(before.id)
            assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
            assertEquals(listOf(store.identifier), references(orders.id).map { it.identifier })
        }
    }

    @Test
    fun `force does not pass names that mean another entity since the person looked, though it was changed since already`() =
        shop { shop ->
            with(shop) {
                val store = entity("store")
                toadieSays(store)
                val orders = asset("orders")
                key().suggest(adding(orders.id, store))
                // Added and taken off: changed since, whatever the names go on to mean.
                val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, store.blueprint, store.identifier, null)
                val response = admin.postJson("/api/v1/assets/${orders.id}/toadie-references", request)
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val added = response.body<ToadieReferenceResponse>()
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${added.id}").status)
                val before = only()
                assertEquals(SuggestionCondition.CHANGED_SINCE, before.condition)
                val events = admin.eventCount(orders.id)

                // A publish: the same names, another entity.
                val other = entity("store").copy(identifier = store.identifier)
                toadieSays(other)
                assertEquals(SuggestionCondition.CHANGED_SINCE, only().condition, "the same name as before")
                assertEquals(events, admin.eventCount(orders.id), "nothing of it is in the history")

                val seen = SuggestionApproveOneRequest(force = true, revision = before.assetRevision)
                val stale = seen.copy(conditionStamp = before.conditionStamp)
                approveOne(before.id, stale).assertConflict("condition-changed")
                assertEquals(emptyList(), references(orders.id))
                assertEquals(before.id, only().id, "it still waits")

                val forced = force(before.id)
                assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
                assertEquals(listOf(store.identifier), references(orders.id).map { it.identifier })
            }
        }

    @Test
    fun `force passes a rival, to add and to remove, and the event says so`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "one"), adding(orders.id, leaves))
            two.suggest(adding(orders.id, store, note = "two"))
            val said = admin.say(orders.id, leaves)
            two.suggest(SuggestedReferenceRemoval(said.id))

            val disputed = list("&clientId=${two.clientId}").items
            assertEquals(setOf(SuggestionAction.ADD, SuggestionAction.REMOVE), disputed.mapTo(HashSet()) { it.action })
            withAuditCapture { capture ->
                for (row in disputed) {
                    assertEquals(SuggestionCondition.RIVAL, row.condition)
                    approveOne(row.id).assertConflict("rival")
                    assertEquals(HttpStatusCode.NoContent, force(row.id).status)
                    val event = capture.awaitEvent {
                        it.message == "suggestion.approved" && it.hasKeyValue("suggestionId", row.id.toLong())
                    }
                    assertTrue(assertNotNull(event).hasKeyValue("forced", true))
                }
            }

            assertEquals(listOf(store.identifier to "two"), references(orders.id).map { it.identifier to it.note })
        }
    }

    @Test
    fun `an asset that is gone from its database is not given or relieved of a reference, forced or not`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val totals = asset("order_totals")
            val said = admin.say(totals.id, store)
            key().suggest(adding(totals.id, other), SuggestedReferenceRemoval(said.id))
            keepOnlyOrders()

            for (row in list().items) {
                assertEquals("The asset is no longer in its database", approveOne(row.id).assertConflict("asset-removed"))
                assertEquals("The asset is no longer in its database", force(row.id).assertConflict("asset-removed"))
            }

            assertEquals(2, list().items.size)
            assertEquals(listOf(said.id), references(totals.id).map { it.id })
        }
    }

    @Test
    fun `a reference that somebody took off does not come back unless a person forces it`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val id = only().id
            admin.unsay(admin.say(orders.id, store).id)

            assertEquals(listOf(SuggestionSkip(id, SuggestionSkipReason.CHANGED_SINCE)), approve(id).skipped)
            approveOne(id).assertConflict("changed-since")
            assertEquals(emptyList(), references(orders.id))

            assertEquals(HttpStatusCode.NoContent, force(id).status)
            assertEquals(1, references(orders.id).size)
        }
    }

    @Test
    fun `one that is already so is approved alone too and writes nothing`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val said = admin.say(orders.id, leaves)
            key().suggest(adding(orders.id, store, note = "the agent's"), SuggestedReferenceRemoval(said.id))
            admin.say(orders.id, store)
            admin.unsay(said.id)
            val events = admin.eventCount(orders.id)

            for (row in list().items) assertEquals(HttpStatusCode.NoContent, approveOne(row.id).status)

            assertEquals(listOf<String?>(null), references(orders.id).map { it.note })
            assertEquals(events, admin.eventCount(orders.id))
        }
    }

    @Test
    fun `only the note of a reference to add can be edited, and what a request says of a link does not fit it`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val said = admin.say(orders.id, leaves)
            val agent = key()
            agent.suggest(adding(orders.id, store, note = "the agent's"), SuggestedReferenceRemoval(said.id))
            val (removal, addition) = list().items.sortedBy { it.action != SuggestionAction.REMOVE }
            val owner = admin.createOwner().id
            val requests = listOf(
                addition.id to SuggestionApproveOneRequest(ownerId = owner),
                addition.id to SuggestionApproveOneRequest(origin = DataOrigin.CALCULATED),
                addition.id to SuggestionApproveOneRequest(transformation = LinkTransformation.COPY),
                addition.id to SuggestionApproveOneRequest(
                    force = true, revision = addition.assetRevision, linkSeen = SuggestionLinkSeen(null, null),
                ),
                addition.id to SuggestionApproveOneRequest(text = "x".repeat(2_001)),
                addition.id to SuggestionApproveOneRequest(text = "a\u0001b"),
                removal.id to SuggestionApproveOneRequest(text = "My note"),
                removal.id to SuggestionApproveOneRequest(text = ""),
                removal.id to SuggestionApproveOneRequest(text = "   "),
            )

            for ((id, request) in requests) assertEquals(HttpStatusCode.BadRequest, approveOne(id, request).status, "$request")

            assertEquals(2, list().items.size)
            assertEquals(listOf(said.id), references(orders.id).map { it.id })
        }
    }

    @Test
    fun `a note a person changed is the note of the reference, and the history and the audit event say it was edited`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            agent.suggest(adding(orders.id, store, note = "the agent's"))
            val row = only()
            val secret = "secret-${UUID.randomUUID()}"

            withAuditCapture { capture ->
                val response = approveOne(row.id, SuggestionApproveOneRequest(text = "  $secret  "))
                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
                val event = assertNotNull(
                    capture.awaitEvent { it.message == "suggestion.approved" && it.hasKeyValue("suggestionId", row.id.toLong()) },
                )
                assertTrue(event.hasKeyValue("edited", true))
                assertFalse(capture.events.any { logged -> logged.keyValuePairs.orEmpty().any { secret in it.value.toString() } })
            }

            val reference = references(orders.id).single()
            assertEquals(listOf(secret, "Test", false), reference.let { listOf(it.note, it.createdByName, it.byAgent) })
            val line = admin.lastEvent(orders.id)
            assertEquals(AssetEventType.REFERENCE_ADDED.name, line.type.toString())
            assertEquals(listOf(agent.name, "true"), listOf(line.params["suggestedBy"], line.params["suggestionEdited"]))
            assertFalse(line.params.values.any { secret in it })
            val decided = list("&status=APPROVED").items.single()
            assertEquals(listOf("the agent's", true), listOf(decided.text, decided.edited))
        }
    }

    @Test
    fun `a blank note takes the note away, a person may give one, and the agent's own is no edit`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val cases = listOf(
                // What the agent wrote, what the person sends, the note of the reference, and whether that is an edit.
                Case("orders", "the agent's", "", null, true),
                Case("customers", "the agent's", "  the agent's  ", "the agent's", false),
                Case("order_totals", null, "a person's", "a person's", true),
            )
            val agent = key()
            for (case in cases) {
                val asset = asset(case.path)
                agent.suggest(adding(asset.id, store, note = case.agents))
                val response = approveOne(only().id, SuggestionApproveOneRequest(text = case.sent))
                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

                assertEquals(case.note, references(asset.id).single().note, "$case")
                val edited = list("&status=APPROVED&assetId=${asset.id}").items.single().edited
                assertEquals(case.edited, edited, "$case")
                assertEquals(if (case.edited) "true" else null, admin.lastEvent(asset.id).params["suggestionEdited"], "$case")
            }

            // Neither said anything, so a blank text says nothing new.
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            agent.suggest(adding(orders.id, other))
            assertEquals(HttpStatusCode.NoContent, approveOne(only().id, SuggestionApproveOneRequest(text = "   ")).status)
            assertNull(references(orders.id).single { it.identifier == other.identifier }.note)
            assertNull(admin.lastEvent(orders.id).params["suggestionEdited"])
        }
    }

    @Test
    fun `another note for a reference the asset has already is a 409, and without one nothing is written`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store, note = "the agent's"))
            val before = only()
            // Added since the person looked.
            admin.say(orders.id, store)
            val events = admin.eventCount(orders.id)
            assertEquals(SuggestionCondition.ALREADY_SO, only().condition)

            for (request in listOf(
                SuggestionApproveOneRequest(text = "a person's"),
                SuggestionApproveOneRequest(text = ""),
                SuggestionApproveOneRequest(text = "a person's", revision = before.assetRevision + 1),
                SuggestionApproveOneRequest(text = "a person's", force = true, revision = before.assetRevision),
            )) {
                val detail = approveOne(before.id, request).assertConflict("already-so")
                assertContains(detail, "reference")
            }

            assertEquals(before.id, only().id, "it still waits")
            assertEquals(HttpStatusCode.NoContent, approveOne(before.id, SuggestionApproveOneRequest(text = "the agent's")).status)
            assertEquals(listOf<String?>(null), references(orders.id).map { it.note })
            assertEquals(events, admin.eventCount(orders.id))
            assertFalse(list("&status=APPROVED").items.single().edited)
        }
    }

    @Test
    fun `an approval with another note is a yes to the reference, so an earlier rejection no longer stands`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            val three = key()
            one.suggest(adding(orders.id, store, note = "one"))
            two.suggest(adding(orders.id, store, note = "two"))
            three.suggest(adding(orders.id, store, note = "two"))
            reject(of(one).id, "No")
            val row = of(two)
            assertEquals(SuggestionCondition.REJECTED_BEFORE, row.condition)
            approveOne(row.id, SuggestionApproveOneRequest(text = "a person's")).assertConflict("rejected-before")

            val request = SuggestionApproveOneRequest(text = "a person's", force = true, revision = row.assetRevision)
            assertEquals(HttpStatusCode.NoContent, approveOne(row.id, request).status)

            assertEquals(listOf("a person's"), references(orders.id).map { it.note })
            assertNull(of(three).earlierRejection)
            admin.unsay(references(orders.id).single().id)
            val again = one.suggest(adding(orders.id, store, note = "one"))
            assertEquals(listOf(0, 1), listOf(again.refused.size, again.suggested))
        }
    }

    @Test
    fun `a row whose action a reference does not have is refused, forced or not`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val id = only().id
            // The table keeps an entity on a suggestion to add only, so the damage takes that too.
            ScheduledCopyDatabase.sql("UPDATE suggestions SET action = 'SET', toadie_id = NULL, toadie_ids_era = NULL WHERE id = $id")

            assertEquals(0, approve(id).decided)
            force(id).assertConflict("changed-since")

            assertEquals(id, only().id)
            assertEquals(emptyList(), references(orders.id))
        }
    }

    // --- The limit --------------------------------------------------------------------------------------------------------------

    @Test
    fun `an asset takes at most fifty, removals first, and the message speaks of references`() = shop { shop ->
        with(shop) {
            val first = entity("first")
            val second = entity("second")
            val third = entity("third")
            toadieSays(first, second, third)
            val orders = asset("orders")
            fill(orders.id, adminId, MAX_TOADIE_REFERENCES_PER_ASSET)
            val leaving = references(orders.id).first()
            val agent = key()
            agent.suggest(adding(orders.id, first), adding(orders.id, second))
            val (firstId, secondId) = list("&sort=id").items.map { it.id }

            val message = force(firstId).assertConflict("limit")
            assertContains(message, "50 references")
            assertFalse("classification" in message, message)
            approveOne(firstId, SuggestionApproveOneRequest(revision = 999)).assertConflict("limit")

            agent.suggest(SuggestedReferenceRemoval(leaving.id), adding(asset("customers").id, third))
            val decision = approveAll()

            assertEquals(3, decision.decided, "the removal makes room for one, and the other asset is not full")
            assertEquals(listOf(SuggestionSkip(secondId, SuggestionSkipReason.LIMIT)), decision.skipped)
            assertEquals(MAX_TOADIE_REFERENCES_PER_ASSET, references(orders.id).size)
            assertTrue(references(orders.id).any { it.identifier == first.identifier })
            assertEquals(secondId, only().id)
        }
    }

    // --- Locks ------------------------------------------------------------------------------------------------------------------

    @Test
    fun `an approval waits for a publish and adds what the row means then, under the names of then`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val id = only().id
            val publish = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    val approval = async(Dispatchers.IO) { approve(id) }
                    awaitBlockedBy(publish.pid)
                    withContext(Dispatchers.IO) {
                        publish.connection.createStatement().use {
                            it.execute("UPDATE toadie_entities SET identifier = 'renamed-$tag' WHERE id = ${store.id}")
                        }
                        publish.connection.commit()
                    }
                    publish.release()
                    assertEquals(1, approval.await().changed)
                }
            } finally {
                publish.release()
            }
            assertEquals("renamed-$tag", admin.lastEvent(orders.id).params["identifier"])
        }
    }

    @Test
    fun `an approval that waits for a publish holds no owner and no reference that the publish writes`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val owner = admin.createOwner()
            val said = admin.say(orders.id, leaves)
            key().suggest(SuggestedOwner(orders.id, owner.id), adding(orders.id, store), SuggestedReferenceRemoval(said.id))
            val publish = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    val approval = async(Dispatchers.IO) { approveAll() }
                    awaitBlockedBy(publish.pid)
                    withContext(Dispatchers.IO) {
                        publish.connection.createStatement().use {
                            // In the order of a publish: the status row, then owners, then the references' table and its rows.
                            it.execute("SELECT id FROM owners WHERE id = ${owner.id} FOR NO KEY UPDATE NOWAIT")
                            it.execute("LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE NOWAIT")
                            it.execute("SELECT id FROM asset_toadie_references WHERE id = ${said.id} FOR UPDATE NOWAIT")
                        }
                    }
                    publish.release()
                    assertEquals(3, approval.await().decided)
                }
            } finally {
                publish.release()
            }
            assertEquals(listOf(store.identifier), references(orders.id).map { it.identifier })
        }
    }

    @Test
    fun `a removal waits for the references' table before it holds the row`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val said = admin.say(orders.id, store)
            key().suggest(SuggestedReferenceRemoval(said.id))
            val id = only().id
            // A publish whose status row the approval gave up on, or did not meet: it has the table and goes on to the rows.
            val publish = holdLocks(
                "LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl,
            )
            try {
                coroutineScope {
                    val approval = async(Dispatchers.IO) { approve(id) }
                    awaitBlockedBy(publish.pid)
                    withContext(Dispatchers.IO) {
                        publish.connection.createStatement().use {
                            it.execute("SELECT id FROM asset_toadie_references WHERE id = ${said.id} FOR UPDATE NOWAIT")
                        }
                    }
                    publish.release()
                    assertEquals(1, approval.await().decided)
                }
            } finally {
                publish.release()
            }
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `an approval waits for a person who is adding the same reference, and then writes nothing`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val id = only().id
            val person = holdLocks(
                "SELECT id FROM assets WHERE id = ${orders.id} FOR NO KEY UPDATE",
                "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, toadie_id, created_by, created_at) " +
                    "VALUES (${orders.id}, 'SAME', 'resource', '${store.identifier}', ${store.id}, $adminId, 1)",
                url = ScheduledCopyDatabase.jdbcUrl,
            )
            try {
                coroutineScope {
                    val approval = async(Dispatchers.IO) { approve(id) }
                    awaitBlockedBy(person.pid)
                    withContext(Dispatchers.IO) { person.connection.commit() }
                    person.release()
                    assertEquals(listOf(1, 0), approval.await().let { listOf(it.decided, it.changed) })
                }
            } finally {
                person.release()
            }
            assertEquals(1, references(orders.id).size)
        }
    }

    // --- The owner that would follow --------------------------------------------------------------------------------------------

    @Test
    fun `the list says which owner an addition would bring, and that a second team would take it away`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val again = entity("again", payments)
            val rival = entity("rival", retail)
            val nobodys = entity("nobodys")
            toadieSays(payments, retail, store, again, rival, nobodys)
            val paid = admin.tiedOwner(payments).ref()
            admin.tiedOwner(retail)
            val orders = asset("orders")
            val own = admin.createOwner()
            admin.setOwner(orders.id, own.id)
            val agent = key()
            agent.suggest(
                adding(orders.id, store), adding(orders.id, again), adding(orders.id, rival), adding(orders.id, nobodys),
                adding(asset("customers").id, store, usedBy),
            )
            suspend fun effects() = list("&assetId=${orders.id}").items.associate { it.reference?.identifier to it.reference?.ownerEffect }
            suspend fun id(identifier: String) = list("&assetId=${orders.id}").items.single { it.reference?.identifier == identifier }.id
            val before = effects()

            assertEquals(ToadieOwnerEffect(null, paid), before[store.identifier])
            assertEquals(ToadieOwnerEffect(null, paid), before[again.identifier])
            assertNull(before[nobodys.identifier], "an entity without a team changes nothing")
            assertNull(list("&assetId=${asset("customers").id}").items.single().reference?.ownerEffect, "one that is only used by it")
            assertEquals(own.key, list("&assetId=${orders.id}").items.first().current.owner?.key)

            approve(id(store.identifier))
            assertEquals(paid, admin.assetDetail(orders.id).asset.toadieOwner?.owner, "as the list said")
            val after = effects()
            assertNull(after[again.identifier], "another entity of the same team")
            assertEquals(ToadieOwnerEffect(paid, null), after[rival.identifier], "two teams give none")

            approve(id(rival.identifier))
            assertNull(admin.assetDetail(orders.id).asset.toadieOwner, "as the list said")
            assertEquals(own.key, admin.assetDetail(orders.id).asset.owner?.key, "the owner given by hand stays")
        }
    }

    @Test
    fun `the list says which owner a removal would take away, or bring back`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val rival = entity("rival", retail)
            toadieSays(payments, retail, store, rival)
            val paid = admin.tiedOwner(payments).ref()
            val sold = admin.tiedOwner(retail).ref()
            val both = asset("orders")
            val one = asset("customers")
            val removals = listOf(admin.say(both.id, store), admin.say(both.id, rival), admin.say(one.id, store)).map { it.id }
            key().suggest(*removals.map { SuggestedReferenceRemoval(it) }.toTypedArray())

            val effects = list().items.associate { it.reference?.referenceId to it.reference?.ownerEffect }

            val expected = listOf(ToadieOwnerEffect(null, sold), ToadieOwnerEffect(null, paid), ToadieOwnerEffect(paid, null))
            assertEquals(removals.zip(expected).toMap<UInt?, ToadieOwnerEffect?>(), effects)
        }
    }

    @Test
    fun `no owner effect is said where approving writes nothing, while Toadie is not read, or once decided`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            admin.tiedOwner(payments)
            val orders = asset("orders")
            val totals = asset("order_totals")
            val agent = key()
            agent.suggest(adding(orders.id, store), adding(totals.id, store))
            suspend fun effects() = list().items.map { it.reference?.ownerEffect?.toadieOwnerThen != null }
            assertEquals(listOf(true, true), effects())

            hold("REVISION_WENT_BACK")
            assertEquals(listOf(false, false), effects(), "a reading is held back, so the names mean nothing yet")
            hold(null)
            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(listOf(false, false), effects(), "Toadie is not read")
            // Never found, by the names that mean the entity by now: approving the suggestion would write nothing.
            ScheduledCopyDatabase.sql(
                "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_by, created_at) " +
                    "VALUES (${orders.id}, 'SAME', 'resource', '${store.identifier}', $adminId, 1)",
            )
            connections().saveForTest()
            ScheduledCopyDatabase.postponeClock()
            keepOnlyOrders()
            val rows = list().items.associate { it.condition to it.reference?.ownerEffect }
            assertEquals(setOf(SuggestionCondition.ALREADY_SO, SuggestionCondition.ASSET_REMOVED), rows.keys)
            assertTrue(rows.values.all { it == null }, "$rows")

            reject(list("&condition=ASSET_REMOVED").items.single().id)
            assertNull(list("&status=REJECTED").items.single { it.kind == SuggestionKind.REFERENCE }.reference?.ownerEffect)
        }
    }
}
