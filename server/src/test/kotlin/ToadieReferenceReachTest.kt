package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetEvents
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.MAX_TOADIE_REFERENCES_PER_ASSET
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceEntry
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceService
import ch.nokillswit.catalog.ToadieReferenceServiceKey
import ch.nokillswit.catalog.ToadieReferenceToAdd
import ch.nokillswit.catalog.addToadieReferences
import ch.nokillswit.catalog.removeToadieReference
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.toadie.toadieCopyCanBeAsked
import ch.nokillswit.toadie.toadieLastReadAt
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.r2dbc.spi.IsolationLevel
import java.time.Instant
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * References to Toadie written and listed within a [Reach], and what an agent's entry is judged by that a person's is not. The writes
 * are called here as the tools of a key call them (`McpToadieWriteTest` has the tools). Over a database of its own, as
 * `ToadieReferenceCopyTest`, which has a copy of Toadie to ask.
 */
class ToadieReferenceReachTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY
    private val toadie = ChangingToadie()
    private val events = EventLog(ScheduledCopyDatabase.database, AssetEvents)
    private val tag = freshName("t").replace("-", "")
    private lateinit var app: Application

    /** Three databases with the same tables, as a limited key has them: it sees the first two and changes the first. */
    private inner class Three(
        val admin: HttpClient,
        val adminId: UInt,
        val changeable: DatabaseResponse,
        val seen: DatabaseResponse,
        val hidden: DatabaseResponse,
    ) {
        val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(changeable.id to true, seen.id to false))

        suspend fun table(database: DatabaseResponse, name: String = "orders"): AssetResponse =
            admin.assetAt(database.id, "${database.name}.public.$name")

        /** One said by a person whom nothing is hidden from. */
        suspend fun said(asset: UInt, identifier: String, kind: ToadieReferenceKind = same): UInt =
            references.create(asset, reference(identifier, kind), adminId, Reach.EVERYTHING)

        suspend fun add(
            vararg items: ToadieReferenceToAdd,
            entry: ToadieReferenceEntry = ToadieReferenceEntry.AGENT,
            reach: Reach = this.reach,
        ): List<UInt?> = suspendTransaction(ScheduledCopyDatabase.database, transactionIsolation = IsolationLevel.READ_COMMITTED) {
            addToadieReferences(events, items.toList(), adminId, reach, entry)
        }
    }

    private val references: ToadieReferenceService get() = app.attributes[ToadieReferenceServiceKey]

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** An application over the database of its own, with Toadie not switched on. */
    private suspend fun ApplicationTestBuilder.three(): Three {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
        )
        application {
            attributes.put(ToadieSourceKey, toadie)
            app = this
        }
        startApplication()
        val email = uniqueEmail("toadie-reach")
        val adminId = UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN, language = "en"),
        )
        val admin = authedClient(email, "pw")
        return Three(admin, adminId, admin.shopDatabase(), admin.shopDatabase(), admin.shopDatabase())
    }

    private suspend fun readToadie() {
        app.attributes[ToadieConnectionServiceKey].saveForTest(enabled = true)
        ScheduledCopyDatabase.postponeClock()
    }

    private var lastEntity = Random.nextInt(1_000_000, 2_000_000_000)

    private fun entity(identifier: String) =
        ToadieEntity((++lastEntity).toUInt(), "resource", identifier, "The $identifier", emptyList(), emptyList())

    private suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    private fun reference(identifier: String, kind: ToadieReferenceKind = same, note: String? = null) =
        ToadieReferenceRequest(kind, "resource", identifier, note)

    private fun item(asset: AssetResponse, identifier: String, kind: ToadieReferenceKind = same, note: String? = null) =
        ToadieReferenceToAdd(asset.id, reference(identifier, kind, note))

    private suspend fun <T> asked(block: suspend () -> T): T = suspendTransaction(ScheduledCopyDatabase.database) { block() }

    private suspend fun countOf(vararg assets: AssetResponse): Long = asked {
        SqlText("SELECT count(*) FROM asset_toadie_references WHERE asset_id = ").bindAnyId(assets.map { it.id }).long()
    }

    private suspend fun entityOf(reference: UInt): Long? = asked {
        SqlText("SELECT toadie_id FROM asset_toadie_references WHERE id = ").bind(reference).rows { listOf(it.longOrNull("toadie_id")) }
            .single().single()
    }

    private fun assertUnseen(hidden: DatabaseResponse, failure: OutOfSightException, message: String) {
        assertEquals(hidden.id, failure.databaseId)
        assertEquals(message, failure.message)
    }

    // --- What a reach allows ---------------------------------------------------------------------------------------------------

    @Test
    fun `a list is answered whole where the asset is seen, and as for no asset where it is not`() = testApplication {
        val three = three()
        val root = three.admin.assetAt(three.seen.id, three.seen.name)
        val table = three.table(three.seen)
        val above = three.said(root.id, "above")
        val own = three.said(table.id, "own")
        val hidden = three.table(three.hidden)
        three.said(hidden.id, "hidden")

        val listed = assertNotNull(references.listFor(table.id, three.reach))

        assertEquals(listOf(own, above), listed.items.map { it.id })
        assertEquals(references.listFor(table.id, Reach.EVERYTHING), listed)
        assertNull(references.listFor(hidden.id, three.reach))
        assertNull(references.listFor(2_000_000_000u, three.reach))
        assertEquals(listOf(own, above), references.listForKey(table.id, three.reach, users = 10).map { it.id })
        for (asset in listOf(hidden.id, 2_000_000_000u)) assertEquals(emptyList(), references.listForKey(asset, three.reach, users = 10))
        assertEquals(1, references.listFor(hidden.id, Reach.EVERYTHING)?.items?.size)
    }

    @Test
    fun `a reference is added only where the reach may change, and that is judged before any value`() = testApplication {
        val three = three()
        val (changeable, seen, hidden) = listOf(three.changeable, three.seen, three.hidden).map { three.table(it) }
        val unfit = reference("not an identifier")
        val nowhere = 2_000_000_000u
        for (request in listOf(reference("orders"), unfit)) {
            assertUnseen(
                three.hidden,
                assertFailsWith<OutOfSightException> { references.create(hidden.id, request, three.adminId, three.reach) },
                assertFailsWith<NotFoundException> { references.create(nowhere, request, three.adminId, three.reach) }.message.orEmpty(),
            )
            val refused = assertFailsWith<OutOfReachException> { references.create(seen.id, request, three.adminId, three.reach) }
            assertEquals(three.seen.id, refused.databaseId)
            assertContains(refused.message.orEmpty(), seen.path)
        }
        assertFailsWith<BadRequestException> { references.create(changeable.id, unfit, three.adminId, three.reach) }

        // One item that is refused refuses all of them, wherever it stands; what is not seen comes first.
        val fits = item(changeable, "orders")
        assertFailsWith<OutOfReachException> { three.add(fits, item(seen, "orders")) }
        assertFailsWith<OutOfSightException> { three.add(fits, item(seen, "orders"), item(hidden, "orders")) }
        assertEquals(0L, countOf(changeable, seen, hidden))

        // Among several, the first that is hidden or nowhere is the one named, so that neither can be told from the other.
        val none = ToadieReferenceToAdd(nowhere, reference("orders"))
        val first = assertFailsWith<OutOfSightException> { three.add(fits, item(hidden, "orders"), none) }
        assertUnseen(three.hidden, first, "Asset ${hidden.id} not found")
        val other = assertFailsWith<NotFoundException> { three.add(fits, none, item(hidden, "orders")) }
        assertEquals("Asset $nowhere not found", other.message)

        val created = references.create(changeable.id, reference("orders"), three.adminId, three.reach)
        assertEquals(created, references.listFor(changeable.id, three.reach)?.items?.single()?.id)
    }

    @Test
    fun `a reference is removed only where the reach may change, and a hidden one is one that is not there`() = testApplication {
        val three = three()
        val changeable = three.table(three.changeable)
        val inChangeable = three.said(changeable.id, "orders", usedBy)
        val inSeen = three.said(three.table(three.seen).id, "orders")
        val inHidden = three.said(three.table(three.hidden).id, "orders")
        suspend fun remove(id: UInt) = references.delete(id, three.adminId, three.reach)

        val nowhere = assertFailsWith<NotFoundException> { remove(2_000_000_000u) }
        assertUnseen(three.hidden, assertFailsWith<OutOfSightException> { remove(inHidden) }, nowhere.message.orEmpty())
        assertEquals(three.seen.id, assertFailsWith<OutOfReachException> { remove(inSeen) }.databaseId)
        assertEquals(3L, countOf(changeable, three.table(three.seen), three.table(three.hidden)))

        val params = mapOf("suggestedBy" to "A key", "kind" to "x")
        asked { removeToadieReference(events, inChangeable, three.adminId, three.reach, ToadieReferenceEntry.PERSON, params) }

        assertEquals(0L, countOf(changeable))
        val event = three.admin.assetEvents(changeable.id).first()
        assertEquals(AssetEventType.REFERENCE_REMOVED, event.type)
        val said = mapOf("suggestedBy" to "A key", "kind" to "USED_BY", "blueprint" to "resource", "identifier" to "orders")
        assertEquals(said, event.params, "what the caller adds never replaces what the reference says")
    }

    @Test
    fun `whoever does not see a database never waits for it`() = testApplication {
        val three = three()
        val hidden = three.table(three.hidden)
        val inHidden = three.said(hidden.id, "orders")
        val held = holdLocks("SELECT id FROM databases WHERE id = ${three.hidden.id} FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            withTimeout(10.seconds) {
                assertFailsWith<OutOfSightException> { three.add(item(three.table(three.changeable), "x"), item(hidden, "x")) }
                assertFailsWith<OutOfSightException> { references.create(hidden.id, reference("x"), three.adminId, three.reach) }
                assertFailsWith<OutOfSightException> { references.delete(inHidden, three.adminId, three.reach) }
            }
        } finally {
            held.release()
        }
    }

    @Test
    fun `the reach is judged again under the lock, by what the catalog says then`() = testApplication {
        val three = three()
        val table = three.table(three.changeable)
        val other = three.table(three.changeable, "customers")
        val removed = three.said(other.id, "customers")
        /** What [write] fails with when [asset] turns out to be in the hidden database once the lock is had. */
        suspend fun refusedAfterMoving(asset: AssetResponse, write: suspend () -> Unit): OutOfSightException {
            // Nothing in Hypatia moves an asset to another database: it stands for whatever the first look could not know.
            val moving = holdLocks(
                "SELECT id FROM databases WHERE id = ${three.changeable.id} FOR UPDATE",
                "UPDATE assets SET database_id = ${three.hidden.id} WHERE id = ${asset.id}",
                url = ScheduledCopyDatabase.jdbcUrl,
            )
            try {
                return coroutineScope {
                    val writing = async(Dispatchers.IO) { runCatching { write() } }
                    try {
                        awaitBlockedBy(moving.pid)
                        moving.connection.commit()
                    } finally {
                        moving.release()
                    }
                    val failure = writing.await().exceptionOrNull()
                    assertTrue(failure is OutOfSightException, "$failure")
                    failure
                }
            } finally {
                moving.release()
            }
        }
        val adding = refusedAfterMoving(table) { three.add(item(table, "orders")) }
        assertUnseen(three.hidden, adding, "Asset ${table.id} not found")
        val removing = refusedAfterMoving(other) { references.delete(removed, three.adminId, three.reach) }
        assertUnseen(three.hidden, removing, "Reference not found")
        assertEquals(0L, countOf(table))
        assertEquals(1L, countOf(other))
    }

    // --- Several at once -------------------------------------------------------------------------------------------------------

    @Test
    fun `several are added in the order given, each with its history, and what is there already is left as it is`() = testApplication {
        val three = three()
        val orders = three.table(three.changeable)
        val customers = three.table(three.changeable, "customers")
        val there = three.said(orders.id, "Orders-DB")
        val suggested = ToadieReferenceToAdd(customers.id, reference("customers", usedBy, "  reads it  "), mapOf("suggestedBy" to "A key"))

        val ids = three.add(item(orders, "orders-db"), suggested, item(orders, "second"), item(orders, "SECOND"))

        assertNull(ids[0], "the asset has it, in another case")
        assertNull(ids[3], "an item before it said so")
        val listed = assertNotNull(references.listFor(orders.id, three.reach)).items.map { it.id }
        assertEquals(listOf(there, assertNotNull(ids[2])), listed)
        val added = assertNotNull(references.listFor(customers.id, three.reach)).items.single()
        assertEquals(ids[1], added.id)
        assertEquals("reads it", added.note)
        assertEquals(
            mapOf("suggestedBy" to "A key", "kind" to "USED_BY", "blueprint" to "resource", "identifier" to "customers"),
            three.admin.assetEvents(customers.id).first().params,
        )
        assertEquals(2, three.admin.assetEvents(orders.id).count { it.type == AssetEventType.REFERENCE_ADDED }, "none for what was there")
    }

    @Test
    fun `the limit counts what the call itself has added, names the item and leaves nothing of the call`() = testApplication {
        val three = three()
        val orders = three.table(three.changeable)
        val customers = three.table(three.changeable, "customers")
        repeat(MAX_TOADIE_REFERENCES_PER_ASSET - 1) { three.said(orders.id, "d$it") }

        val refused = assertFailsWith<ConflictException> {
            three.add(item(customers, "c"), item(orders, "d0"), item(orders, "the-50th"), item(orders, "the-51st"))
        }

        assertContains(refused.message.orEmpty(), "items[3]: ${orders.path} already has 50 references to Toadie")
        assertEquals(0L, countOf(customers))
        assertEquals(MAX_TOADIE_REFERENCES_PER_ASSET - 1L, countOf(orders))
        assertEquals(1, three.add(item(orders, "the-50th"), item(orders, "d0")).filterNotNull().size, "what is there needs no room")
    }

    @Test
    fun `an asset that takes no reference is named by its item`() = testApplication {
        val three = three()
        val orders = three.table(three.changeable)
        val total = three.table(three.changeable, "orders.total")

        val refused = assertFailsWith<BadRequestException> { three.add(item(orders, "orders"), item(total, "orders")) }

        assertContains(refused.message.orEmpty(), "items[1]: a column takes no reference to Toadie; say it of its table")
        val unfit = assertFailsWith<BadRequestException> { three.add(item(orders, "orders"), item(orders, "a b")) }
        assertContains(unfit.message.orEmpty(), "items[1]: identifier must not contain a space")
        assertEquals(0L, countOf(orders, total))
    }

    @Test
    fun `the assets are locked in the order of their ids, whatever the order of the items`() = testApplication {
        val three = three()
        val (first, second) = listOf(three.table(three.changeable), three.table(three.changeable, "customers")).sortedBy { it.id }
        val held = holdLocks("SELECT id FROM assets WHERE id = ${first.id} FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val adding = async(Dispatchers.IO) { three.add(item(second, "second"), item(first, "first")) }
                try {
                    awaitBlockedBy(held.pid)
                    // Fails at once if the writer that waits for the first has the second already.
                    ScheduledCopyDatabase.sql("SELECT id FROM assets WHERE id = ${second.id} FOR UPDATE NOWAIT")
                } finally {
                    held.release()
                }
                assertEquals(2, adding.await().filterNotNull().size)
            }
        } finally {
            held.release()
        }
    }

    @Test
    fun `however many are added, a publish is waited for once`() = testApplication {
        val three = three()
        readToadie()
        val names = (1..6).map { "e$it-$tag" }
        toadieSays(*names.map(::entity).toTypedArray())
        val orders = three.table(three.changeable)
        val publishing = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            val started = TimeSource.Monotonic.markNow()
            val ids = three.add(*names.map { item(orders, it) }.toTypedArray())
            assertTrue(started.elapsedNow() >= 4.seconds, "it waited: ${started.elapsedNow()}")
            assertTrue(started.elapsedNow() < 20.seconds, "once, not for each of the six: ${started.elapsedNow()}")
            assertTrue(ids.all { entityOf(assertNotNull(it)) != null }, "each by the copy as it could be seen")
        } finally {
            publishing.release()
        }
    }

    // --- A person's entry and an agent's ---------------------------------------------------------------------------------------

    @Test
    fun `an agent's entity must be in the copy, and a person's need not`() = testApplication {
        val three = three()
        readToadie()
        val orders = three.table(three.changeable)
        val stays = entity("stays-$tag")
        val leaves = entity("leaves-$tag")
        toadieSays(stays, leaves)
        toadieSays(stays)
        assertTrue(asked { toadieCopyCanBeAsked() })

        for (unknown in listOf("nobody-$tag", leaves.identifier)) {
            val refused = assertFailsWith<BadRequestException> { three.add(item(orders, stays.identifier), item(orders, unknown)) }
            val read = Instant.ofEpochMilli(asked { assertNotNull(toadieLastReadAt()) })
            assertEquals("items[1]: no entity resource/$unknown in Hypatia's copy of Toadie, read $read", refused.message)
        }
        assertEquals(0L, countOf(orders), "nothing of a refused call is stored")

        val known = assertNotNull(three.add(item(orders, stays.identifier.uppercase())).single())
        assertEquals(stays.id.toLong(), entityOf(known))
        for (unknown in listOf("nobody-$tag", leaves.identifier)) {
            val taken = references.create(orders.id, reference(unknown), three.adminId, three.reach)
            assertNull(entityOf(taken), "Toadie may be ahead of the copy")
        }
    }

    @Test
    fun `an agent that repeats what the asset has is not refused for an entity the copy lacks`() = testApplication {
        val three = three()
        readToadie()
        val orders = three.table(three.changeable)
        val there = entity("there-$tag")
        toadieSays(there)
        three.said(orders.id, "ahead-$tag")

        val ids = three.add(item(orders, "AHEAD-$tag"), item(orders, there.identifier))

        assertNull(ids[0], "a person said it before Toadie was read again")
        assertEquals(there.id.toLong(), entityOf(assertNotNull(ids[1])))
        val otherKind = assertFailsWith<BadRequestException> { three.add(item(orders, "ahead-$tag", usedBy)) }
        assertContains(otherKind.message.orEmpty(), "items[0]: no entity resource/ahead-$tag")
    }

    @Test
    fun `an agent's entity is looked for again where a held back reading is accepted meanwhile`() = testApplication {
        val three = three()
        readToadie()
        val orders = three.table(three.changeable)
        val there = entity("there-$tag")
        toadieSays(there)
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
        // As the publish of an accepted reading that takes longer than the share of the status row is waited for.
        val accepting = holdLocks(
            "SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE",
            "UPDATE toadie_status SET held_back = NULL WHERE id = 1",
            "LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE",
            url = ScheduledCopyDatabase.jdbcUrl,
        )
        try {
            coroutineScope {
                val adding = async(Dispatchers.IO) { three.add(item(orders, there.identifier)) }
                try {
                    awaitWaitingForReferences()
                    accepting.connection.commit()
                } finally {
                    accepting.release()
                }
                assertEquals(there.id.toLong(), entityOf(assertNotNull(adding.await().single())))
            }
        } finally {
            accepting.release()
        }
    }

    /** Returns once somebody waits for the lock on the references' table, with the first look at the copy behind them. */
    private suspend fun awaitWaitingForReferences() = withTimeout(20.seconds) {
        val waiting = "SELECT count(*) FROM pg_locks WHERE relation = 'asset_toadie_references'::regclass AND NOT granted"
        while (asked { SqlText(waiting).long() } == 0L) delay(25)
    }

    @Test
    fun `an agent's names are taken as they are while the copy cannot be asked`() = testApplication {
        val three = three()
        val orders = three.table(three.changeable)
        suspend fun taken(name: String) {
            assertEquals(false, asked { toadieCopyCanBeAsked() }, name)
            assertNull(entityOf(assertNotNull(three.add(item(orders, "$name-$tag")).single())), name)
        }
        taken("not-read")
        readToadie()
        taken("read-never-yet")
        toadieSays(entity("there-$tag"))
        assertTrue(asked { toadieCopyCanBeAsked() })
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
        taken("held-back")
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = NULL WHERE id = 1")
        app.attributes[ToadieConnectionServiceKey].saveForTest(enabled = false)
        taken("switched-off")
    }

    @Test
    fun `the same reference again is a person's 409 and nothing to do for an agent`() = testApplication {
        val three = three()
        readToadie()
        val orders = three.table(three.changeable)
        val before = entity("before-$tag")
        toadieSays(before)
        val id = three.said(orders.id, before.identifier)
        val renamed = ToadieEntity(before.id, before.blueprint, "after-$tag", before.title, emptyList(), emptyList())
        toadieSays(renamed)

        // By the entity: the names it was typed with are nobody's now.
        val refused = assertFailsWith<ConflictException> {
            references.create(orders.id, reference(renamed.identifier), three.adminId, three.reach)
        }
        assertEquals("This reference already exists", refused.message)
        assertEquals(listOf<UInt?>(null), three.add(item(orders, renamed.identifier, note = "Another note")))

        val kept = assertNotNull(references.listFor(orders.id, three.reach)).items.single()
        assertEquals(id, kept.id)
        assertNull(kept.note)
        assertEquals(1, three.admin.assetEvents(orders.id).count { it.type == AssetEventType.REFERENCE_ADDED })
    }

    @Test
    fun `an agent's note may not hide characters, which a person may paste`() = testApplication {
        val three = three()
        val orders = three.table(three.changeable)
        val note = "reads it\u200Bnightly"

        val refused = assertFailsWith<BadRequestException> { three.add(item(orders, "a"), item(orders, "b", note = note)) }

        assertContains(refused.message.orEmpty(), "items[1]: note must not contain the invisible character U+200B")
        assertEquals(0L, countOf(orders))
        val pasted = references.create(orders.id, reference("b", note = note), three.adminId, three.reach)
        assertEquals(note, references.read(pasted)?.note)
    }
}
