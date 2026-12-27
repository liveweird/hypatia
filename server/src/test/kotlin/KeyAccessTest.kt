package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.integration.AccessChange
import ch.nokillswit.integration.AccessOutcome
import ch.nokillswit.integration.IntegrationClientPrincipal
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.integration.IntegrationClientService.IntegrationClientDatabases
import ch.nokillswit.integration.IntegrationClientService.IntegrationClients
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.JoinedLists
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.integration.MAX_KEY_DATABASES
import ch.nokillswit.integration.joinNewDatabaseToKey
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What the service writes of a key's access: the two modes, the lists and the revision, the grant of a new database and the
 * removal of a deleted one, and the order in which these lock. Every race is held: a second connection takes a lock, the writers
 * are seen waiting behind it, and only then is it let go.
 */
class KeyAccessTest {
    private val service: IntegrationClientService get() = TestIntegrationClients.service

    /** What is stored of a key: its scope, the two modes, the revision and the list (database id to "may change"). */
    private data class Stored(
        val scope: String,
        val seesAll: Boolean,
        val changesAll: Boolean,
        val revision: Long,
        val rows: Map<UInt, Boolean>,
    )

    private fun all(scope: IntegrationScope = IntegrationScope.WRITE) = KeyAccess.toEverything(scope)

    /** Chosen databases to see; [changes] null is "everything it sees". */
    private fun chosen(sees: List<UInt>, changes: List<UInt>? = null, scope: IntegrationScope = IntegrationScope.WRITE) =
        KeyAccess(scope, seesAll = false, seesDatabaseIds = sees, changesAll = changes == null, changesDatabaseIds = changes.orEmpty())

    /** Sees every database and changes the chosen ones. */
    private fun changing(changes: List<UInt>, scope: IntegrationScope = IntegrationScope.WRITE) =
        KeyAccess(scope, seesAll = true, seesDatabaseIds = emptyList(), changesAll = false, changesDatabaseIds = changes)

    private suspend fun key(access: KeyAccess = all()): IntegrationClientService.IntegrationClientCreated {
        val owner = TestUsers.seed(uniqueEmail("key-access"), "pw")
        return service.create("key-access-${UUID.randomUUID()}", owner, access)
    }

    private suspend fun stored(clientId: UInt): Stored = suspendTransaction(service.database) {
        val rows = linkedMapOf<UInt, Boolean>()
        IntegrationClientDatabases.selectAll().where { IntegrationClientDatabases.clientId eq clientId }
            .collect { rows[it[IntegrationClientDatabases.databaseId].value] = it[IntegrationClientDatabases.mayChange] }
        val client = IntegrationClients.selectAll().where { IntegrationClients.id eq clientId }.single()
        Stored(
            scope = client[IntegrationClients.scope],
            seesAll = client[IntegrationClients.seesAll],
            changesAll = client[IntegrationClients.changesAll],
            revision = client[IntegrationClients.accessRevision],
            rows = rows,
        )
    }

    private suspend fun principal(apiKey: String): IntegrationClientPrincipal = assertNotNull(service.authenticate(apiKey))

    private suspend fun grant(clientId: UInt, databaseId: UInt): JoinedLists =
        suspendTransaction(service.database) { joinNewDatabaseToKey(clientId, databaseId) }

    private suspend fun HttpClient.deleteDatabase(id: UInt) =
        assertEquals(HttpStatusCode.NoContent, delete("/api/v1/databases/$id").status)

    private suspend fun ApplicationTestBuilder.databases(count: Int): Pair<HttpClient, List<UInt>> {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        return admin to List(count) { admin.addDatabase().id }.sorted()
    }

    private suspend fun LockHolder.run(vararg statements: String) = withContext(Dispatchers.IO) {
        statements.forEach { sql -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private suspend fun LockHolder.commit() = withContext(Dispatchers.IO) { connection.commit() }

    private suspend fun holdClient(clientId: UInt) = holdLocks("SELECT id FROM integration_clients WHERE id = $clientId FOR UPDATE")

    /** Holds what `removeLinksOfDatabase` takes next, so a delete of a database stops with the database's row held. */
    private suspend fun holdLinks() = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.asset_links'))")

    // --- what a change stores --------------------------------------------------------------------------------------------

    @Test
    fun `a change stores the modes and the list, tells before and after, and adds one to the revision`() = testApplication {
        val (_, ids) = databases(3)
        val (a, b, c) = ids
        val created = key()
        assertEquals(Stored("write", seesAll = true, changesAll = true, revision = 0, rows = emptyMap()), stored(created.id))

        // Out of order and repeated: each database is one row, and one entry of what is told.
        val wanted = chosen(listOf(b, a, b), listOf(a, a), IntegrationScope.TRUSTED)
        val after = chosen(listOf(a, b), listOf(a), IntegrationScope.TRUSTED)
        assertEquals(AccessChange(AccessOutcome.CHANGED, all(), after), service.setAccess(created.id, wanted, 0))
        val written = Stored("trusted", seesAll = false, changesAll = false, revision = 1, rows = mapOf(a to true, b to false))
        assertEquals(written, stored(created.id))

        val principal = principal(created.apiKey)
        assertEquals(IntegrationScope.TRUSTED, principal.scope)
        assertEquals(listOf(a, b), listOf(a, b, c).filter(principal.reach::sees))
        assertEquals(listOf(a), listOf(a, b, c).filter(principal.reach::changes))

        assertEquals(AccessChange(AccessOutcome.UNCHANGED, after, after), service.setAccess(created.id, wanted, 1))
        assertEquals(written, stored(created.id))

        // The scope alone is a change too.
        val lowered = after.copy(scope = IntegrationScope.READ)
        assertEquals(AccessChange(AccessOutcome.CHANGED, after, lowered), service.setAccess(created.id, lowered, 1))
        assertEquals(written.copy(scope = "read", revision = 2), stored(created.id))
        service.revoke(created.id)
    }

    @Test
    fun `may change is stored only under a chosen list of changes, at create and at every change`() = testApplication {
        val (_, ids) = databases(2)
        val (a, b) = ids
        val created = key(chosen(listOf(a, b)))
        assertEquals(mapOf(a to false, b to false), stored(created.id).rows)
        var revision = 0L
        suspend fun set(access: KeyAccess): Stored {
            assertEquals(AccessOutcome.CHANGED, service.setAccess(created.id, access, revision).outcome)
            revision++
            return stored(created.id)
        }

        assertEquals(mapOf(a to true, b to false), set(chosen(listOf(a, b), listOf(a))).rows)
        assertEquals(mapOf(a to false, b to false), set(chosen(listOf(a, b))).rows)
        val seeingAll = set(changing(listOf(b)))
        assertEquals(Stored("write", seesAll = true, changesAll = false, revision = revision, rows = mapOf(b to true)), seeingAll)
        assertEquals(emptyMap(), set(all()).rows)

        assertEquals(mapOf(a to true), stored(key(chosen(listOf(a), listOf(a))).id).rows)
        assertEquals(mapOf(a to true), stored(key(changing(listOf(a))).id).rows)
    }

    @Test
    fun `an emptied list stays chosen and reaches nothing`() = testApplication {
        val (_, ids) = databases(1)
        val created = key(chosen(ids, ids))
        assertEquals(AccessOutcome.CHANGED, service.setAccess(created.id, chosen(emptyList(), emptyList()), 0).outcome)
        assertEquals(Stored("write", seesAll = false, changesAll = false, revision = 1, rows = emptyMap()), stored(created.id))
        val reach = principal(created.apiKey).reach
        assertEquals(emptyList(), ids.filter(reach::sees))
        assertEquals(emptyList(), ids.filter(reach::changes))
    }

    // --- what is refused -------------------------------------------------------------------------------------------------

    @Test
    fun `an access that breaks a rule of its lists is a 400 and stores nothing`() = testApplication {
        val (_, ids) = databases(2)
        val (a, b) = ids
        val created = key()
        val tooMany = (1..MAX_KEY_DATABASES + 1).map { 2_000_000_000u + it.toUInt() }
        val broken = listOf(
            chosen(emptyList()).copy(seesAll = true, seesDatabaseIds = listOf(a)),
            chosen(listOf(a)).copy(changesAll = true, changesDatabaseIds = listOf(a)),
            chosen(listOf(a), listOf(b)),
            chosen(tooMany),
            changing(tooMany),
        )
        broken.forEach { access ->
            assertFailsWith<BadRequestException>("$access") { service.setAccess(created.id, access, 0) }
            assertFailsWith<BadRequestException>("$access") { key(access) }
        }
        assertEquals(Stored("write", seesAll = true, changesAll = true, revision = 0, rows = emptyMap()), stored(created.id))

        // The most a list may name, each counted once: it passes the cap and is judged by whether the databases are there.
        val most = tooMany.dropLast(1)
        val judged = service.setAccess(created.id, chosen(most + most), 0)
        assertEquals(AccessOutcome.UNKNOWN_DATABASE, judged.outcome)
        assertEquals(most, judged.unknownDatabaseIds)
    }

    /** Every database a change names is locked for it, so the cap is judged before one of them is waited for. */
    @Test
    fun `a list that is too long is refused before any database is waited for`() = testApplication {
        val (_, ids) = databases(1)
        val held = ids.single()
        val created = key()
        val tooMany = listOf(held) + (1..MAX_KEY_DATABASES).map { 2_000_000_000u + it.toUInt() }
        listOf(chosen(tooMany), changing(tooMany)).forEach { access ->
            val holder = holdLocks("SELECT id FROM databases WHERE id = $held FOR UPDATE")
            coroutineScope {
                val change = async(Dispatchers.IO) { runCatching { service.setAccess(created.id, access, 0) } }
                // The lock is let go before anything is judged: a change that did wait then ends, and the test fails and does not hang.
                val refused = try {
                    withContext(Dispatchers.IO) { withTimeoutOrNull(15_000) { change.await() } }
                } finally {
                    holder.release()
                }
                assertIs<BadRequestException>(assertNotNull(refused, "the change waited for a database").exceptionOrNull())
            }
        }
    }

    @Test
    fun `a database that is unknown or has left the catalog cannot be listed`() = testApplication {
        val (admin, ids) = databases(2)
        val (kept, gone) = ids
        admin.deleteDatabase(gone)
        val created = key()
        val unknown = 2_000_000_000u
        listOf(chosen(listOf(kept, gone, unknown)), changing(listOf(kept, gone, unknown))).forEach { access ->
            val refused = AccessChange(AccessOutcome.UNKNOWN_DATABASE, unknownDatabaseIds = listOf(gone, unknown))
            assertEquals(refused, service.setAccess(created.id, access, 0))
        }
        assertEquals(Stored("write", seesAll = true, changesAll = true, revision = 0, rows = emptyMap()), stored(created.id))

        val name = "key-access-${UUID.randomUUID()}"
        val owner = TestUsers.seed(uniqueEmail("key-access"), "pw")
        assertFailsWith<BadRequestException> { service.create(name, owner, chosen(listOf(kept, gone))) }
        val made = suspendTransaction(service.database) {
            SqlText("SELECT id FROM integration_clients WHERE name = ").bind(name).rows { it.id("id") }
        }
        assertEquals(emptyList(), made)
    }

    @Test
    fun `a client that is missing, revoked or changed since it was read is told so before its lists are judged`() = testApplication {
        val (_, ids) = databases(1)
        val broken = chosen(emptyList(), ids)
        assertEquals(AccessChange(AccessOutcome.NOT_FOUND), service.setAccess(2_000_000_000u, broken, 0))

        val changed = key()
        assertEquals(AccessOutcome.CHANGED, service.setAccess(changed.id, chosen(ids), 0).outcome)
        val before = stored(changed.id)
        assertEquals(AccessChange(AccessOutcome.STALE_REVISION), service.setAccess(changed.id, broken, 0))
        assertEquals(before, stored(changed.id))

        service.revoke(changed.id)
        assertEquals(AccessChange(AccessOutcome.REVOKED), service.setAccess(changed.id, broken, 0))
        assertEquals(AccessChange(AccessOutcome.REVOKED), service.setAccess(changed.id, all(), 1))
        assertEquals(before, stored(changed.id))
    }

    // --- a database that leaves, and one that a key makes ----------------------------------------------------------------

    @Test
    fun `deleting a database takes it off every list and nothing else`() = testApplication {
        val (admin, ids) = databases(2)
        val (gone, kept) = ids
        val both = key(chosen(ids, ids))
        val only = key(chosen(listOf(gone)))
        val changer = key(changing(ids))
        val before = listOf(both, only, changer).map { stored(it.id) }

        admin.deleteDatabase(gone)

        assertEquals(before[0].copy(rows = mapOf(kept to true)), stored(both.id))
        // The list lost its only database and stays a chosen one.
        assertEquals(before[1].copy(rows = emptyMap()), stored(only.id))
        assertEquals(before[2].copy(rows = mapOf(kept to true)), stored(changer.id))
        val reach = principal(only.apiKey).reach
        assertEquals(emptyList(), ids.filter(reach::sees))
    }

    @Test
    fun `a database a key makes joins its chosen lists only`() = testApplication {
        val (_, ids) = databases(1)
        val new = ids.single()
        suspend fun joins(access: KeyAccess, joined: JoinedLists, rows: Map<UInt, Boolean>) {
            val created = key(access)
            assertEquals(joined, grant(created.id, new), "$access")
            val after = stored(created.id)
            assertEquals(rows, after.rows, "$access")
            assertEquals(if (joined.sees || joined.changes) 1 else 0, after.revision, "$access")
            assertEquals(access.seesAll to access.changesAll, after.seesAll to after.changesAll, "$access")
        }
        joins(all(), JoinedLists(sees = false, changes = false), emptyMap())
        joins(chosen(emptyList()), JoinedLists(sees = true, changes = false), mapOf(new to false))
        joins(chosen(emptyList(), emptyList()), JoinedLists(sees = true, changes = true), mapOf(new to true))
        joins(changing(emptyList()), JoinedLists(sees = false, changes = true), mapOf(new to true))
    }

    @Test
    fun `a full list takes no further database, and one short of full does`() = testApplication {
        val (_, ids) = databases(1)
        val new = ids.single()
        val owner = TestUsers.seed(uniqueEmail("key-access-full"), "pw")
        // Rows for the list to point at, left out of the catalog so that no other test meets them.
        val fillers = suspendTransaction(service.database) {
            SqlText("INSERT INTO databases (name, engine, created_by, created_at, marked_as_deleted) SELECT ")
                .bind("full-${UUID.randomUUID()}-").sql(" || n, 'OTHER', ").bind(owner)
                .sql(", 0, TRUE FROM generate_series(1, $MAX_KEY_DATABASES) n RETURNING id")
                .rows { it.id("id") }
        }
        val seeing = key(chosen(emptyList()))
        val changer = key(changing(emptyList()))
        try {
            suspendTransaction(service.database) {
                listOf(seeing.id to false, changer.id to true).forEach { (client, mayChange) ->
                    SqlText("INSERT INTO integration_client_databases (client_id, database_id, may_change) SELECT ").bind(client)
                        .sql(", id, ").bind(mayChange).sql(" FROM databases WHERE id = ").bindAnyId(fillers).execute()
                }
            }
            listOf(seeing.id, changer.id).forEach { client ->
                val before = stored(client)
                assertFailsWith<ConflictException> { grant(client, new) }
                assertEquals(before, stored(client))
                suspendTransaction(service.database) {
                    SqlText("DELETE FROM integration_client_databases WHERE client_id = ").bind(client)
                        .sql(" AND database_id = ").bind(fillers.first()).execute()
                }
                grant(client, new)
                assertEquals(MAX_KEY_DATABASES, stored(client).rows.size)
            }
        } finally {
            suspendTransaction(service.database) {
                SqlText("DELETE FROM integration_client_databases WHERE database_id = ").bindAnyId(fillers).execute()
                SqlText("DELETE FROM databases WHERE id = ").bindAnyId(fillers).execute()
            }
        }
    }

    // --- the locks -------------------------------------------------------------------------------------------------------

    @Test
    fun `a change waits for the delete of a database it names, and is then told it is gone`() = testApplication {
        val (admin, ids) = databases(1)
        val database = ids.single()
        val created = key()
        val holder = holdLinks()
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.deleteDatabase(database) }
                val change = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(database)), 0) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    waiting
                } finally {
                    holder.release()
                }
                deleting.await()
                assertEquals(
                    AccessChange(AccessOutcome.UNKNOWN_DATABASE, unknownDatabaseIds = listOf(database)),
                    change.await(),
                )
            }
            assertEquals(Stored("write", seesAll = true, changesAll = true, revision = 0, rows = emptyMap()), stored(created.id))
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a change waits for the delete of a database it takes off, and the key signs in meanwhile`() = testApplication {
        val (admin, ids) = databases(2)
        val (old, new) = ids
        val created = key(chosen(listOf(old)))
        val holder = holdLinks()
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.deleteDatabase(old) }
                val change = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(new)), 0) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    // The change waits for the database and does not hold the client's row, which this sign-in updates.
                    val signedIn = withContext(Dispatchers.IO) { withTimeout(15_000) { principal(created.apiKey) } }
                    assertEquals(listOf(old), ids.filter(signedIn.reach::sees))
                    waiting
                } finally {
                    holder.release()
                }
                deleting.await()
                // What it replaced is what the delete had left.
                assertEquals(
                    AccessChange(AccessOutcome.CHANGED, chosen(emptyList()), chosen(listOf(new))),
                    change.await(),
                )
            }
            assertEquals(mapOf(new to false), stored(created.id).rows)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a delete waits for a change that names its database, and then takes it off the list`() = testApplication {
        val (admin, ids) = databases(2)
        val (gone, kept) = ids
        val created = key()
        val holder = holdClient(created.id)
        try {
            coroutineScope {
                val change = async(Dispatchers.IO) { service.setAccess(created.id, chosen(ids), 0) }
                val deleting = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { admin.deleteDatabase(gone) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    waiting
                } finally {
                    holder.release()
                }
                assertEquals(AccessOutcome.CHANGED, change.await().outcome)
                deleting.await()
            }
            val after = stored(created.id)
            assertEquals(Stored("write", seesAll = false, changesAll = true, revision = 1, rows = mapOf(kept to false)), after)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a change that comes after a new database was granted is stale`() = testApplication {
        val (_, ids) = databases(2)
        val (listed, new) = ids
        val created = key(chosen(listOf(listed), listOf(listed)))
        val holder = holdClient(created.id)
        try {
            coroutineScope {
                val granting = async(Dispatchers.IO) { grant(created.id, new) }
                val change = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(listed)), 0) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    waiting
                } finally {
                    holder.release()
                }
                assertEquals(JoinedLists(sees = true, changes = true), granting.await())
                assertEquals(AccessChange(AccessOutcome.STALE_REVISION), change.await())
            }
            val after = stored(created.id)
            assertEquals(mapOf(listed to true, new to true), after.rows)
            assertEquals(1, after.revision)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a grant that comes after a change reads the modes the change made`() = testApplication {
        val (_, ids) = databases(2)
        val (listed, new) = ids
        val created = key()
        val holder = holdClient(created.id)
        try {
            coroutineScope {
                val change = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(listed)), 0) }
                val granting = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { grant(created.id, new) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    waiting
                } finally {
                    holder.release()
                }
                assertEquals(AccessOutcome.CHANGED, change.await().outcome)
                assertEquals(JoinedLists(sees = true, changes = false), granting.await())
            }
            val after = stored(created.id)
            assertEquals(mapOf(listed to false, new to false), after.rows)
            assertEquals(2, after.revision)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `of two changes made from one revision the second is stale`() = testApplication {
        val (_, ids) = databases(2)
        val (first, second) = ids
        val created = key()
        val holder = holdClient(created.id)
        try {
            coroutineScope {
                val one = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(first)), 0) }
                val two = try {
                    awaitBlockedBy(holder.pid)
                    val waiting = async(Dispatchers.IO) { service.setAccess(created.id, chosen(listOf(second)), 0) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    waiting
                } finally {
                    holder.release()
                }
                assertEquals(AccessOutcome.CHANGED, one.await().outcome)
                assertEquals(AccessOutcome.STALE_REVISION, two.await().outcome)
            }
            assertEquals(mapOf(first to false), stored(created.id).rows)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a change waits for a revoke and is then refused`() = testApplication {
        usePostgresTestcontainer()
        val created = key()
        val holder = holdLocks("UPDATE integration_clients SET revoked_at = 1 WHERE id = ${created.id}")
        try {
            coroutineScope {
                val change = async(Dispatchers.IO) { service.setAccess(created.id, chosen(emptyList()), 0) }
                try {
                    awaitBlockedBy(holder.pid)
                    holder.commit()
                } finally {
                    holder.release()
                }
                assertEquals(AccessChange(AccessOutcome.REVOKED), change.await())
            }
            assertEquals(Stored("write", seesAll = true, changesAll = true, revision = 0, rows = emptyMap()), stored(created.id))
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a sign-in that waits for a change of the key reaches what the change made`() = testApplication {
        val (_, ids) = databases(3)
        val (a, b, c) = ids
        val created = key()
        val holder = holdClient(created.id)
        try {
            holder.run(
                "UPDATE integration_clients SET sees_all = FALSE, changes_all = FALSE, scope = 'trusted' WHERE id = ${created.id}",
                "INSERT INTO integration_client_databases (client_id, database_id, may_change) VALUES " +
                    "(${created.id}, $a, FALSE), (${created.id}, $b, TRUE)",
            )
            coroutineScope {
                val signIn = async(Dispatchers.IO) { principal(created.apiKey) }
                try {
                    awaitBlockedBy(holder.pid)
                    holder.commit()
                } finally {
                    holder.release()
                }
                val principal = signIn.await()
                assertEquals(IntegrationScope.TRUSTED, principal.scope)
                assertEquals(listOf(a, b), listOf(a, b, c).filter(principal.reach::sees))
                assertEquals(listOf(b), listOf(a, b, c).filter(principal.reach::changes))
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a suggestion of the key that is being written holds up neither a change nor a sign-in`() = testApplication {
        val (_, ids) = databases(1)
        val created = key()
        // What the foreign key of a new suggestion takes, held until its transaction ends.
        val holder = holdLocks("SELECT id FROM integration_clients WHERE id = ${created.id} FOR KEY SHARE")
        try {
            withContext(Dispatchers.IO) {
                withTimeout(15_000) {
                    assertEquals(AccessOutcome.CHANGED, service.setAccess(created.id, chosen(ids), 0).outcome)
                    assertEquals(ids, ids.filter(principal(created.apiKey).reach::sees))
                }
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a sign-in that waits for a revoke gets nothing`() = testApplication {
        usePostgresTestcontainer()
        val created = key()
        val holder = holdLocks("UPDATE integration_clients SET revoked_at = 1 WHERE id = ${created.id}")
        try {
            coroutineScope {
                val signIn = async(Dispatchers.IO) { service.authenticate(created.apiKey) }
                try {
                    awaitBlockedBy(holder.pid)
                    holder.commit()
                } finally {
                    holder.release()
                }
                assertNull(signIn.await())
            }
        } finally {
            holder.release()
        }
    }
}
