package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.catalog.ToadieReferenceServiceKey
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.catalog.ToadieUser
import ch.nokillswit.catalog.ToadieUserTeam
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieRelationCount
import ch.nokillswit.toadie.ToadieRelationEnd
import ch.nokillswit.toadie.ToadieRelationList
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val RELATIONS_PATH = "/api/v1/toadie/relations"

/**
 * Who uses it, according to Toadie (`catalog/ToadieUsage.kt`): beside the references of an asset, as the list `toadieUsers` of the
 * query language, and the relation names an administrator chooses from. The copy and the connection are one for a whole database, so
 * these tests have the schedule's own, empty it before each of them, and give every entity an id of its own.
 */
class ToadieUsageTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY
    private val toadie = ChangingToadie()
    private lateinit var app: Application
    private val tag = freshName("u").replace("-", "")
    private val ids = AtomicInteger(Random.nextInt(1_000_000, 2_000_000_000))

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private suspend fun ApplicationTestBuilder.readingToadie(vararg extra: Pair<String, String>) {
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
        connections().saveForTest()
        ScheduledCopyDatabase.postponeClock()
    }

    private fun connections() = app.attributes[ToadieConnectionServiceKey]

    /** A save of the relations alone: no key with it, so that nothing of the reading changes. */
    private suspend fun choose(vararg relations: String) {
        assertEquals(false, connections().saveForTest(apiKey = null, usageRelations = relations.toList()).readingChanged)
    }

    private suspend fun ApplicationTestBuilder.signedIn(role: UserRole): HttpClient {
        val email = uniqueEmail("toadie-usage")
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = role, language = "en"),
        )
        return authedClient(email, "pw")
    }

    private suspend fun ApplicationTestBuilder.administrator() = signedIn(UserRole.ADMIN)

    private fun entity(
        identifier: String,
        blueprint: String = "service",
        title: String = "",
        teams: List<String> = emptyList(),
        relations: List<ToadieRelationEnd> = emptyList(),
    ) = ToadieEntity(ids.incrementAndGet().toUInt(), blueprint, identifier, title, teams, relations)

    private fun store(identifier: String, blueprint: String = "resource") = entity(identifier, blueprint)

    private fun ToadieEntity.to(relation: String, target: ToadieEntity) =
        copy(relations = relations + ToadieRelationEnd(relation, target.blueprint, target.identifier))

    private suspend fun toadieSays(entities: List<ToadieEntity>) {
        toadie.says(entities)
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    private suspend fun toadieSays(vararg entities: ToadieEntity) = toadieSays(entities.toList())

    private suspend fun HttpClient.say(asset: UInt, entity: ToadieEntity, kind: ToadieReferenceKind = same) =
        say(asset, entity.blueprint, entity.identifier, kind)

    private suspend fun HttpClient.say(
        asset: UInt,
        blueprint: String,
        identifier: String,
        kind: ToadieReferenceKind = same,
    ): ToadieReferenceResponse {
        val response = postJson("/api/v1/assets/$asset/toadie-references", ToadieReferenceRequest(kind, blueprint, identifier))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.references(asset: UInt): List<ToadieReferenceResponse> {
        val response = get("/api/v1/assets/$asset/toadie-references")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<ToadieReferenceList>().items
    }

    /** The reference [id] among those of [asset], which must be what a read of it by its id says too, own or not. */
    private suspend fun HttpClient.said(asset: UInt, id: UInt): ToadieReferenceResponse {
        val listed = references(asset).single { it.id == id }
        val read: ToadieReferenceResponse = get("/api/v1/toadie-references/$id").body()
        assertEquals(listed.copy(inherited = false), read)
        return listed
    }

    private fun user(entity: ToadieEntity, vararg relations: String, teams: List<ToadieUserTeam> = emptyList()) =
        ToadieUser(entity.blueprint, entity.identifier, entity.title.ifEmpty { null }, teams, relations.toList())

    private fun assertUsers(reference: ToadieReferenceResponse, vararg expected: ToadieUser) {
        assertEquals(expected.toList(), reference.usedBy, "${reference.kind} ${reference.identifier}")
        assertEquals(expected.size, reference.usedByTotal, "${reference.kind} ${reference.identifier}")
    }

    private fun assertNothingKnown(reference: ToadieReferenceResponse) {
        assertEquals(emptyList(), reference.usedBy, "${reference.kind} ${reference.identifier}")
        assertNull(reference.usedByTotal, "${reference.kind} ${reference.identifier} ${reference.toadieState}")
    }

    // --- Beside a reference ------------------------------------------------------------------------------------------------------

    @Test
    fun `own and inherited references say who uses them, one line for each user with all its relations`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val root = admin.assetAt(db.id, db.name)
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val server = store("server-$tag")
        val dataset = store("orders-$tag", "dataset")
        val team = entity("payments-$tag", "_team", "Payments squad")
        val checkout = entity("checkout-$tag", title = "Checkout service", teams = listOf("payments-$tag"))
            .to("uses", server).to("produces_datasets", dataset).to("consumes_datasets", dataset).to("owns", server)
        // Neither relation is one of those chosen: a name is compared exactly.
        val billing = entity("billing-$tag").to("Uses", server).to("owns", dataset)
        // An entity is not a user of itself.
        val self = server.to("uses", server)
        toadieSays(self, dataset, team, checkout, billing)
        val onRoot = admin.say(root.id, server)
        val onOrders = admin.say(orders.id, dataset)
        val consumer = admin.say(orders.id, server, usedBy)
        val teams = listOf(ToadieUserTeam("payments-$tag", "Payments squad"))

        val own = admin.said(orders.id, onOrders.id)
        assertUsers(own, user(checkout, "consumes_datasets", "produces_datasets", teams = teams))
        assertUsers(admin.said(orders.id, onRoot.id), user(checkout, "uses", teams = teams))
        assertEquals(true, admin.said(orders.id, onRoot.id).inherited)
        assertUsers(admin.said(total.id, onRoot.id), user(checkout, "uses", teams = teams))
        // A USED_BY reference says who uses the asset, so it has no users of its own to say.
        assertNothingKnown(admin.said(orders.id, consumer.id))
        // The answer to the create says it too.
        assertEquals(1, onRoot.usedByTotal)

        // Which names mean use is the connection's, compared exactly, and counts at once: nothing is read again.
        choose("Uses")
        assertUsers(admin.said(orders.id, onRoot.id), user(billing, "Uses"))
        assertUsers(admin.said(orders.id, onOrders.id))
        choose("owns", "uses", "Uses")
        assertUsers(
            admin.said(orders.id, onRoot.id),
            user(billing, "Uses"),
            user(checkout, "owns", "uses", teams = teams),
        )
        assertUsers(admin.said(orders.id, onOrders.id), user(billing, "owns"))
        choose()
        assertNothingKnown(admin.said(orders.id, onRoot.id))
        assertNothingKnown(admin.said(orders.id, onOrders.id))
    }

    @Test
    fun `at most 50 users by title or identifier, with the total, and 10 teams each with the titles Toadie has`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val target = store("target-$tag")
        // 48 by identifier alone, two titles that are one without case and so are told apart by id, and one that sorts first.
        val plain = (10..57).map { entity("m$it-$tag").to("uses", target) }
        val first = entity("zzz-$tag", title = "aaa first").to("uses", target)
        val twin = entity("y-$tag", title = "Zeta").to("uses", target)
        val twinToo = entity("x-$tag", title = "zeta").to("uses", target)
        toadieSays(listOf(target, first, twin, twinToo) + plain)
        val reference = admin.say(orders.id, target)

        val said = admin.said(orders.id, reference.id)

        assertEquals(51, said.usedByTotal)
        assertEquals(50, said.usedBy.size)
        assertEquals(
            listOf(first.identifier) + plain.map { it.identifier } + twin.identifier,
            said.usedBy.map { it.identifier },
            "by title, else identifier, without case, then id; the second of the two Zetas is the 51st",
        )

        // Twelve teams: the first ten by the title their _team entity has, else by identifier.
        val squad = entity("t11-$tag", "_team", "Aardvarks")
        val spelled = entity("T00-$tag", "_team", "Spelled another way")
        val elsewhere = entity("t01-$tag", "team", "Not of the _team blueprint")
        val names = (0..11).map { "t${it.toString().padStart(2, '0')}-$tag" }
        val many = entity("many-$tag", teams = names.shuffled()).to("uses", target)
        toadieSays(target, many, squad, spelled, elsewhere)
        val teamed = admin.said(orders.id, reference.id)
        assertEquals(1, teamed.usedByTotal, "the others are no longer in Toadie")
        assertEquals(
            listOf(ToadieUserTeam("t11-$tag", "Aardvarks")) + names.take(9).map { ToadieUserTeam(it, null) },
            teamed.usedBy.single().teams,
        )

        // The title is that of a _team entity that is still there.
        sql("UPDATE toadie_entities SET gone_since = 1 WHERE id = ${squad.id}")
        assertEquals(names.take(10).map { ToadieUserTeam(it, null) }, admin.said(orders.id, reference.id).usedBy.single().teams)
        toadieSays(target, many, spelled, elsewhere)
        assertEquals(names.take(10).map { ToadieUserTeam(it, null) }, admin.said(orders.id, reference.id).usedBy.single().teams)
    }

    @Test
    fun `no total is said where nothing is known, and 0 where Toadie names nobody`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val lonely = store("lonely-$tag")
        val busy = store("busy-$tag")
        val leaving = store("leaving-$tag")
        val user = entity("user-$tag").to("uses", busy).to("uses", leaving)
        toadieSays(lonely, busy, leaving, user)
        val nobody = admin.say(orders.id, lonely)
        val somebody = admin.say(orders.id, busy)
        val gone = admin.say(orders.id, leaving)
        val consumer = admin.say(customers.id, busy, usedBy)
        val notRead = admin.say(orders.id, "resource", "later-$tag")

        assertEquals(ToadieState.CURRENT, admin.said(orders.id, nobody.id).toadieState)
        assertUsers(admin.said(orders.id, nobody.id))
        assertUsers(admin.said(orders.id, somebody.id), user(user, "uses"))
        assertUsers(admin.said(orders.id, gone.id), user(user, "uses"))
        assertNothingKnown(admin.said(customers.id, consumer.id))
        assertEquals(ToadieState.NOT_READ, admin.said(orders.id, notRead.id).toadieState)
        assertNothingKnown(admin.said(orders.id, notRead.id))

        toadieSays(lonely, busy, user)
        assertEquals(ToadieState.GONE, admin.said(orders.id, gone.id).toadieState)
        assertNothingKnown(admin.said(orders.id, gone.id))
        assertEquals(ToadieState.UNKNOWN, admin.said(orders.id, notRead.id).toadieState)
        assertNothingKnown(admin.said(orders.id, notRead.id))

        // A reference never found, whose typed names are now those of an entity, is current and has that entity's users.
        sql("UPDATE asset_toadie_references SET toadie_id = NULL WHERE id = ${somebody.id}")
        assertEquals(ToadieState.CURRENT, admin.said(orders.id, somebody.id).toadieState)
        assertUsers(admin.said(orders.id, somebody.id), user(user, "uses"))

        choose()
        assertNothingKnown(admin.said(orders.id, nobody.id))
        assertNothingKnown(admin.said(orders.id, somebody.id))
        choose("uses")
        assertUsers(admin.said(orders.id, nobody.id))

        connections().saveForTest(enabled = false)
        assertEquals(ToadieState.NOT_READ, admin.said(orders.id, somebody.id).toadieState)
        assertNothingKnown(admin.said(orders.id, somebody.id))
        assertNothingKnown(admin.said(orders.id, nobody.id))
    }

    private fun sql(statement: String) = ScheduledCopyDatabase.sql(statement)

    // --- One snapshot ------------------------------------------------------------------------------------------------------------

    /**
     * Makes [publish] commit between the statements of both reads of the reference [id] of [asset], its list and its own, and
     * answers what they said. A transaction of the application's database holds the relations, so that each read gets as far as
     * the statement that asks who uses the entity and waits there; then [publish] runs in that transaction (a nested one joins the
     * outer), and its commit is what lets the reads go on.
     */
    private suspend fun HttpClient.saidAcross(asset: UInt, id: UInt, publish: suspend () -> Unit): List<ToadieReferenceResponse> =
        coroutineScope {
            val holding = CompletableDeferred<Int>()
            val waiting = CompletableDeferred<Unit>()
            val publishing = async(Dispatchers.IO) {
                suspendTransaction(app.attributes[DatabaseKey]) {
                    SqlText("LOCK TABLE toadie_relations IN ACCESS EXCLUSIVE MODE").execute()
                    holding.complete(SqlText("SELECT pg_backend_pid() AS pid").rows { it.int("pid") }.single())
                    waiting.await()
                    publish()
                }
            }
            val holder = holding.await()
            val listed = async(Dispatchers.IO) { references(asset).single { it.id == id } }
            val read = async(Dispatchers.IO) { get("/api/v1/toadie-references/$id").body<ToadieReferenceResponse>() }
            awaitWaitingFor(holder, 2)
            waiting.complete(Unit)
            publishing.await()
            listOf(listed.await(), read.await())
        }

    /** Waits until [count] sessions of this database wait for a lock that [holder] holds. */
    private suspend fun awaitWaitingFor(holder: Int, count: Int) = withContext(Dispatchers.IO) {
        ScheduledCopyDatabase.connect().use { db ->
            db.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))").use { query ->
                query.setInt(1, holder)
                withTimeout(15.seconds) {
                    while (query.executeQuery().use { it.next(); it.getInt(1) } < count) delay(25.milliseconds)
                }
            }
        }
    }

    @Test
    fun `a publish that commits while a reference is read is not seen by half of it, the entity gone`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val server = store("server-$tag")
        val billing = entity("billing-$tag").to("uses", server)
        toadieSays(server, billing)
        val reference = admin.say(orders.id, server)

        val across = admin.saidAcross(orders.id, reference.id) { toadieSays(billing) }

        for (said in across) {
            assertEquals(ToadieState.CURRENT, said.toadieState)
            assertUsers(said, user(billing, "uses"))
        }
        val after = admin.said(orders.id, reference.id)
        assertEquals(ToadieState.GONE, after.toadieState)
        assertNothingKnown(after)
    }

    @Test
    fun `a publish that commits while a reference is read is not seen by half of it, its id another entity's`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val server = store("server-$tag")
        val billing = entity("billing-$tag").to("uses", server)
        toadieSays(server, billing)
        val reference = admin.say(orders.id, server)
        // A Toadie restored from before the entity was made: its id is another entity's there, which somebody else uses.
        val other = store("other-$tag").copy(id = server.id)
        val shipping = entity("shipping-$tag").to("uses", other)
        toadie.says(listOf(other, shipping))
        sql("UPDATE toadie_status SET revision = 1000000 WHERE id = 1")
        val refresher = checkNotNull(app.attributes[ToadieScheduleKey].refresher())
        val held = refresher.refresh(asked = true)
        assertEquals(ToadieProblem.REVISION_WENT_BACK, (held as? ToadieAttempt.Failed)?.problem, "$held")

        val across = admin.saidAcross(orders.id, reference.id) {
            val attempt = refresher.refresh(asked = true, accept = ToadieProblem.REVISION_WENT_BACK)
            assertTrue(attempt is ToadieAttempt.Published, "$attempt")
        }

        for (said in across) {
            assertEquals(server.identifier, said.identifier)
            assertUsers(said, user(billing, "uses"))
        }
        assertNothingKnown(admin.said(orders.id, reference.id))
    }

    @Test
    fun `a publish that commits while the assets of an entity are read is not seen by half of them`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val server = store("server-$tag")
        toadieSays(server)
        val reference = admin.say(orders.id, server)
        val references = app.attributes[ToadieReferenceServiceKey]
        // The count does not read the users, the page does, and a publish does not.
        val users = holdLocks("LOCK TABLE users IN ACCESS EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl)
        val found = try {
            coroutineScope {
                val reading = async(Dispatchers.IO) {
                    references.matching(server.blueprint, server.identifier, PageRequest(1, 20, emptyList()))
                }
                try {
                    awaitWaitingFor(users.pid, 1)
                    toadieSays(server.copy(identifier = "renamed-$tag"))
                } finally {
                    users.release()
                }
                reading.await()
            }
        } finally {
            users.release()
        }

        assertEquals(ToadieState.CURRENT, found.entity.toadieState)
        assertEquals(1, found.total)
        assertEquals(listOf(reference.id), found.items.map { it.id })
    }

    @Test
    fun `an entity that is gone uses nothing, on the card and in a query`() = testApplication {
        readingToadie()
        val admin = administrator()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val target = store("target-$tag")
        val stays = entity("stays-$tag").to("uses", target)
        val leaves = entity("leaves-$tag").to("uses", target)
        toadieSays(target, stays, leaves)
        val reference = admin.say(orders.id, target)
        val asked = "'service ${leaves.identifier}' IN x.toadieUsers"
        assertUsers(admin.said(orders.id, reference.id), user(leaves, "uses"), user(stays, "uses"))
        assertEquals(setOf(orders.path), admin.found(db, AssetKind.TABLE, asked))

        // A publish takes the relations of an entity that is gone along; the rule does not lean on that alone.
        sql("UPDATE toadie_entities SET gone_since = 1 WHERE id = ${leaves.id}")

        assertUsers(admin.said(orders.id, reference.id), user(stays, "uses"))
        assertEquals(emptySet(), admin.found(db, AssetKind.TABLE, asked))
        toadieSays(target, stays)
        assertUsers(admin.said(orders.id, reference.id), user(stays, "uses"))
        assertEquals(emptySet(), admin.found(db, AssetKind.TABLE, asked))
    }

    // --- The relation names of the copy ------------------------------------------------------------------------------------------

    @Test
    fun `an administrator is offered the relation names of the copy, the most frequent first`() = testApplication {
        readingToadie()
        val admin = administrator()
        suspend fun names(): List<ToadieRelationCount> {
            val response = admin.get(RELATIONS_PATH)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<ToadieRelationList>().items
        }
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get(RELATIONS_PATH).status)
        assertEquals(HttpStatusCode.Forbidden, signedIn(UserRole.USER).get(RELATIONS_PATH).status)
        assertEquals(emptyList(), names(), "nothing was read")

        val target = store("target-$tag")
        val other = store("other-$tag")
        val leaving = entity("leaving-$tag").to("zeta", target).to("leaving_only", target)
        val staying = entity("staying-$tag").to("zeta", target).to("Alpha", target).to("uses", target).to("uses", other)
        toadieSays(target, other, staying, leaving.to("uses", other))
        fun count(relation: String, count: Int) = ToadieRelationCount(relation, count)
        assertEquals(listOf(count("uses", 3), count("zeta", 2), count("Alpha", 1), count("leaving_only", 1)), names())

        // Those of an entity that is gone are left out, at either end of a relation.
        sql("UPDATE toadie_entities SET gone_since = 1 WHERE id = ${leaving.id}")
        assertEquals(listOf(count("uses", 2), count("Alpha", 1), count("zeta", 1)), names())
        sql("UPDATE toadie_entities SET gone_since = 1 WHERE id = ${other.id}")
        assertEquals(listOf(count("Alpha", 1), count("uses", 1), count("zeta", 1)), names())

        connections().saveForTest(enabled = false)
        assertEquals(3, names().size, "the copy is there, read just now or not")

        sql(
            "INSERT INTO toadie_relations (from_id, relation, to_id) " +
                "SELECT ${staying.id}, 'r' || i, ${target.id} FROM generate_series(1, 250) i",
        )
        assertEquals(200, names().size)
    }

    // --- In the query language ---------------------------------------------------------------------------------------------------

    private suspend fun HttpClient.found(db: DatabaseResponse, kind: AssetKind, condition: String): Set<String> {
        val from = "MATCH (:Database {name: '${db.name}'})"
        val label = kind.name.lowercase().replaceFirstChar { it.uppercase() }
        val query = if (kind == AssetKind.DATABASE) {
            "MATCH (x:Database {name: '${db.name}'}) WHERE $condition RETURN x"
        } else {
            "$from-[:HAS*]->(x:$label) WHERE $condition RETURN x"
        }
        return queryPage(query).items.map { it.path }.toSet()
    }

    private class Shop(val db: DatabaseResponse, val root: AssetResponse, val orders: AssetResponse, val customers: AssetResponse)

    /** A shop whose database is one entity, its `orders` table another, and `customers` used by a service a person named. */
    private suspend fun HttpClient.shop(server: ToadieEntity, dataset: ToadieEntity, direct: ToadieEntity): Shop {
        val db = shopDatabase()
        val shop = Shop(
            db,
            assetAt(db.id, db.name),
            assetAt(db.id, "${db.name}.public.orders"),
            assetAt(db.id, "${db.name}.public.customers"),
        )
        say(shop.root.id, server)
        say(shop.orders.id, dataset)
        say(shop.customers.id, direct, usedBy)
        return shop
    }

    @Test
    fun `toadieUsers holds who uses what the SAME references in effect mean, and reads as the other lists do`() = testApplication {
        readingToadie()
        val admin = administrator()
        val server = store("server-$tag")
        val dataset = store("orders-$tag", "dataset")
        val direct = entity("direct-$tag")
        val checkout = entity("Checkout-$tag").to("uses", server)
        val nightly = entity("nightly-$tag", "job").to("consumes_datasets", dataset)
        // Not a user: a relation in another case, and the entity itself.
        val billing = entity("billing-$tag").to("Uses", server).to("uses", direct)
        toadieSays(server.to("uses", server), dataset, direct, checkout, nightly, billing)
        val shop = admin.shop(server, dataset, direct)
        val db = shop.db
        val tables = admin.found(db, AssetKind.TABLE, "x.id > 0")
        val columns = admin.found(db, AssetKind.COLUMN, "x.id > 0")
        val orderColumns = columns.filter { it.startsWith("${shop.orders.path}.") }.toSet()
        val byServer = "'service ${checkout.identifier}' IN x.toadieUsers"

        // Own and inherited: the database's reference counts for everything in it.
        assertEquals(setOf(db.name), admin.found(db, AssetKind.DATABASE, byServer))
        assertEquals(tables, admin.found(db, AssetKind.TABLE, byServer))
        assertEquals(columns, admin.found(db, AssetKind.COLUMN, byServer))
        val byJob = "'job ${nightly.identifier}' IN x.toadieUsers"
        assertEquals(setOf(shop.orders.path), admin.found(db, AssetKind.TABLE, byJob))
        assertEquals(orderColumns, admin.found(db, AssetKind.COLUMN, byJob))
        assertEquals(emptySet(), admin.found(db, AssetKind.DATABASE, byJob), "nothing below counts")
        assertEquals(tables - shop.orders.path, admin.found(db, AssetKind.TABLE, "NOT $byJob"))
        // The entity itself, a USED_BY reference and another case of a relation give no user.
        for (absent in listOf(server, billing, direct)) {
            val condition = "'${absent.blueprint} ${absent.identifier}' IN x.toadieUsers"
            assertEquals(emptySet(), admin.found(db, AssetKind.TABLE, condition), absent.identifier)
        }

        // Every comparison ignores case.
        for (condition in listOf(
            "'SERVICE ${checkout.identifier.uppercase()}' IN x.toadieUsers",
            "x.toadieUsers CONTAINS 'CHECKOUT-$tag'",
            "x.toadieUsers STARTS WITH 'Service checkout'",
            "x.toadieUsers ENDS WITH 'CHECKOUT-${tag.uppercase()}'",
            "x.toadieUsers =~ 'SERVICE checkout-.*'",
        )) {
            assertEquals(setOf(db.name), admin.found(db, AssetKind.DATABASE, condition), condition)
        }
        assertEquals(setOf(db.name), admin.found(db, AssetKind.DATABASE, "x.toadieUsers IS NOT NULL"))
        assertEquals(emptySet(), admin.found(db, AssetKind.DATABASE, "x.toadieUsers IS NULL"))
        assertEquals(emptySet(), admin.found(db, AssetKind.TABLE, "x.toadieUsers IS NULL"))

        // The documented example, and only a text written out is compared.
        val example = "MATCH (d:Database) WHERE 'service ${checkout.identifier}' IN d.toadieUsers RETURN d"
        assertEquals(listOf(db.name), admin.queryPage(example).items.map { it.path })
        for (comparison in listOf("x.name IN x.toadieUsers", "x.toadieUsers CONTAINS x.name", "x.toadieUsers = 'a'")) {
            val problem = admin.refusedQuery("MATCH (x:Table) WHERE $comparison RETURN x")
            assertEquals(listOf("TYPE_MISMATCH"), problem.diagnostics.map { it.code }, comparison)
        }

        // A chosen name counts at once and exactly.
        choose("Uses")
        assertEquals(emptySet(), admin.found(db, AssetKind.DATABASE, byServer))
        assertEquals(setOf(db.name), admin.found(db, AssetKind.DATABASE, "'service ${billing.identifier}' IN x.toadieUsers"))
        assertEquals(tables, admin.found(db, AssetKind.TABLE, "x.toadieUsers IS NOT NULL"))
        assertEquals(emptySet(), admin.found(db, AssetKind.TABLE, byJob))
        choose()
        assertEquals(tables, admin.found(db, AssetKind.TABLE, "x.toadieUsers IS NULL"))
        choose("uses", "consumes_datasets")
        assertEquals(setOf(shop.orders.path), admin.found(db, AssetKind.TABLE, byJob))

        // Empty while Toadie is not read.
        connections().saveForTest(enabled = false)
        assertEquals(tables, admin.found(db, AssetKind.TABLE, "x.toadieUsers IS NULL"))
        assertEquals(emptySet(), admin.found(db, AssetKind.DATABASE, byServer))
        assertEquals(emptySet(), admin.found(db, AssetKind.DATABASE, "x.toadieUsers CONTAINS 'checkout'"))
    }

    @Test
    fun `a key with a limited reach finds by users only what it sees, and the vocabulary explains the list`() = testApplication {
        readingToadie("integration.enabled" to "true")
        val admin = administrator()
        val seenStore = store("seen-$tag")
        val hiddenStore = store("hidden-$tag")
        val both = entity("both-$tag").to("uses", seenStore).to("uses", hiddenStore)
        val hiddenOnly = entity("secret-$tag").to("uses", hiddenStore)
        toadieSays(seenStore, hiddenStore, both, hiddenOnly)
        val seen = admin.shopDatabase()
        val hidden = admin.shopDatabase()
        admin.say(admin.assetAt(seen.id, seen.name).id, seenStore)
        admin.say(admin.assetAt(hidden.id, hidden.name).id, hiddenStore)
        val access = KeyAccess(
            IntegrationScope.READ,
            seesAll = false,
            seesDatabaseIds = listOf(seen.id),
            changesAll = true,
            changesDatabaseIds = emptyList(),
        )

        // A key of this application's own database, which the shared test clients do not write to.
        val owner = UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = uniqueEmail("toadie-key"), passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN,
                language = "en"),
        )
        val name = "agent-$tag"
        val created = app.attributes[IntegrationClientServiceKey].create(name, owner, access)
        McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId).let { agent ->
            suspend fun databases(condition: String): List<String> {
                val answer = agent.call("run_query", mcpArgs("query" to "MATCH (d:Database) WHERE $condition RETURN d"))
                return answer.items.map { it["path"]!!.jsonPrimitive.content }
            }
            suspend fun refusal(condition: String): String {
                val answer = agent.call("run_query", mcpArgs("query" to "MATCH (d:Database) WHERE $condition RETURN d"))
                assertTrue(answer.isError, "$condition was answered: ${answer.data}")
                return answer.message
            }
            assertEquals(listOf(seen.name), databases("'service ${both.identifier}' IN d.toadieUsers"))
            assertEquals(emptyList(), databases("'service ${hiddenOnly.identifier}' IN d.toadieUsers"))
            assertEquals(listOf(seen.name), databases("d.toadieUsers IS NOT NULL AND d.name = '${seen.name}'"))

            // A part or a pattern of a name is refused, in the same words whether anybody goes by it or not.
            for (operator in listOf("CONTAINS", "STARTS WITH", "ENDS WITH", "=~")) {
                val said = refusal("d.toadieUsers $operator 'service both-$tag'")
                assertContains(said, "'service checkout' IN d.toadieUsers")
                assertEquals(said, refusal("d.toadieUsers $operator 'service none-$tag'"), operator)
            }

            val language = agent.call("describe_query_language").data.toString()
            assertContains(language, "v.toadieUsers")
            assertContains(language, "toadieSameAs, toadieUsedBy and toadieUsers")
            assertContains(language, "looks in v.toadieUsers for a whole name only")
        }
    }
}
