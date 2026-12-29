package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.MAX_TOADIE_REFERENCES_PER_ASSET
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.toadie.ToadieEntity
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The tools with which an agent adds and removes references to Toadie: what a `write` key only suggests and a `trusted` key does at
 * once, and what is refused to both alike. Over the database that has a copy of Toadie to ask ([ToadieOwnerFixture]). What a key that
 * does not see or change a database is told is in `McpReachTest`; the rules of a suggestion are in `SuggestionReferenceTest`.
 */
class McpToadieWriteTest {
    private val fixture = ToadieOwnerFixture()
    private val writing = listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** [shop], and a key of each scope made when it is asked for. */
    private class Agents(val shop: ReferenceShop, private val fixture: ToadieOwnerFixture, private val builder: ApplicationTestBuilder) {
        suspend fun of(scope: IntegrationScope) = with(fixture) { builder.agent(shop.adminId, KeyAccess.toEverything(scope)) }

        suspend fun of(access: KeyAccess) = with(fixture) { builder.agent(shop.adminId, access) }
    }

    private fun agents(block: suspend ToadieOwnerFixture.(Agents) -> Unit) = testApplication {
        with(fixture) {
            readingToadie("integration.enabled" to "true")
            val (admin, adminId) = administratorAndId()
            block(Agents(ReferenceShop(fixture, this@testApplication, admin, adminId, admin.shopDatabase()), fixture, this@testApplication))
        }
    }

    private fun item(
        asset: AssetResponse,
        entity: ToadieEntity,
        kind: ToadieReferenceKind = ToadieReferenceKind.SAME,
        note: String? = null,
    ) = mapOf("path" to asset.path, "kind" to kind.name, "blueprint" to entity.blueprint, "identifier" to entity.identifier, "note" to note)

    private suspend fun McpAgent.add(vararg items: Map<String, Any?>) = call("add_toadie_references", mcpArgs("items" to items.toList()))

    private suspend fun McpAgent.remove(id: UInt) = call("remove_toadie_reference", mcpArgs("referenceId" to id.toLong()))

    /** Every reference there is, notes included: what no suggestion and no refusal may change. */
    private fun stored(): List<String> = rows("SELECT x::text FROM asset_toadie_references x ORDER BY id")

    private fun ReferenceShop.waiting(): Int = rows(
        "SELECT s.id::text FROM suggestions s JOIN assets a ON a.id = s.asset_id " +
            "WHERE s.status = 'PENDING' AND a.database_id = ${database.id}",
    ).size

    private fun rows(sql: String): List<String> = ScheduledCopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun McpOutcome.added(): List<JsonObject> = data["added"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    // --- What each scope does ---------------------------------------------------------------------------------------------------

    @Test
    fun `a write key only suggests, to add and to remove, until a person approves`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val said = admin.say(orders.id, leaves)
            val before = stored()
            val agent = agents.of(IntegrationScope.WRITE)

            withAuditCapture { capture ->
                val added = agent.add(item(orders, store, note = "How I know"))
                assertFalse(added.isError, "${added.data}")
                assertEquals("suggested", added.text("mode"))
                assertEquals(1, added.int("suggested"))
                val removed = agent.remove(said.id)
                assertEquals("suggested", removed.text("mode"), "${removed.data}")
                assertEquals(1, removed.int("suggested"))
                assertEquals(0, capture.events.count { it.message.startsWith("toadie_reference.") }, "nothing was changed")
            }
            assertEquals(before, stored(), "a suggestion is not a reference")
            assertEquals(2, waiting())
            val facts = agent.call("list_suggestions").items.map { it.text("fact") }.toSet()
            assertEquals(setOf("reference:SAME:resource/${store.identifier}", "unreference:${said.id}"), facts)

            // The same again is no second one.
            assertEquals(0, agent.add(item(orders, store, note = "How I know")).int("suggested"))
            assertEquals(2, waiting())

            assertEquals(2, approveAll().decided)
            assertEquals(listOf(store.identifier), references(orders.id).map { it.identifier })
        }
    }

    @Test
    fun `another note for a reference that is there is suggested once its removal is approved, as the tool says`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val said = admin.say(orders.id, store)
            val agent = agents.of(IntegrationScope.WRITE)

            assertEquals(1, agent.remove(said.id).int("suggested"))
            val early = agent.add(item(orders, store, note = "A better note"))
            assertEquals(0 to 1, early.int("suggested") to early.int("unchanged"), "it is there until a person approves: ${early.data}")
            assertEquals(1, waiting())

            assertEquals(1, approveAll().decided)
            assertEquals(1, agent.add(item(orders, store, note = "A better note")).int("suggested"))
            assertEquals(1, approveAll().decided)
            assertEquals(listOf<String?>("A better note"), references(orders.id).map { it.note })
        }
    }

    @Test
    fun `a trusted key adds and removes at once, and what is there already is unchanged`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val customers = asset("customers")
            admin.say(customers.id, store)
            val agent = agents.of(IntegrationScope.TRUSTED)

            val answer = agent.add(
                item(orders, store, note = "The first"),
                item(orders, store, note = "The second"),
                item(customers, store, note = "Another note"),
                item(customers, leaves, ToadieReferenceKind.USED_BY),
            )
            assertFalse(answer.isError, "${answer.data}")
            assertEquals("applied", answer.text("mode"))
            assertEquals(2, answer.int("unchanged"), "one that a person said and one said twice in the call")
            val (first, second) = answer.added()
            assertEquals(setOf("path", "id", "kind", "blueprint", "identifier", "state"), first.keys)
            assertEquals(
                listOf(orders.path, "SAME", "resource", store.identifier, "CURRENT"),
                listOf("path", "kind", "blueprint", "identifier", "state").map { first.text(it) },
            )
            assertEquals(listOf(customers.path, "USED_BY", leaves.identifier), listOf("path", "kind", "identifier").map { second.text(it) })
            assertEquals(0, waiting(), "nothing waits for a person")

            val said = references(orders.id).single()
            assertEquals(first.text("id"), "${said.id}")
            assertEquals("The first", said.note)
            assertTrue(said.byAgent)
            val event = admin.assetEvents(orders.id).single { it.type == AssetEventType.REFERENCE_ADDED }
            assertFalse(event.params.values.any { "The first" in it }, "${event.params}")

            val removed = agent.remove(said.id)
            assertEquals(setOf("mode", "removed"), removed.data.keys)
            assertEquals("applied", removed.text("mode"))
            assertEquals("true", removed.text("removed"))
            assertEquals(emptyList(), references(orders.id))
            assertEquals(1, admin.assetEvents(orders.id).count { it.type == AssetEventType.REFERENCE_REMOVED })
            agent.remove(said.id).assertFailed("NOT_FOUND", "Reference not found")
        }
    }

    @Test
    fun `what a trusted key says or takes away decides the owner Toadie gives, of the asset and below, and no hand-set one`() =
        agents { agents ->
            with(agents.shop) {
                val crew = team("crew")
                val store = entity("store", crew)
                toadieSays(crew, store)
                val tied = admin.tiedOwner(crew)
                val orders = asset("orders")
                val agent = agents.of(IntegrationScope.TRUSTED)
                suspend fun told(path: String, field: String): String? {
                    val answer = agent.call("get_asset", mcpArgs("path" to "${database.name}.public.$path"))
                    assertFalse(answer.isError, answer.message)
                    return answer.data[field]?.jsonPrimitive?.content
                }
                suspend fun owners() = listOf(
                    told("orders", "toadieOwner"), told("orders.total", "inheritedOwner"), told("customers", "toadieOwner"),
                )
                assertEquals(listOf<String?>(null, null, null), owners())

                val id = agent.add(item(orders, store)).added().single().text("id").toUInt()
                assertEquals(listOf(tied.key, tied.key, null), owners())

                val byHand = admin.tiedOwner(team("hands").also { toadieSays(crew, store, it) })
                agent.call("annotate_assets", mcpArgs("items" to listOf(mapOf("path" to orders.path, "owner" to byHand.key))))
                    .also { assertFalse(it.isError, it.message) }
                assertEquals(byHand.key to byHand.key, told("orders", "owner") to told("orders.total", "inheritedOwner"))
                assertFalse(agent.remove(id).isError)
                assertEquals(listOf(null, byHand.key, null), owners())
            }
        }

    @Test
    fun `a read key does neither`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val said = admin.say(orders.id, store)
            val before = stored()
            val agent = agents.of(IntegrationScope.READ)

            agent.add(item(asset("customers"), store)).assertFailed("FORBIDDEN")
            agent.remove(said.id).assertFailed("FORBIDDEN")

            assertEquals(before, stored())
            assertEquals(0, waiting())
        }
    }

    @Test
    fun `the audit trail names the key and the reference, and no log has the note or the key`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val secret = "secret-${UUID.randomUUID()}"
            val agent = agents.of(IntegrationScope.TRUSTED)
            val suggesting = agents.of(IntegrationScope.WRITE)
            val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                withAuditCapture { capture ->
                    suspend fun audited(event: String, id: UInt) = assertNotNull(
                        capture.awaitEvent { it.message == event && it.hasKeyValue("referenceId", id.toLong()) }, event,
                    ).also {
                        assertTrue(it.hasKeyValue("clientId", agent.clientId.toLong()), "$event does not name the key")
                        assertTrue(it.hasKeyValue("assetId", orders.id.toLong()), "$event does not name the asset")
                    }

                    val id = agent.add(item(orders, store, note = secret)).added().single().text("id").toUInt()
                    audited("toadie_reference.created", id)
                    assertFalse(agent.add(item(orders, store, note = secret)).isError)
                    assertFalse(agent.remove(id).isError)
                    audited("toadie_reference.deleted", id)
                    assertEquals(2, capture.events.count { it.message.startsWith("toadie_reference.") }, "unchanged is no event")
                    assertFalse(suggesting.add(item(orders, store, note = secret)).isError)
                    agent.add(item(asset("orders.total"), store, note = secret)).assertFailed("BAD_REQUEST")
                }
                val rendered = everything.text() + everything.events.joinToString("\n") { event ->
                    event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                }
                for (hidden in listOf(secret, agent.key, suggesting.key)) assertFalse(hidden in rendered)
            } finally {
                everything.detach()
            }
        }
    }

    // --- Teams and people -------------------------------------------------------------------------------------------------------

    @Test
    fun `a team or a person is refused in the same words whether Toadie has it, it is said already or neither`() = agents { agents ->
        with(agents.shop) {
            val crew = team("crew")
            // The copy never has a person, but somebody may have said one.
            val person = entity("someone", blueprint = "_user")
            val store = entity("store")
            toadieSays(crew, store)
            val orders = asset("orders")
            admin.say(orders.id, crew)
            admin.say(orders.id, person, ToadieReferenceKind.USED_BY)
            val before = stored()
            for (scope in writing) {
                val agent = agents.of(scope)
                val messages = listOf(
                    item(orders, crew),
                    item(asset("customers"), crew),
                    item(orders, person, ToadieReferenceKind.USED_BY),
                    item(orders, team("nobody")),
                    item(orders, entity("nobody", blueprint = "_user")),
                    item(orders, crew.copy(blueprint = "_TEAM")),
                    item(orders, crew.copy(blueprint = "_Team")),
                    item(orders, person.copy(blueprint = "_User"), ToadieReferenceKind.USED_BY),
                    item(orders, person.copy(blueprint = "_USER"), ToadieReferenceKind.USED_BY),
                    item(orders, crew.copy(blueprint = "_team", identifier = "")),
                    // A column and one that would be too many come after it too.
                    item(asset("orders.total"), crew),
                ).map { unfit ->
                    val refused = agent.add(item(asset("customers"), store), unfit)
                    refused.assertFailed("BAD_REQUEST", "items[1]: ", "_team", "_user")
                    refused.message
                }
                assertEquals(1, messages.toSet().size, "$scope: $messages")
                assertFalse(tag in messages.first(), messages.first())
            }
            assertEquals(before, stored())
            assertEquals(0, waiting())
        }
    }

    @Test
    fun `a reference that means a team or a person is not there to remove, also where the key may only look`() = agents { agents ->
        with(agents.shop) {
            val crew = team("crew")
            // The copy never has a person, but somebody may have said one.
            val person = entity("someone", blueprint = "_user")
            // Said under another name than the entity has now: what counts is what it means.
            val renamed = entity("renamed")
            toadieSays(crew, renamed)
            val orders = asset("orders")
            val hidden = listOf(
                admin.say(orders.id, crew).id,
                admin.say(orders.id, person, ToadieReferenceKind.USED_BY).id,
                admin.say(orders.id, renamed).id,
            )
            toadieSays(crew, renamed.copy(blueprint = "_team"))
            val before = stored()
            for (scope in writing) {
                val looking = KeyAccess(scope, seesAll = true, emptyList(), changesAll = false, listOf(admin.shopDatabase().id))
                for (agent in listOf(agents.of(scope), agents.of(looking))) {
                    suspend fun answer(id: UInt) = agent.answer("remove_toadie_reference", mcpArgs("referenceId" to id.toLong()))
                    withAuditCapture { capture ->
                        fun denied() = capture.events.filter {
                            it.message == "integration.limit_denied" && it.hasKeyValue("clientId", agent.clientId.toLong())
                        }
                        val nowhere = answer(2_000_000_000u)
                        assertContains(nowhere, "NOT_FOUND")
                        assertEquals(0, denied().size, "there is none")
                        for (id in hidden) assertEquals(nowhere, answer(id), "$scope")
                        // Only the audit trail tells the two apart.
                        assertEquals(hidden.size, denied().size)
                        assertTrue(denied().all { it.hasKeyValue("limit", "teams") && it.hasKeyValue("databaseId", database.id.toLong()) })
                    }
                }
            }
            assertEquals(before, stored())
            assertEquals(0, waiting())
        }
    }

    // --- What else is refused ---------------------------------------------------------------------------------------------------

    @Test
    fun `a refusal names the item and what to do, and nothing of the call is taken`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val customers = asset("customers")
            keepOnlyOrders()
            for (scope in writing) {
                val agent = agents.of(scope)
                agent.add(item(orders, store), item(asset("orders.id"), store))
                    .assertFailed("BAD_REQUEST", "items[1]: a column takes no reference to Toadie; say it of its table")
                agent.add(item(orders, store), item(customers, store))
                    .assertFailed("NOT_FOUND", "No asset at ${customers.path}")
                agent.add(item(orders, store), item(orders, entity("missing")))
                    .assertFailed("BAD_REQUEST", "items[1]: no entity resource/missing-$tag in Hypatia's copy of Toadie, read 2")
                agent.add(item(orders, store), item(orders, store, note = "x".repeat(5_000))).assertFailed("BAD_REQUEST", "items[1]: note")
                agent.call("remove_toadie_reference").assertFailed("BAD_REQUEST", "referenceId is required")
                assertEquals(emptyList(), stored(), "$scope")
                assertEquals(0, waiting(), "$scope")
            }
        }
    }

    @Test
    fun `an asset that is full refuses the whole call of a trusted key`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            ScheduledCopyDatabase.sql(
                "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_at, created_by) " +
                    "SELECT ${orders.id}, 'SAME', 'resource', 'filler-' || n, 1, $adminId " +
                    "FROM generate_series(1, ${MAX_TOADIE_REFERENCES_PER_ASSET - 1}) n",
            )
            val before = stored()
            val agent = agents.of(IntegrationScope.TRUSTED)

            agent.add(item(asset("customers"), store), item(orders, store), item(orders, leaves))
                .assertFailed("CONFLICT", "items[2]: ${orders.path} already has 50 references to Toadie")
            assertEquals(before, stored(), "all or none")

            assertEquals(1, agent.add(item(orders, store)).added().size)
            assertEquals(1, agent.add(item(orders, store)).int("unchanged"), "a full asset has no need of room for what it has")
        }
    }

    @Test
    fun `what a person rejected is refused to the same key, whatever its note`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = agents.of(IntegrationScope.WRITE)
            agent.add(item(orders, store))
            reject(only().id, "Not that one")

            val again = agent.add(item(orders, store, note = "Another"))
            assertEquals(0, again.int("suggested"))
            val refused = again.data["refused"]!!.jsonArray.single().jsonObject
            assertEquals(orders.path, refused.text("path"))
            assertContains(refused.toString(), "Not that one")
        }
    }

    @Test
    fun `while the copy cannot be asked the names are taken as they were written`() = agents { agents ->
        with(agents.shop) {
            connections().saveForTest(apiKey = null, enabled = false)
            val orders = asset("orders")
            val agent = agents.of(IntegrationScope.TRUSTED)

            val added = agent.add(item(orders, entity("unheard"))).added().single()

            assertEquals("unheard-$tag", added.text("identifier"))
            assertEquals("NOT_READ", added.text("state"))
            agent.add(item(orders, team("crew"))).assertFailed("BAD_REQUEST", "_team")
        }
    }

    // --- Locks ------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a trusted key's call is BUSY while a reading is published, and a suggestion does not wait for one`() = agents { agents ->
        with(agents.shop) {
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = asset("orders")
            val said = admin.say(orders.id, leaves)
            val before = stored()
            val trusted = agents.of(IntegrationScope.TRUSTED)
            val suggesting = agents.of(IntegrationScope.WRITE)
            val publish = holdLocks("LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    val calls = listOf(async { trusted.add(item(orders, store)) }, async { trusted.remove(said.id) })
                    awaitBlockedBy(publish.pid)
                    assertEquals(1, suggesting.add(item(orders, store)).int("suggested"))
                    assertEquals(1, suggesting.remove(said.id).int("suggested"))
                    for (call in calls) call.await().assertFailed("BUSY", "Nothing was changed; try again shortly")
                }
                assertEquals(before, stored())
            } finally {
                publish.close()
            }
            assertFalse(trusted.remove(said.id).isError)
        }
    }

    @Test
    fun `what a reference means is judged again once a removal or its suggestion has its locks`() = agents { agents ->
        with(agents.shop) {
            connections().saveForTest(apiKey = null, enabled = false)
            val busyDatabase = "SELECT id FROM databases WHERE id = ${database.id} FOR UPDATE"
            val publish = "LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE"
            val orders = asset("orders")
            for ((scope, lock) in listOf(
                IntegrationScope.TRUSTED to busyDatabase,
                IntegrationScope.TRUSTED to publish,
                IntegrationScope.WRITE to busyDatabase,
            )) {
                val agent = agents.of(scope)
                val said = admin.say(orders.id, entity("store"))
                val holder = holdLocks(lock, url = ScheduledCopyDatabase.jdbcUrl)
                try {
                    coroutineScope {
                        val removal = async { agent.remove(said.id) }
                        awaitBlockedBy(holder.pid)
                        holder.connection.createStatement().use {
                            it.executeUpdate("UPDATE asset_toadie_references SET blueprint = '_team' WHERE id = ${said.id}")
                        }
                        holder.connection.commit()
                        removal.await().assertFailed("NOT_FOUND", "Reference not found")
                    }
                } finally {
                    holder.close()
                }
                assertTrue(references(orders.id).any { it.id == said.id }, "$scope: $lock")
                assertEquals(0, waiting(), "$scope: $lock")
                admin.unsay(said.id)
            }
        }
    }
}
