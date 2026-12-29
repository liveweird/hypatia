package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.ToadieEntityState
import ch.nokillswit.catalog.ToadieMatchPage
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieEntityMatch
import ch.nokillswit.toadie.ToadieEntitySearch
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSink
import ch.nokillswit.toadie.ToadieSource
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val SEARCH_PATH = "/api/v1/toadie/entities"

/** A Toadie held in memory, which says what a test tells it to, one revision later each time. */
internal class ChangingToadie : ToadieSource {
    private var revision = 0L
    private var entities = emptyList<ToadieEntity>()

    fun says(entities: List<ToadieEntity>) {
        this.entities = entities
        revision++
    }

    override suspend fun revision() = revision

    override suspend fun read(sink: ToadieSink): ToadieReading {
        entities.chunked(100).forEach { sink.accept(it) }
        return ToadieReading(revision, entities.size, 0, 0)
    }
}

/**
 * References to Toadie where the server reads it: they follow their entity by id, are found by the names it has now, say what
 * became of it, and the entities can be searched. The copy and the connection are one for a whole database, so these tests have
 * one of their own, empty it before each of them, and give every entity an id and a name of its own.
 */
class ToadieReferenceCopyTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY
    private val toadie = ChangingToadie()
    private lateinit var app: Application
    private val tag = freshName("t").replace("-", "")

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private suspend fun sql(statement: String) = suspendTransaction(ScheduledCopyDatabase.database) { SqlText(statement).execute() }

    /** An application over the database of its own, with Toadie not switched on. */
    private suspend fun ApplicationTestBuilder.started(vararg extra: Pair<String, String>) {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            *extra,
        )
        application {
            attributes.put(ToadieSourceKey, toadie)
            app = this
        }
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.readingToadie(vararg extra: Pair<String, String>) {
        started(*extra)
        switchToadie(on = true)
        ScheduledCopyDatabase.postponeClock()
    }

    private suspend fun switchToadie(on: Boolean) {
        app.attributes[ToadieConnectionServiceKey].saveForTest(enabled = on)
    }

    private suspend fun refresh(): ToadieAttempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)

    private suspend fun account(role: UserRole, email: String = uniqueEmail("toadie-copy")): UInt =
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = role, language = "en"),
        )

    private suspend fun ApplicationTestBuilder.signedIn(role: UserRole): HttpClient {
        val email = uniqueEmail("toadie-copy")
        account(role, email)
        return authedClient(email, "pw")
    }

    private suspend fun ApplicationTestBuilder.administrator() = signedIn(UserRole.ADMIN)

    private suspend fun ApplicationTestBuilder.person() = signedIn(UserRole.USER)

    private fun entity(id: Int, identifier: String, blueprint: String = "resource", title: String = "The $identifier") =
        ToadieEntity(id.toUInt(), blueprint, identifier, title, emptyList(), emptyList())

    private suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = refresh()
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    private suspend fun HttpClient.say(
        asset: UInt,
        identifier: String,
        blueprint: String = "resource",
        kind: ToadieReferenceKind = same,
    ): ToadieReferenceResponse {
        val response = postJson("/api/v1/assets/$asset/toadie-references", ToadieReferenceRequest(kind, blueprint, identifier))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.duplicate(asset: UInt, identifier: String, blueprint: String = "resource") {
        val response = postJson("/api/v1/assets/$asset/toadie-references", ToadieReferenceRequest(same, blueprint, identifier))
        assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.references(asset: UInt): List<ToadieReferenceResponse> =
        get("/api/v1/assets/$asset/toadie-references").body<ToadieReferenceList>().items

    private suspend fun HttpClient.reference(id: UInt): ToadieReferenceResponse = get("/api/v1/toadie-references/$id").body()

    private suspend fun HttpClient.lookup(identifier: String, blueprint: String = "resource"): ToadieMatchPage {
        val response = get("/api/v1/toadie-references") {
            parameter("blueprint", blueprint)
            parameter("identifier", identifier)
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.linkedTo(identifier: String, blueprint: String = "resource"): List<UInt> =
        lookup(identifier, blueprint).items.map { it.asset.id }

    private suspend fun HttpClient.tablesWhere(condition: String, database: String): Set<UInt> =
        queryPage("MATCH (:Database {name: '$database'})-[:HAS*]->(t:Table) WHERE $condition RETURN t").items.map { it.id }.toSet()

    private suspend fun idOf(reference: UInt): Long? = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT toadie_id FROM asset_toadie_references WHERE id = ").bind(reference).rows { listOf(it.longOrNull("toadie_id")) }
            .single().single()
    }

    private var ids = AtomicInteger(Random.nextInt(1_000_000, 2_000_000_000))

    private fun newId() = ids.incrementAndGet()

    @Test
    fun `a renamed entity keeps its reference, which shows and is found by the new names and no longer by the old`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val id = newId()
        toadieSays(entity(id, "old-$tag", title = "Orders store"))
        val created = admin.say(orders.id, "OLD-$tag")
        assertEquals(ToadieState.CURRENT, created.toadieState)
        assertEquals("old-$tag", created.identifier, "the entity's own spelling")
        assertEquals("Orders store", created.title)
        assertEquals(id.toLong(), idOf(created.id))

        toadieSays(entity(id, "new-$tag", title = "Sales store"))

        val now = admin.reference(created.id)
        assertEquals("new-$tag", now.identifier)
        assertEquals("Sales store", now.title)
        assertEquals(ToadieState.CURRENT, now.toadieState)
        assertNull(now.goneSince)
        assertEquals(now.copy(inherited = false), admin.references(orders.id).single())
        assertEquals(listOf(orders.id), admin.linkedTo("NEW-$tag"))
        assertEquals(emptyList(), admin.linkedTo("old-$tag"))
        assertEquals("Sales store", admin.lookup("NEW-$tag").entity.title)
        assertEquals("new-$tag", admin.lookup("NEW-$tag").entity.identifier)
        assertEquals(ToadieState.UNKNOWN, admin.lookup("old-$tag").entity.toadieState)
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource new-$tag' IN t.toadieSameAs", db.name))
        assertEquals(setOf(orders.id), admin.tablesWhere("t.toadieSameAs CONTAINS 'NEW-$tag'", db.name))
        assertEquals(emptySet(), admin.tablesWhere("'resource old-$tag' IN t.toadieSameAs", db.name))
        assertEquals(emptySet(), admin.tablesWhere("t.toadieSameAs CONTAINS 'old-$tag'", db.name))
        admin.duplicate(orders.id, "new-$tag")
        val history = admin.assetEvents(orders.id).first()
        assertEquals("OLD-$tag", history.params["identifier"], "history keeps the names as given")

        assertEquals(HttpStatusCode.NoContent, admin.deleteReference(created.id))
        assertEquals(AssetEventType.REFERENCE_REMOVED, admin.assetEvents(orders.id).first().type)
        assertEquals("OLD-$tag", admin.assetEvents(orders.id).first().params["identifier"])
    }

    private suspend fun HttpClient.deleteReference(id: UInt) = delete("/api/v1/toadie-references/$id").status

    @Test
    fun `entities that swap names take their assets along`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val (one, two) = newId() to newId()
        toadieSays(entity(one, "a-$tag"), entity(two, "b-$tag"))
        val ofOrders = admin.say(orders.id, "a-$tag")
        val ofCustomers = admin.say(customers.id, "b-$tag")

        toadieSays(entity(one, "b-$tag"), entity(two, "a-$tag"))

        assertEquals("b-$tag", admin.reference(ofOrders.id).identifier)
        assertEquals("a-$tag", admin.reference(ofCustomers.id).identifier)
        assertEquals(listOf(orders.id), admin.linkedTo("b-$tag"))
        assertEquals(listOf(customers.id), admin.linkedTo("a-$tag"))
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource b-$tag' IN t.toadieSameAs", db.name))
    }

    @Test
    fun `an asset may refer to a renamed entity and to the one that took its old name`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val (first, successor) = newId() to newId()
        toadieSays(entity(first, "orders-$tag"))
        val old = admin.say(orders.id, "orders-$tag")
        toadieSays(entity(first, "orders-v1-$tag"), entity(successor, "orders-$tag", title = "The new one"))

        val new = admin.say(orders.id, "orders-$tag")

        assertEquals(successor.toLong(), idOf(new.id))
        assertEquals(first.toLong(), idOf(old.id))
        assertEquals(listOf("orders-v1-$tag", "orders-$tag"), admin.references(orders.id).map { it.identifier })
        assertEquals(listOf(new.id), admin.lookup("orders-$tag").items.map { it.id })
        assertEquals(listOf(old.id), admin.lookup("orders-v1-$tag").items.map { it.id })
        admin.duplicate(orders.id, "orders-$tag")
        admin.duplicate(orders.id, "Orders-V1-$tag")
    }

    @Test
    fun `an entity that is gone says since when, and another that takes its name does not get its assets`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val (first, second) = newId() to newId()
        toadieSays(entity(first, "store-$tag", title = "The store"))
        val old = admin.say(orders.id, "store-$tag")
        val before = System.currentTimeMillis()

        toadieSays()

        val gone = admin.reference(old.id)
        assertEquals(ToadieState.GONE, gone.toadieState)
        assertEquals("store-$tag", gone.identifier)
        assertEquals("The store", gone.title, "the last title the copy knew")
        assertTrue(assertNotNull(gone.goneSince) >= before)
        assertEquals(listOf(orders.id), admin.linkedTo("Store-$tag"), "while nothing else has the name, the gone one is found by it")
        assertEquals(ToadieState.GONE, admin.lookup("store-$tag").entity.toadieState)
        assertEquals(gone.goneSince, admin.lookup("store-$tag").entity.goneSince)
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource store-$tag' IN t.toadieSameAs", db.name))

        toadieSays(entity(second, "store-$tag", title = "Another store"))

        assertEquals(ToadieState.GONE, admin.reference(old.id).toadieState, "the new entity is not taken for the old one")
        assertEquals(emptyList(), admin.linkedTo("store-$tag"))
        val state = admin.lookup("store-$tag").entity
        assertEquals(ToadieState.CURRENT, state.toadieState)
        assertEquals("Another store", state.title)
        assertEquals(emptySet(), admin.tablesWhere("'resource store-$tag' IN t.toadieSameAs", db.name))
        assertEquals(emptySet(), admin.tablesWhere("t.toadieSameAs STARTS WITH 'resource store-$tag'", db.name))
        assertEquals(setOf(orders.id), admin.tablesWhere("t.toadieSameAs IS NOT NULL", db.name), "it still has a reference")
        val added = admin.say(customers.id, "store-$tag")
        assertEquals(second.toLong(), idOf(added.id))
        assertEquals(listOf(customers.id), admin.linkedTo("store-$tag"))
        val again = admin.say(orders.id, "store-$tag")
        assertEquals(second.toLong(), idOf(again.id), "the gone one is in nobody's way")
    }

    @Test
    fun `an entity the copy does not have is not refused, reads as unknown and is taken up by a later reading`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        toadieSays(entity(newId(), "somebody-else-$tag"))

        val created = admin.say(orders.id, "later-$tag", "Resource")

        assertEquals(ToadieState.NOT_READ, created.toadieState, "entered after the last reading, which cannot say")
        assertNull(created.title)
        assertNull(idOf(created.id))
        toadieSays(entity(newId(), "somebody-else-still-$tag"))
        assertEquals(ToadieState.UNKNOWN, admin.reference(created.id).toadieState)
        assertEquals(listOf(orders.id), admin.linkedTo("LATER-$tag", "resource"), "by the typed names while there is no id")
        assertEquals(ToadieState.UNKNOWN, admin.lookup("later-$tag").entity.toadieState)
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource later-$tag' IN t.toadieSameAs", db.name))
        admin.duplicate(orders.id, "Later-$tag")

        val id = newId()
        toadieSays(entity(id, "later-$tag", title = "Arrived"))

        assertEquals(id.toLong(), idOf(created.id))
        assertEquals("Arrived", admin.reference(created.id).title)
        assertEquals("resource", admin.reference(created.id).blueprint)
    }

    @Test
    fun `before the first reading nothing is known, and the typed names count`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")

        val created = admin.say(orders.id, "Early-$tag")

        assertEquals(ToadieState.NOT_READ, created.toadieState)
        assertEquals("Early-$tag", created.identifier)
        assertNull(created.title)
        assertEquals(listOf(orders.id), admin.linkedTo("early-$tag"))
        assertEquals(ToadieState.NOT_READ, admin.lookup("early-$tag").entity.toadieState)
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource early-$tag' IN t.toadieSameAs", db.name))
        val search: ToadieEntitySearch = admin.get(SEARCH_PATH).body()
        assertEquals(ToadieEntitySearch(copyRead = false, items = emptyList(), truncated = false), search)
    }

    @Test
    fun `where Toadie is no longer read a found reference goes by the last names the copy has`() = testApplication {
        readingToadie()
        switchToadie(on = false)
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val id = newId()
        val created = admin.say(orders.id, "typed-$tag")
        sql("INSERT INTO toadie_entities (id, blueprint, identifier, title) VALUES ($id, 'resource', 'stored-$tag', 'Stored')")
        sql("UPDATE toadie_status SET last_success_at = ${System.currentTimeMillis()} WHERE id = 1")
        sql("UPDATE asset_toadie_references SET toadie_id = $id WHERE id = ${created.id}")

        val read = admin.reference(created.id)

        assertEquals(ToadieState.NOT_READ, read.toadieState)
        assertEquals("stored-$tag", read.identifier)
        assertNull(read.title)
        assertNull(read.goneSince)
        assertEquals(listOf(orders.id), admin.linkedTo("Stored-$tag"))
        assertEquals(emptyList(), admin.linkedTo("typed-$tag"), "the typed name may be another entity's by now")
        assertEquals(ToadieState.NOT_READ, admin.lookup("stored-$tag").entity.toadieState)
        assertNull(admin.lookup("stored-$tag").entity.title)
        assertEquals(setOf(orders.id), admin.tablesWhere("'resource stored-$tag' IN t.toadieSameAs", db.name))
        assertEquals(emptySet(), admin.tablesWhere("'resource typed-$tag' IN t.toadieSameAs", db.name))
        admin.duplicate(orders.id, "Stored-$tag")
        assertNull(idOf(admin.say(orders.id, "typed-$tag").id))

        // One that was never found goes by what was typed, and nothing is resolved here.
        val never = admin.say(customers.id, "stored-$tag")
        assertEquals(ToadieState.NOT_READ, never.toadieState)
        assertNull(idOf(never.id))
        assertFalse(admin.get(SEARCH_PATH).body<ToadieEntitySearch>().copyRead)
    }

    @Test
    fun `a reference entered while Toadie was not read does not take the entity that had its name before`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val (first, second) = newId() to newId()
        toadieSays(entity(first, "off-$tag"))
        switchToadie(on = false)
        val id = admin.say(orders.id, "off-$tag").id
        switchToadie(on = true)

        assertEquals(ToadieState.NOT_READ, admin.reference(id).toadieState, "not the entity the old copy has under the name")
        assertNull(admin.reference(id).title)
        toadieSays(entity(first, "off-old-$tag"), entity(second, "off-$tag"))
        assertEquals(second.toLong(), idOf(id))
    }

    @Test
    fun `while a reading is held back a new reference takes no entity of the copy`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val id = newId()
        toadieSays(entity(id, "held-$tag"))
        sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")

        val created = admin.say(orders.id, "held-$tag")

        assertNull(idOf(created.id))
        assertEquals(ToadieState.NOT_READ, created.toadieState)
        assertEquals(listOf(orders.id), admin.linkedTo("held-$tag"))
    }

    @Test
    fun `a reference added while a publish takes too long takes the entity as it was, and follows its rename`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val (first, second) = newId() to newId()
        toadieSays(entity(first, "slow-$tag", title = "Slow"))
        toadie.says(listOf(entity(first, "slow-old-$tag"), entity(second, "slow-$tag")))
        // Stops the publish after it has renamed, with the status row held.
        val relations = holdLocks("LOCK TABLE toadie_relations IN EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val publishing = async(Dispatchers.IO) { refresh() }
                val created = try {
                    awaitBlockedBy(relations.pid)
                    val started = TimeSource.Monotonic.markNow()
                    val created = admin.say(orders.id, "Slow-$tag")
                    assertTrue(started.elapsedNow() >= 4.seconds, "it waited for the publish: ${started.elapsedNow()}")
                    assertTrue(started.elapsedNow() < 20.seconds, "and no longer than it may: ${started.elapsedNow()}")
                    created
                } finally {
                    relations.release()
                }
                assertTrue(publishing.await() is ToadieAttempt.Published)
                assertEquals("Slow", created.title, "the copy as it could be seen")
                assertEquals(first.toLong(), idOf(created.id))
                assertEquals("slow-old-$tag", admin.reference(created.id).identifier)
            }
        } finally {
            relations.release()
        }
    }

    @Test
    fun `a statement timeout shorter than the wait for a publish still saves the reference`() = testApplication {
        readingToadie("postgres.statementTimeoutSeconds" to "2")
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val id = newId()
        toadieSays(entity(id, "short-$tag"))
        val publishing = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        val created = try {
            admin.say(orders.id, "short-$tag")
        } finally {
            publishing.release()
        }
        assertEquals(id.toLong(), idOf(created.id))
    }

    @Test
    fun `adding waits for a publish that writes references no longer than it may, and then changes nothing`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        toadieSays(entity(newId(), "locked-$tag"))
        val publishing = holdLocks(
            "SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE",
            "LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE",
            url = ScheduledCopyDatabase.jdbcUrl,
        )
        try {
            val started = TimeSource.Monotonic.markNow()
            val request = ToadieReferenceRequest(same, "resource", "locked-$tag")
            val response = admin.postJson("/api/v1/assets/${orders.id}/toadie-references", request)
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertContains(response.bodyAsText(), "urn:hypatia:database-busy")
            assertTrue(started.elapsedNow() < 20.seconds, "bounded: ${started.elapsedNow()}")
        } finally {
            publishing.release()
        }
        assertEquals(emptyList(), admin.references(orders.id))
    }

    @Test
    fun `a lookup is about the entity with the exact spelling before one that differs in case`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val upper = newId()
        val lower = newId()
        toadieSays(entity(upper, "Spelt-$tag"), entity(lower, "spelt-$tag"))
        admin.say(orders.id, "Spelt-$tag")
        admin.say(customers.id, "spelt-$tag")

        assertEquals(listOf(orders.id), admin.linkedTo("Spelt-$tag"))
        assertEquals(listOf(customers.id), admin.linkedTo("spelt-$tag"))
        assertEquals(listOf(orders.id), admin.linkedTo("SPELT-$tag"), "neither is exact: the lowest id")
    }

    @Test
    fun `a reference added while a publish runs waits for it and takes what it published`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val id = newId()
        toadieSays(entity(id, "before-$tag"))
        val publishing = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val adding = async(Dispatchers.IO) { admin.say(orders.id, "after-$tag") }
                try {
                    awaitBlockedBy(publishing.pid)
                    publishing.connection.createStatement().use {
                        it.execute("UPDATE toadie_entities SET identifier = 'after-$tag' WHERE id = $id")
                    }
                    publishing.connection.commit()
                } finally {
                    publishing.release()
                }
                val created = adding.await()
                assertEquals(ToadieState.CURRENT, created.toadieState)
                assertEquals(id.toLong(), idOf(created.id))
            }
        } finally {
            publishing.release()
        }
    }

    @Test
    fun `a found reference whose entity the copy does not have, and a set aside one, read as gone`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val (orders, customers, totals) = listOf("orders", "customers", "order_totals")
            .map { admin.assetAt(db.id, "${db.name}.public.$it") }
        val blank = newId()
        toadieSays(entity(blank, "blank-$tag", title = ""))
        assertNull(admin.say(orders.id, "blank-$tag").title, "a title that is empty is none")
        val nowhere = admin.say(customers.id, "nowhere-$tag")
        val aside = admin.say(totals.id, "typed-$tag")
        sql("UPDATE asset_toadie_references SET toadie_id = 4294967295 WHERE id = ${nowhere.id}")
        sql(
            "UPDATE asset_toadie_references SET toadie_last_id = ${newId()}, toadie_last_blueprint = 'service', " +
                "toadie_last_identifier = 'last-$tag', toadie_last_title = 'The last title' WHERE id = ${aside.id}",
        )

        val read = admin.reference(nowhere.id)
        assertEquals(ToadieState.GONE, read.toadieState)
        assertNull(read.goneSince)
        assertEquals("nowhere-$tag", read.identifier)
        assertNull(read.title)
        assertEquals(listOf(customers.id), admin.linkedTo("nowhere-$tag"))
        val set = admin.reference(aside.id)
        assertEquals(ToadieState.GONE, set.toadieState)
        assertNull(set.goneSince)
        assertEquals("The last title", set.title)
        assertEquals("service" to "last-$tag", set.blueprint to set.identifier)
        assertEquals(listOf(totals.id), admin.linkedTo("Last-$tag", "Service"))
        assertEquals(emptyList(), admin.linkedTo("typed-$tag"), "the typed names are not asked once a later one is known")
        assertEquals(setOf(totals.id), admin.tablesWhere("'service last-$tag' IN t.toadieSameAs", db.name))
        assertEquals(emptySet(), admin.tablesWhere("'resource typed-$tag' IN t.toadieSameAs", db.name))
        assertNull(idOf(admin.say(totals.id, "typed-$tag").id), "a set aside one is in nobody's way")

        // Something that is there has the name now: the set aside reference is not about it.
        sql("INSERT INTO toadie_entities (id, blueprint, identifier, title) VALUES (${newId()}, 'service', 'last-$tag', 'x')")
        assertEquals(emptyList(), admin.linkedTo("last-$tag", "service"))
        assertEquals(emptySet(), admin.tablesWhere("'service last-$tag' IN t.toadieSameAs", db.name))
    }

    @Test
    fun `a key reads a title in get_asset only, and cannot search the entities`() = testApplication {
        readingToadie("integration.enabled" to "true")
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        toadieSays(entity(newId(), "key-$tag", title = "SecretTitle$tag"))
        admin.say(orders.id, "key-$tag", kind = usedBy)

        keyOfItsOwn { agent ->
            val asked = "MATCH (t:Table) WHERE 'resource KEY-$tag' IN t.toadieUsedBy RETURN t"
            val found = agent.call("run_query", mcpArgs("query" to asked))
            assertEquals(listOf(orders.path), found.items.map { it["path"]!!.jsonPrimitive.content }, found.message)
            assertFalse("SecretTitle" in found.data.toString())
            val shown = agent.call("get_asset", mcpArgs("path" to orders.path))
            val said = shown.data["toadieReferences"]!!.jsonArray.single().jsonObject
            assertEquals("SecretTitle$tag", said["title"]!!.jsonPrimitive.content)
            assertEquals("key-$tag", said["identifier"]!!.jsonPrimitive.content)
            val listed = agent.call("search_assets", mcpArgs("within" to orders.path.substringBeforeLast('.')))
            assertTrue(listed.items.any { it["path"]!!.jsonPrimitive.content == orders.path }, listed.message)
            for (hidden in listOf("SecretTitle", "key-$tag")) assertFalse(hidden in listed.data.toString(), "search_assets: $hidden")
            val search = jsonClient().get(SEARCH_PATH) { headers.append("Authorization", "Bearer ${agent.key}") }
            assertEquals(HttpStatusCode.Unauthorized, search.status, "a key opens no REST route")
        }
    }

    /** A `read` key of this database; `withMcpAgent` makes its keys in the one the tests share. */
    private suspend fun ApplicationTestBuilder.keyOfItsOwn(block: suspend (McpAgent) -> Unit) {
        val name = freshName("agent")
        val created = IntegrationClientService(ScheduledCopyDatabase.database).create(name, account(UserRole.USER), IntegrationScope.READ)
        block(McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId))
    }

    @Test
    fun `the search finds the entities still there by title, identifier and blueprint, the closest first`() = testApplication {
        readingToadie()
        val user = person()
        val gone = entity(newId(), "gone-$tag", title = "Zażółć $tag")
        val rest = listOf(
            entity(newId(), "d-$tag", "service", "The Zazolc $tag of all"),
            entity(newId(), "c-$tag", "service", "Zazolc $tag and more"),
            entity(newId(), "b-$tag", "service", "zażółć $tag"),
            entity(newId(), "a-$tag", "zazolc-$tag", "Unrelated"),
            entity(newId(), "percent-$tag", "team", "100% of_it $tag"),
        )
        toadieSays(gone, *rest.toTypedArray())
        toadieSays(*rest.toTypedArray())

        suspend fun search(q: String?, blueprint: String? = null): ToadieEntitySearch {
            val response = user.get(SEARCH_PATH) {
                q?.let { parameter("q", it) }
                blueprint?.let { parameter("blueprint", it) }
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        val found = search("ZAZOLC $tag")
        assertTrue(found.copyRead)
        assertFalse(found.truncated)
        assertEquals(listOf("b-$tag", "c-$tag", "d-$tag"), found.items.map { it.identifier }, "the text, then its start, then inside")
        assertEquals(ToadieEntityMatch("service", "b-$tag", "zażółć $tag"), found.items.first())
        assertEquals(listOf("a-$tag"), search("zazolc-$tag").items.map { it.identifier }, "by the blueprint alone")
        assertEquals(listOf("percent-$tag"), search("0% of_it $tag").items.map { it.identifier })
        assertEquals(emptyList(), search("0%of $tag").items, "a percent is no wildcard")
        assertEquals(emptyList(), search("of%it $tag").items, "nor is one in the middle")
        assertEquals(emptyList(), search("Z_Z_LC $tag").items, "nor an underscore")
        assertEquals(listOf("b-$tag"), search("b-$tag").items.map { it.identifier }, "by the identifier")
        assertEquals(listOf("percent-$tag"), search(tag, "TEAM").items.map { it.identifier })
        assertEquals(emptyList(), search("gone-$tag").items, "what is gone cannot be picked")
        assertEquals(rest.size, search(null).items.size, "a blank search shows the first ones")
        assertEquals(rest.size, search("  ").items.size)
        assertEquals(listOf("percent-$tag"), search(null).items.take(1).map { it.identifier }, "by title")
    }

    @Test
    fun `the search holds 20, says when there are more, and refuses what it cannot take`() = testApplication {
        readingToadie()
        val user = person()
        toadieSays(*(1..21).map { entity(newId(), "many-%02d-$tag".format(it)) }.toTypedArray())

        val many: ToadieEntitySearch = user.get("$SEARCH_PATH?q=many-").body()
        assertEquals(20, many.items.size)
        assertTrue(many.truncated)
        assertEquals("many-01-$tag", many.items.first().identifier)
        assertFalse(user.get("$SEARCH_PATH?q=many-1").body<ToadieEntitySearch>().truncated)

        assertEquals(HttpStatusCode.OK, user.get("$SEARCH_PATH?q=${"q".repeat(200)}").status)
        for (bad in listOf("q=${"q".repeat(201)}", "blueprint=${"b".repeat(101)}", "q=a&q=b", "blueprint=a&blueprint=b", "q=a%00b")) {
            val response = user.get("$SEARCH_PATH?$bad")
            assertEquals(HttpStatusCode.BadRequest, response.status, "$bad: ${response.bodyAsText()}")
        }
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(SEARCH_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("$SEARCH_PATH?q=a&q=b").status, "the guard first")
        assertContains(user.get("$SEARCH_PATH?q=a&q=b").bodyAsText(), "must not be repeated")
        assertEquals(ToadieEntityState("a", "b", null, ToadieState.UNKNOWN, null), user.lookup("b", "a").entity)
    }
}
