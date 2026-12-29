package ch.nokillswit

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.OwnSuggestion
import ch.nokillswit.suggestions.SUGGESTION_DEFAULT_SORT
import ch.nokillswit.suggestions.SuggestOutcome
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedReference
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionCounts
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionService
import ch.nokillswit.suggestions.SuggestionServiceKey
import ch.nokillswit.suggestions.factName
import ch.nokillswit.toadie.ToadieEntity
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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * An agent suggests a reference to Toadie, to add or to remove (V32): what is stored and refused, what a row says as Toadie changes
 * under it, and how it is judged under every condition. No tool makes such a suggestion yet, so `suggest` is called here as one would.
 * Over the database that has a copy of Toadie to ask, as `ToadieOwnerTest`. That a waiting one shows nowhere is
 * `SuggestionSeparationTest`.
 */
class SuggestionReferenceTest {
    private val fixture = ToadieOwnerFixture()
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** A shop whose administrator decides, and keys that suggest about it. */
    private inner class Shop(
        private val builder: ApplicationTestBuilder,
        val admin: HttpClient,
        val adminId: UInt,
        val database: DatabaseResponse,
    ) {
        val service: SuggestionService get() = fixture.app.attributes[SuggestionServiceKey]

        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun key(): McpAgent = with(fixture) { builder.agent(adminId) }

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}&pageSize=100$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun only(): SuggestionResponse = list().items.single()

        suspend fun of(key: McpAgent): SuggestionResponse = list("&clientId=${key.clientId}").items.single()

        suspend fun McpAgent.suggest(vararg facts: SuggestedFact, reach: Reach = Reach.EVERYTHING): SuggestOutcome =
            service.suggest(clientId, serviceUserId, facts.toList(), reach)

        suspend fun McpAgent.own(): List<OwnSuggestion> =
            service.listOwn(clientId, SuggestionFilter(), PageRequest(1, 100, SUGGESTION_DEFAULT_SORT), Reach.EVERYTHING).items

        suspend fun reject(id: UInt, reason: String? = null) {
            val response = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id), reason))
            assertEquals(1, response.body<SuggestionDecisionResponse>().decided)
        }

        /** An import that finds the table `orders` and nothing else. */
        suspend fun keepOnlyOrders() {
            val orders = TableSnapshot("orders", columns = listOf(columnOf("id", "integer")))
            admin.importSchemas(database.id, SchemaSnapshot("public", null, listOf(orders)), complete = true)
        }

        suspend fun references(asset: UInt) = admin.get("/api/v1/assets/$asset/toadie-references").body<ToadieReferenceList>().items
    }

    /** Runs [block] on an application whose Toadie is read, unless [reads] is false. */
    private fun shop(reads: Boolean = true, block: suspend ToadieOwnerFixture.(Shop) -> Unit) = testApplication {
        with(fixture) {
            readingToadie("integration.enabled" to "true")
            if (!reads) connections().saveForTest(apiKey = null, enabled = false)
            val (admin, adminId) = administratorAndId()
            block(Shop(this@testApplication, admin, adminId, admin.shopDatabase()))
        }
    }

    private fun adding(asset: UInt, entity: ToadieEntity, kind: ToadieReferenceKind = same, note: String? = null) =
        SuggestedReferenceAddition(asset, ToadieReferenceRequest(kind, entity.blueprint, entity.identifier, note))

    private fun ToadieEntity.titled(title: String) = copy(title = title)

    private fun md5(text: String) = MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** What the row of a suggestion holds that no answer says. */
    private class Row(val subject: String, val baseHash: String?, val createdAt: Long)

    private suspend fun rowOf(id: UInt): Row = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT subject, base_hash, created_at FROM suggestions WHERE id = ").bind(id)
            .rows { Row(it.text("subject"), it.textOrNull("base_hash"), it.long("created_at")) }.single()
    }

    private suspend fun waiting(): List<UInt> = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT id FROM suggestions WHERE status = 'PENDING' ORDER BY id").rows { it.id("id") }
    }

    private fun hold(problem: String?) =
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = ${problem?.let { "'$it'" } ?: "NULL"} WHERE id = 1")

    private suspend fun HttpResponse.assertConflict(why: String) {
        val text = bodyAsText()
        assertEquals(HttpStatusCode.Conflict, status, text)
        assertEquals("urn:hypatia:suggestion-$why", Json.decodeFromString<ProblemDetail>(text).type, text)
    }

    // --- What is stored, and what a person reads ------------------------------------------------------------------------------

    @Test
    fun `a reference to add waits with its names and what they mean, and the asset stays as it is`() = shop { shop ->
        with(shop) {
            val store = entity("Store").titled("The store")
            toadieSays(store)
            val orders = asset("orders")
            val owner = admin.createOwner()
            admin.setOwner(orders.id, owner.id)
            val before = listOf(admin.revision(orders.id), admin.eventCount(orders.id))

            assertEquals(1, key().suggest(adding(orders.id, store, note = "Found in its README")).suggested)

            val row = only()
            assertEquals(listOf(SuggestionKind.REFERENCE, SuggestionAction.ADD), listOf(row.kind, row.action))
            assertEquals(
                SuggestedReference(same, "resource", store.identifier, null, "The store", ToadieState.CURRENT, null), row.reference,
            )
            assertEquals(listOf("Found in its README", orders.id), listOf(row.text, row.asset.id))
            assertEquals(SuggestionCondition.OK, row.condition)
            assertEquals(owner.key, row.current.owner?.key, "the owner that somebody gave the asset")
            val stored = rowOf(row.id)
            assertEquals("ref:SAME:" + md5("resource\u001F" + store.identifier.lowercase()), stored.subject)
            assertEquals(md5(store.id.toString()), stored.baseHash)
            assertEquals(before, listOf(admin.revision(orders.id), admin.eventCount(orders.id)))
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `a reference to remove keeps the names it went by, and says what its asset's list says of it`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val said = admin.say(orders.id, store, usedBy)
            toadieSays(store.copy(identifier = "renamed-$tag").titled("The store"))

            assertEquals(1, key().suggest(SuggestedReferenceRemoval(said.id)).suggested)

            val row = only()
            assertEquals(listOf(SuggestionKind.REFERENCE, SuggestionAction.REMOVE), listOf(row.kind, row.action))
            assertNull(row.text)
            val names = SuggestedReference(usedBy, "resource", "renamed-$tag", said.id, "The store", ToadieState.CURRENT, null)
            assertEquals(names, row.reference)
            assertEquals(SuggestionCondition.OK, row.condition)
            assertEquals("unref:${said.id}", rowOf(row.id).subject)
            assertNull(rowOf(row.id).baseHash)
            assertEquals(1, references(orders.id).size)

            // Another entity takes the name: the reference to remove is of the one that is gone.
            toadieSays(entity("x").copy(identifier = "renamed-$tag").titled("The heir"))
            val gone = only()
            assertEquals(listOf(ToadieState.GONE, "The store"), listOf(gone.reference?.toadieState, gone.reference?.title))
            assertEquals(references(orders.id).single().goneSince, assertNotNull(gone.reference?.goneSince))
            assertEquals(SuggestionCondition.OK, gone.condition, "a removal names the reference, whatever its entity became")

            connections().saveForTest(apiKey = null, enabled = false)
            val unread = only()
            assertEquals(listOf(SuggestionCondition.OK, ToadieState.NOT_READ), listOf(unread.condition, unread.reference?.toadieState))
            assertEquals("renamed-$tag", unread.reference?.identifier)
        }
    }

    @Test
    fun `each suggestion of a page says its own reference, beside the ones that have none`() = shop { shop ->
        with(shop) {
            val first = entity("first").titled("First")
            val second = entity("second").titled("Second")
            toadieSays(first, second)
            val orders = asset("orders")
            val customers = asset("customers")
            val said = admin.say(customers.id, first)
            key().suggest(
                adding(orders.id, first), adding(orders.id, second, usedBy), adding(customers.id, second),
                SuggestedReferenceRemoval(said.id),
                SuggestedDescription(orders.id, "words"),
            )

            val found = list().items.map { Triple(it.asset.id, it.reference?.kind, it.reference?.title) }.toSet()

            val expected = setOf(
                Triple(orders.id, same, "First"), Triple(orders.id, usedBy, "Second"), Triple(customers.id, same, "Second"),
                Triple(customers.id, same, "First"), Triple(orders.id, null, null),
            )
            assertEquals(expected, found)
            assertEquals(4, list("&kind=REFERENCE").items.size)
        }
    }

    // --- What is refused ------------------------------------------------------------------------------------------------------

    @Test
    fun `an entity the copy does not have is refused by item while the copy can be asked, and nothing is stored`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            admin.say(asset("customers").id, leaves)
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            val waitedBefore = waiting()

            for (missing in listOf(entity("nobody"), leaves)) {
                val refused = assertFailsWith<BadRequestException> { agent.suggest(adding(orders.id, store), adding(orders.id, missing)) }
                assertEquals("items[1]: no entity resource/${missing.identifier} in Hypatia's copy of Toadie", refused.message)
            }

            assertEquals(waitedBefore, waiting())
        }
    }

    @Test
    fun `names are taken as they are while Toadie is not read or a reading is held back, and a reading gives them their entity`() =
        shop(reads = false) { shop ->
            with(shop) {
                val store = entity("store").titled("The store")
                val orders = asset("orders")
                val agent = key()

                agent.suggest(adding(orders.id, store))
                val unread = only()
                assertEquals(listOf(ToadieState.NOT_READ, null), listOf(unread.reference?.toadieState, unread.reference?.title))
                assertEquals(listOf(SuggestionCondition.OK, md5("")), listOf(unread.condition, rowOf(unread.id).baseHash))

                connections().saveForTest()
                ScheduledCopyDatabase.postponeClock()
                assertEquals(ToadieState.NOT_READ, only().reference?.toadieState, "switched on, and not read yet")
                toadieSays(store)
                val bound = only()
                assertEquals(listOf(ToadieState.CURRENT, "The store"), listOf(bound.reference?.toadieState, bound.reference?.title))
                assertEquals(SuggestionCondition.OK, bound.condition, "it meant none, so nothing it meant has changed")

                hold("REVISION_WENT_BACK")
                agent.suggest(adding(asset("customers").id, entity("ahead")))
                val held = list("&assetId=${asset("customers").id}").items.single()
                assertEquals(listOf(ToadieState.NOT_READ, SuggestionCondition.OK), listOf(held.reference?.toadieState, held.condition))
                assertEquals(md5(""), rowOf(held.id).baseHash)
                hold(null)
                val missing = list("&assetId=${asset("customers").id}").items.single()
                assertEquals(
                    listOf(ToadieState.UNKNOWN, SuggestionCondition.CHANGED_SINCE),
                    listOf(missing.reference?.toadieState, missing.condition),
                    "the copy can say now that there is none",
                )

                assertEquals(1, agent.suggest(adding(orders.id, store, note = "reworded")).suggested)
                val reworded = list("&assetId=${orders.id}").items.single()
                assertEquals(md5(store.id.toString()), rowOf(reworded.id).baseHash, "it means one by now")
                toadieSays(store.copy(identifier = "renamed-$tag"), entity("store"))
                assertEquals(SuggestionCondition.CHANGED_SINCE, list("&assetId=${orders.id}").items.single().condition)
            }
        }

    @Test
    fun `a column, an asset no longer in its database and names or a note that no reference has are a 400`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val totals = asset("order_totals")
            val said = admin.say(totals.id, store)
            keepOnlyOrders()
            val agent = key()
            suspend fun refusal(vararg facts: SuggestedFact) =
                assertFailsWith<BadRequestException> { agent.suggest(*facts) }.message.orEmpty()

            assertContains(refusal(adding(orders.id, store), adding(asset("orders.id").id, store)), "items[1]: A column")
            assertEquals("items[0]: ${totals.path} is no longer in its database", refusal(adding(totals.id, entity("other"))))
            assertEquals("${totals.path} is no longer in its database", refusal(SuggestedReferenceRemoval(said.id)))
            assertContains(refusal(adding(orders.id, store.copy(identifier = "two words"))), "items[0]: identifier")
            assertContains(refusal(adding(orders.id, store.copy(blueprint = ""))), "items[0]: blueprint")
            val hidden = refusal(adding(orders.id, store, note = "seen\u202Eunseen"))
            assertContains(hidden, "items[0]: note")
            assertFalse("seen" in hidden, hidden)
            assertEquals(emptyList(), list().items)
        }
    }

    @Test
    fun `a limited key is told of a hidden asset or reference as of none, and may not suggest where it only sees`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val seen = admin.shopDatabase().let { admin.assetAt(it.id, "${it.name}.public.orders") }
            val hidden = admin.shopDatabase().let { admin.assetAt(it.id, "${it.name}.public.orders") }
            val hiddenReference = admin.say(hidden.id, store)
            val seenReference = admin.say(seen.id, store)
            val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(database.id to true, seen.databaseId to false))
            val agent = key()

            val asset = assertFailsWith<OutOfSightException> { agent.suggest(adding(hidden.id, store), reach = reach) }
            assertEquals("Asset ${hidden.id} not found", asset.message)
            val reference = assertFailsWith<OutOfSightException> {
                agent.suggest(SuggestedReferenceRemoval(hiddenReference.id), reach = reach)
            }
            val none = assertFailsWith<NotFoundException> {
                agent.suggest(SuggestedReferenceRemoval(999_999_999u), reach = reach)
            }
            assertEquals(none.message, reference.message)
            assertFailsWith<OutOfReachException> { agent.suggest(adding(seen.id, store), reach = reach) }
            assertFailsWith<OutOfReachException> { agent.suggest(SuggestedReferenceRemoval(seenReference.id), reach = reach) }
            assertEquals(emptyList(), agent.own())

            assertEquals(1, agent.suggest(adding(orders.id, store), reach = reach).suggested)
        }
    }

    @Test
    fun `a limited key never waits for a database it does not see`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val hidden = admin.shopDatabase().let { admin.assetAt(it.id, "${it.name}.public.orders") }
            val said = admin.say(hidden.id, store, usedBy)
            val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(database.id to true))
            val agent = key()
            val held = holdLocks("SELECT id FROM databases WHERE id = ${hidden.databaseId} FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                for (fact in listOf(adding(hidden.id, store), SuggestedReferenceRemoval(said.id))) {
                    // Whoever waits is refused by the database after 5 seconds, with another exception.
                    assertFailsWith<OutOfSightException>("$fact") { agent.suggest(fact, reach = reach) }
                }
            } finally {
                held.release()
            }
        }
    }

    // --- The same again -------------------------------------------------------------------------------------------------------

    @Test
    fun `the same names wait once whatever their case, and another note replaces the row and keeps its base and date`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            val shouted = store.copy(identifier = store.identifier.uppercase())

            assertEquals(1, agent.suggest(adding(orders.id, store, note = "one"), adding(orders.id, shouted, note = "two")).suggested)
            val first = only()
            assertEquals(listOf("one", store.identifier), listOf(first.text, first.reference?.identifier), "the first of two in a call")
            assertEquals(1, agent.suggest(adding(orders.id, shouted, note = "one")).alreadyWaiting)
            assertEquals(1, agent.suggest(adding(orders.id, store, usedBy)).suggested, "another kind is another fact")
            assertEquals(first.id, list("&q=${store.identifier}").items.single { it.reference?.kind == same }.id)

            toadieSays(store.copy(identifier = "renamed-$tag"), entity("store"))
            assertEquals(1, agent.suggest(adding(orders.id, store, note = "one")).alreadyWaiting)
            assertEquals(1, agent.suggest(adding(orders.id, store, note = "three")).suggested)

            val second = list().items.single { it.text == "three" }
            assertTrue(second.id > first.id)
            assertEquals(rowOf(second.id).let { listOf(it.baseHash, it.createdAt) }, listOf(md5(store.id.toString()), first.createdAt))
            assertEquals(SuggestionCondition.CHANGED_SINCE, second.condition, "a reworded repeat is no fresh look at what the names mean")
        }
    }

    // --- Conditions -----------------------------------------------------------------------------------------------------------

    @Test
    fun `names that meant an entity and mean another or none are changed since`() = shop { shop ->
        with(shop) {
            val store = entity("store").titled("The store")
            toadieSays(store)
            val agent = key()
            agent.suggest(adding(asset("orders").id, store))
            suspend fun now() = only().let { Triple(it.condition, it.reference?.toadieState, it.reference?.title) }

            toadieSays(store.titled("Another title"))
            assertEquals(Triple(SuggestionCondition.OK, ToadieState.CURRENT, "Another title"), now())

            toadieSays(store.copy(identifier = "renamed-$tag"))
            assertEquals(Triple(SuggestionCondition.CHANGED_SINCE, ToadieState.UNKNOWN, null), now(), "renamed")

            toadieSays(store.copy(identifier = "renamed-$tag"), entity("store").titled("The heir"))
            assertEquals(Triple(SuggestionCondition.CHANGED_SINCE, ToadieState.CURRENT, "The heir"), now(), "the name is another's")

            toadieSays(store)
            assertEquals(Triple(SuggestionCondition.OK, ToadieState.CURRENT, "The store"), now(), "it is as it was")

            hold("REVISION_WENT_BACK")
            assertEquals(Triple(SuggestionCondition.CHANGED_SINCE, ToadieState.NOT_READ, null), now(), "held back")
            hold(null)
            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(Triple(SuggestionCondition.CHANGED_SINCE, ToadieState.NOT_READ, null), now(), "Toadie is not read")
            assertEquals(SuggestionCondition.CHANGED_SINCE, agent.own().single().condition, "the key reads it too")
            assertEquals(1, list("&condition=CHANGED_SINCE").items.size)
            connections().saveForTest()
            ScheduledCopyDatabase.postponeClock()
            assertEquals(SuggestionCondition.OK, now().first)

            ScheduledCopyDatabase.sql("UPDATE suggestions SET base_hash = NULL WHERE id = ${only().id}")
            assertEquals(SuggestionCondition.CHANGED_SINCE, now().first, "without a base it fails closed")
        }
    }

    @Test
    fun `an entity that is gone reads as unknown and never as gone, also while somebody else refers to it`() = shop { shop ->
        with(shop) {
            val store = entity("store").titled("The store")
            val stays = entity("stays")
            toadieSays(store, stays)
            admin.say(asset("customers").id, store)
            key().suggest(adding(asset("orders").id, store))

            toadieSays(stays)

            assertEquals(ToadieState.GONE, references(asset("customers").id).single().toadieState, "the copy still has it")
            val row = only()
            assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
            assertEquals(SuggestedReference(same, "resource", store.identifier, null, null, ToadieState.UNKNOWN, null), row.reference)
        }
    }

    @Test
    fun `a reference the asset has is already so, by its entity and whatever its note, and approving it writes nothing`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            agent.suggest(adding(orders.id, store, note = "the agent's"))

            admin.say(orders.id, store, usedBy)
            assertEquals(SuggestionCondition.OK, only().condition, "the other kind says something else")
            admin.say(orders.id, store)
            assertEquals(SuggestionCondition.ALREADY_SO, only().condition)

            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(SuggestionCondition.ALREADY_SO, only().condition, "by the names the reference goes by")
            connections().saveForTest()
            ScheduledCopyDatabase.postponeClock()

            val before = listOf(admin.revision(orders.id), admin.eventCount(orders.id), references(orders.id).size)
            val decision = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(only().id)))
            assertEquals(HttpStatusCode.OK, decision.status, decision.bodyAsText())
            assertEquals(listOf(1, 0), decision.body<SuggestionDecisionResponse>().let { listOf(it.decided, it.changed) })
            assertEquals(before, listOf(admin.revision(orders.id), admin.eventCount(orders.id), references(orders.id).size))
        }
    }

    @Test
    fun `a reference that somebody added and took off again is changed since, and one like it is not`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            // Taken off before anybody suggested it: the agent knew.
            admin.unsay(admin.say(orders.id, store).id)
            ScheduledCopyDatabase.sql("UPDATE asset_events SET created_at = created_at - 1000 WHERE asset_id = ${orders.id}")
            key().suggest(adding(orders.id, store))
            assertEquals(SuggestionCondition.OK, only().condition)

            admin.unsay(admin.say(orders.id, store, usedBy).id)
            admin.unsay(admin.say(orders.id, other).id)
            admin.unsay(admin.say(asset("customers").id, store).id)
            assertEquals(SuggestionCondition.OK, only().condition, "another kind, another entity, another asset")

            val again = admin.say(orders.id, store.copy(identifier = store.identifier.uppercase()))
            assertEquals(SuggestionCondition.ALREADY_SO, only().condition)
            admin.unsay(again.id)

            assertEquals(SuggestionCondition.CHANGED_SINCE, only().condition, "whatever the case it was typed in")
            val bulk = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(only().id)))
            assertEquals(0, bulk.body<SuggestionDecisionResponse>().decided, "not put back in bulk")
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `what the asset says already is not stored, also ahead of the copy, and takes the key's row back`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val never = entity("never")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            admin.say(orders.id, never)
            assertEquals(1, agent.suggest(adding(orders.id, never)).unchanged, "said by a person ahead of the copy")

            agent.suggest(adding(orders.id, store))
            admin.say(orders.id, store)
            val outcome = agent.suggest(adding(orders.id, store, note = "again"))

            assertEquals(listOf(0, 1, 0), listOf(outcome.suggested, outcome.withdrawn, outcome.pending))
            assertEquals(emptyList(), list().items)

            // A reference that lost its entity says another thing than its names do now, and those mean nothing.
            toadieSays(entity("other"))
            val refusal = assertFailsWith<BadRequestException> { agent.suggest(adding(orders.id, store)) }
            assertTrue(refusal.message.orEmpty().startsWith("items[0]: no entity "), refusal.message)
        }
    }

    @Test
    fun `a removal is already so once the reference is gone, and cannot be suggested or reopened then`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val said = admin.say(asset("orders").id, store)
            val agent = key()
            agent.suggest(SuggestedReferenceRemoval(said.id))
            val id = only().id
            reject(id)
            val decidedAt = assertNotNull(list("&status=REJECTED").items.single().decidedAt)
            assertEquals(HttpStatusCode.NoContent, admin.reopen(id, decidedAt).status, "while it is there")
            assertEquals(SuggestionCondition.OK, only().condition)

            admin.unsay(said.id)

            val row = only()
            assertEquals(SuggestionCondition.ALREADY_SO, row.condition)
            assertEquals(listOf(said.id, store.identifier), listOf(row.reference?.referenceId, row.reference?.identifier))
            reject(id)
            val again = assertNotNull(list("&status=REJECTED").items.single().decidedAt)
            admin.reopen(id, again).assertConflict("end-gone")
            assertFailsWith<NotFoundException> { agent.suggest(SuggestedReferenceRemoval(said.id)) }
        }
    }

    @Test
    fun `a rejected addition is reopened as the row it was, also when its entity is gone`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            key().suggest(adding(asset("orders").id, store, note = "words"))
            val first = only()
            reject(first.id)
            toadieSays(entity("other"))

            val reopened = admin.reopen(first.id, assertNotNull(list("&status=REJECTED").items.single().decidedAt))

            assertEquals(HttpStatusCode.NoContent, reopened.status, reopened.bodyAsText())
            val row = only()
            assertEquals(listOf(first.id, first.createdAt, "words"), listOf(row.id, row.createdAt, row.text))
            assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
        }
    }

    @Test
    fun `two keys with other notes are rivals, which the keys are not told, and with the same note they are not`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "one"))
            two.suggest(adding(orders.id, store.copy(identifier = store.identifier.uppercase()), note = "one"))
            assertEquals(listOf<SuggestionCondition?>(SuggestionCondition.OK, SuggestionCondition.OK), list().items.map { it.condition })

            two.suggest(adding(orders.id, store, note = "two"))

            assertEquals(SuggestionCondition.RIVAL, of(one).condition)
            assertEquals(SuggestionCondition.RIVAL, of(two).condition)
            assertEquals(SuggestionCondition.OK, one.own().single().condition)
        }
    }

    @Test
    fun `a removal is disputed while a suggestion to add the same reference waits`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            val adds = key()
            val removes = key()
            adds.suggest(adding(orders.id, store))
            val said = admin.say(orders.id, store)
            admin.say(orders.id, other)
            removes.suggest(SuggestedReferenceRemoval(said.id))

            assertEquals(SuggestionCondition.RIVAL, of(removes).condition)
            assertEquals(SuggestionCondition.ALREADY_SO, of(adds).condition)
            assertEquals(SuggestionCondition.OK, removes.own().single().condition)

            service.withdraw(adds.clientId, listOf(of(adds).id), Reach.EVERYTHING)
            val third = key()
            third.suggest(adding(orders.id, store, usedBy), adding(asset("customers").id, store))
            assertEquals(SuggestionCondition.OK, of(removes).condition, "of another kind, or on another asset, it is another reference")
        }
    }

    @Test
    fun `what a person rejected stays refused for every key and any note, and names the reference`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "one"))
            two.suggest(adding(orders.id, store, note = "two"))
            reject(of(one).id, "It is another store")

            val waiting = of(two)
            assertEquals(SuggestionCondition.REJECTED_BEFORE, waiting.condition)
            assertEquals("It is another store", waiting.earlierRejection?.reason)
            val refusal = key().suggest(adding(orders.id, store, note = "three")).refused.single()
            assertEquals("It is another store", refusal.reason)
            val fact = with(refusal) { factName(kind, action, subject, { null }, { null }, reference) }
            assertEquals("reference:SAME:resource/${store.identifier}", fact)
            assertEquals(1, one.suggest(adding(orders.id, store, usedBy)).suggested, "of the other kind nobody said no")

            val said = admin.say(orders.id, store)
            one.suggest(SuggestedReferenceRemoval(said.id))
            reject(list("&clientId=${one.clientId}").items.single { it.action == SuggestionAction.REMOVE }.id)
            val removal = two.suggest(SuggestedReferenceRemoval(said.id)).refused.single()
            assertEquals(SuggestionAction.REMOVE, removal.action)
        }
    }

    @Test
    fun `an asset gone from its database and a database that leaves the catalog`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            key().suggest(adding(asset("order_totals").id, store))
            val id = only().id
            keepOnlyOrders()
            assertEquals(SuggestionCondition.ASSET_REMOVED, only().condition)

            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${database.id}").status)

            val status = suspendTransaction(ScheduledCopyDatabase.database) {
                SqlText("SELECT status FROM suggestions WHERE id = ").bind(id).rows { it.text("status") }.single()
            }
            assertEquals("OBSOLETE", status)
        }
    }

    // --- Who finds and reads it -----------------------------------------------------------------------------------------------

    @Test
    fun `a key reads its own suggestions by the names it gave and never another key's`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            val said = admin.say(orders.id, other)
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, usedBy, "its note"), SuggestedReferenceRemoval(said.id))

            val own = one.own().associate { it.fact to listOf(it.action, it.text) }
            val expected = mapOf(
                "reference:USED_BY:resource/${store.identifier}" to listOf(SuggestionAction.ADD, "its note"),
                "unreference:${said.id}" to listOf(SuggestionAction.REMOVE, null),
            )
            assertEquals(expected, own)

            assertEquals(emptyList(), two.own())
            val about = service.aboutAsset(two.clientId, orders.id, 10, Reach.EVERYTHING)
            assertEquals(emptyList(), about.own)
            assertEquals(2, about.ofOthers)
            val listed = two.call("list_suggestions")
            assertFalse(listed.isError, listed.message)
            assertEquals(emptyList(), listed.items)
            assertFalse(store.identifier in two.answer("get_asset", mcpArgs("path" to orders.path)))
            assertTrue(service.withdraw(two.clientId, waiting(), Reach.EVERYTHING).deleted.isEmpty())
            assertEquals(2, service.withdraw(one.clientId, waiting(), Reach.EVERYTHING).withdrawn)
            assertNull(list().items.firstOrNull())
        }
    }

    @Test
    fun `the search finds a reference by its blueprint or its identifier, and the badge counts it`() = shop { shop ->
        with(shop) {
            val store = entity("store", blueprint = "bp$tag")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store), SuggestedDescription(orders.id, "words"))

            for (text in listOf("BP$tag", "Store-$tag")) {
                assertEquals(listOf(SuggestionKind.REFERENCE), list("&q=$text").items.map { it.kind }, text)
            }
            assertEquals(emptyList(), list("&q=nothing-$tag").items)
            assertEquals(2, list("&q=orders").items.size)
            val counted = admin.get("/api/v1/suggestions/counts?assetId=${orders.id}").body<SuggestionCounts>()
            assertEquals(2, counted.items.single().pending)
        }
    }
}
