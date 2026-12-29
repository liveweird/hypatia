package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.OwnerList
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerTeamRequest
import ch.nokillswit.catalog.OwnerToadieTeam
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieTeamState
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The ties of owners to teams of Toadie through a publish, and the name a tied owner takes (`toadie/ToadieOwnerTies.kt`). The copy
 * and the connection are one for a whole database, so these tests have the schedule's own, empty it and take every tie off before
 * each of them, and give every entity an id and a name of its own.
 */
class ToadieOwnerTieTest {
    private val toadie = ChangingToadie()
    private lateinit var app: Application
    private val tag = freshName("ties")
    private val ids = AtomicInteger(Random.nextInt(1_000_000, 2_000_000_000))

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
        ScheduledCopyDatabase.sql(
            "UPDATE owners SET toadie_team_id = NULL, toadie_team_last_id = NULL, toadie_team_last_identifier = NULL, " +
                "toadie_team_last_title = NULL",
        )
    }

    private suspend fun ApplicationTestBuilder.readingToadie() {
        configureApp("postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl, "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl)
        application {
            attributes.put(ToadieSourceKey, toadie)
            app = this
        }
        startApplication()
        app.attributes[ToadieConnectionServiceKey].saveForTest()
        ScheduledCopyDatabase.postponeClock()
    }

    private suspend fun ApplicationTestBuilder.administrator(): HttpClient {
        val email = uniqueEmail("owner-ties")
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN, language = "en"),
        )
        return authedClient(email, "pw")
    }

    /** A team of these tests' own: its identifier and its title, which becomes an owner's name, carry [tag]. */
    private fun team(identifier: String, title: String = "$tag The $identifier") =
        ToadieEntity(ids.incrementAndGet().toUInt(), "_team", "$tag-$identifier", title, emptyList(), emptyList())

    private fun ToadieEntity.titled(title: String) = copy(title = "$tag $title")

    private suspend fun attempt(accept: ToadieProblem? = null): ToadieAttempt =
        checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true, accept = accept)

    private suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = attempt()
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    /** As a restored Toadie: the revision went back, and a person accepts the reading. */
    private suspend fun acceptedRestored(vararg entities: ToadieEntity) {
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
        toadie.says(entities.toList())
        val attempt = attempt(accept = ToadieProblem.REVISION_WENT_BACK)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    /** As another Toadie at another address: held first, then accepted. */
    private suspend fun acceptedOtherSource(vararg entities: ToadieEntity) {
        app.attributes[ToadieConnectionServiceKey].saveForTest(baseUrl = "https://$tag.example")
        ScheduledCopyDatabase.postponeClock()
        toadie.says(entities.toList())
        assertEquals(ToadieAttempt.Failed(ToadieProblem.SOURCE_IS_ANOTHER), attempt())
        val attempt = attempt(accept = ToadieProblem.SOURCE_IS_ANOTHER)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    private suspend fun HttpClient.addOwner(name: String = "Name of ${freshName("o")}"): OwnerResponse {
        val response = postJson("/api/v1/owners", OwnerRequest(freshName("o"), name))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private fun path(owner: UInt) = "/api/v1/owners/$owner/toadie-team"

    private suspend fun HttpClient.tied(owner: UInt, team: ToadieEntity) {
        val response = putJson(path(owner), OwnerTeamRequest(team.identifier))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.tiedOwner(team: ToadieEntity): UInt = addOwner().id.also { tied(it, team) }

    /** The owner, the same read by itself and in the list. */
    private suspend fun HttpClient.owner(id: UInt): OwnerResponse {
        val read: OwnerResponse = get("/api/v1/owners/$id").body()
        assertEquals(read, get("/api/v1/owners").body<OwnerList>().items.single { it.id == id })
        return read
    }

    private suspend fun HttpClient.teamOf(owner: UInt): OwnerToadieTeam? = owner(owner).toadieTeam

    private fun current(team: ToadieEntity, nameFollows: Boolean = true) =
        OwnerToadieTeam(team.identifier, team.title, ToadieTeamState.CURRENT, null, nameFollows)

    /** A set aside tie: the team it meant, by the names Hypatia knew. */
    private fun aside(team: ToadieEntity) = OwnerToadieTeam(team.identifier, team.title, ToadieTeamState.GONE, null, true)

    private fun asideInSql(owner: UInt, team: ToadieEntity) = ScheduledCopyDatabase.sql(
        "UPDATE owners SET toadie_team_id = NULL, toadie_team_last_id = ${team.id}, " +
            "toadie_team_last_identifier = '${team.identifier}', toadie_team_last_title = '${team.title}' WHERE id = $owner",
    )

    private suspend fun hold(vararg statements: String) = holdLocks(*statements, url = ScheduledCopyDatabase.jdbcUrl)

    private suspend fun awaitWaitingFor(holder: Int) = withContext(Dispatchers.IO) {
        withTimeout(20.seconds) {
            ScheduledCopyDatabase.connect().use { db ->
                while (count(db, "SELECT count(*) FROM pg_stat_activity WHERE $holder = ANY(pg_blocking_pids(pid))") == 0) {
                    delay(20.milliseconds)
                }
            }
        }
    }

    private fun count(db: java.sql.Connection, query: String): Int =
        db.createStatement().use { s -> s.executeQuery(query).use { it.next(); it.getInt(1) } }

    private fun count(query: String): Int = ScheduledCopyDatabase.connect().use { count(it, query) }

    /** Runs [publish] while [holder] holds what it holds, and commits that once the publish waits for it. */
    private suspend fun whileHeld(holder: LockHolder, meanwhile: () -> Unit = {}, publish: suspend () -> Unit) {
        try {
            coroutineScope {
                val published = async { publish() }
                awaitWaitingFor(holder.pid)
                meanwhile()
                withContext(Dispatchers.IO) { holder.connection.commit() }
                published.await()
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a team that is gone is kept for its owner, and reads as current again when it comes back`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val other = team("other")
        toadieSays(payments, other)
        val owner = admin.tiedOwner(payments)

        toadieSays(other)

        val gone = checkNotNull(admin.teamOf(owner))
        assertEquals(current(payments).copy(state = ToadieTeamState.GONE, goneSince = gone.goneSince), gone)
        checkNotNull(gone.goneSince)
        assertEquals(payments.title, admin.owner(owner).name)
        toadieSays(payments, other)
        assertEquals(current(payments), admin.teamOf(owner))
    }

    @Test
    fun `an accepted reading keeps a team with its id and identifier, else takes the identifier of one that was there`() =
        testApplication {
            readingToadie()
            val admin = administrator()
            val same = team("same")
            val moved = team("moved")
            val renamed = team("renamed")
            val gone = team("gone")
            toadieSays(same, moved, renamed, gone)
            val ofSame = admin.tiedOwner(same)
            val ofMoved = admin.tiedOwner(moved)
            val ofRenamed = admin.tiedOwner(renamed)
            val ofGone = admin.tiedOwner(gone)
            toadieSays(same, moved, renamed)

            val movedThere = team("moved", title = moved.title)
            val renamedThere = renamed.copy(identifier = "$tag-else")
            val goneThere = team("gone", title = gone.title)
            acceptedOtherSource(same, movedThere, renamedThere, goneThere)

            assertEquals(current(same), admin.teamOf(ofSame))
            assertEquals(current(movedThere), admin.teamOf(ofMoved))
            assertEquals(aside(renamed), admin.teamOf(ofRenamed))
            // It was gone before the reading, so its identifier says nothing: only its id and identifier together bring it back.
            assertEquals(aside(gone), admin.teamOf(ofGone))

            toadieSays(same, movedThere, goneThere, renamed, gone)

            assertEquals(current(renamed), admin.teamOf(ofRenamed))
            assertEquals(current(gone), admin.teamOf(ofGone))
        }

    @Test
    fun `after a revision that went back an id with other names is not taken`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val retail = team("retail")
        val billing = team("billing")
        toadieSays(payments, retail, billing)
        val ofPayments = admin.tiedOwner(payments)
        val ofBilling = admin.tiedOwner(billing)

        // The two ids are each other's, so both are somebody else's; billing has an id that nobody had.
        val billingThere = team("billing", title = billing.title)
        acceptedRestored(payments.copy(id = retail.id), retail.copy(id = payments.id), billingThere)

        assertEquals(aside(payments), admin.teamOf(ofPayments))
        assertEquals(current(billingThere), admin.teamOf(ofBilling))
    }

    @Test
    fun `another source may have the team under an id of another`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val retail = team("retail")
        toadieSays(payments, retail)
        val owner = admin.tiedOwner(payments)

        acceptedOtherSource(payments.copy(id = retail.id), retail.copy(id = payments.id))

        assertEquals(current(payments), admin.teamOf(owner))
        assertEquals(1, count("SELECT count(*) FROM owners WHERE id = $owner AND toadie_team_id = ${retail.id}"))
    }

    @Test
    fun `of two owners that would get one team the lower id gets it, and none where another has it`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val retail = team("retail")
        toadieSays(payments, retail)
        val lower = admin.addOwner().id
        val higher = admin.addOwner().id
        val late = admin.addOwner().id
        val holder = admin.tiedOwner(retail)
        asideInSql(higher, payments)
        asideInSql(lower, payments)
        asideInSql(late, retail)

        toadieSays(payments, retail)

        assertEquals(current(payments), admin.teamOf(lower))
        assertEquals(aside(payments), admin.teamOf(higher))
        assertEquals(current(retail), admin.teamOf(holder))
        assertEquals(aside(retail), admin.teamOf(late))
    }

    @Test
    fun `a team that another owner takes while the publish waits is left to it`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        toadieSays(payments)
        val aside = admin.addOwner().id
        val taker = admin.addOwner().id
        asideInSql(aside, payments)

        whileHeld(hold("UPDATE owners SET toadie_team_id = ${payments.id} WHERE id = $taker")) { toadieSays(payments) }

        assertEquals(current(payments, nameFollows = false).title, admin.teamOf(taker)?.title)
        assertEquals(aside(payments), admin.teamOf(aside))
    }

    @Test
    fun `a tie that is taken off while the publish waits stays off`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        toadieSays(payments)
        val owner = admin.tiedOwner(payments)

        // The publish has noted the tie by the time it waits.
        whileHeld(hold("UPDATE owners SET toadie_team_id = NULL WHERE id = $owner")) { acceptedOtherSource(payments) }

        assertNull(admin.teamOf(owner))
    }

    @Test
    fun `a tie that is replaced while the publish waits is not undone`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val retail = team("retail")
        toadieSays(payments, retail)
        val owner = admin.tiedOwner(payments)

        whileHeld(hold("UPDATE owners SET toadie_team_id = ${retail.id} WHERE id = $owner")) { acceptedOtherSource(payments, retail) }

        assertEquals(current(retail), admin.teamOf(owner))
    }

    @Test
    fun `an owner that is deleted while the publish waits gets no team`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        toadieSays(payments)
        val tied = admin.tiedOwner(payments)
        val setAside = admin.addOwner().id
        asideInSql(setAside, payments.copy(identifier = "$tag-nobody"))

        whileHeld(
            hold(
                "UPDATE owners SET marked_as_deleted = TRUE, toadie_team_id = NULL WHERE id = $tied",
                "UPDATE owners SET marked_as_deleted = TRUE, toadie_team_last_identifier = '${payments.identifier}', " +
                    "toadie_team_last_id = ${payments.id} WHERE id = $setAside",
            ),
        ) { acceptedOtherSource(payments) }

        assertEquals(0, count("SELECT count(*) FROM owners WHERE id IN ($tied, $setAside) AND toadie_team_id IS NOT NULL"))
    }

    @Test
    fun `a publish takes the status row, then the owners, then the references`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val store = ToadieEntity(ids.incrementAndGet().toUInt(), "resource", "$tag-store", "Store", emptyList(), emptyList())
        toadieSays(payments, store)
        val owner = admin.tiedOwner(payments)
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val reference = ToadieReferenceRequest(ToadieReferenceKind.SAME, "resource", store.identifier)
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/assets/${orders.id}/toadie-references", reference).status)

        // As whoever gives the owner to an asset shares it.
        whileHeld(
            hold("SELECT id FROM owners WHERE id = $owner FOR SHARE"),
            meanwhile = {
                val references = "SELECT count(*) FROM pg_locks WHERE relation = 'asset_toadie_references'::regclass " +
                    "AND mode = 'ShareRowExclusiveLock'"
                assertEquals(0, count(references), "the references are locked before the owners")
                assertEquals(1, count("SELECT count(*) FROM pg_locks WHERE relation = 'owners'::regclass " +
                    "AND mode = 'ShareRowExclusiveLock' AND granted"))
            },
        ) { acceptedOtherSource(payments, store) }

        assertEquals(current(payments), admin.teamOf(owner))
    }

    @Test
    fun `a tie made while a publish removes its team keeps the team for the owner`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments")
        val other = team("other")
        toadieSays(payments, other)
        val owner = admin.addOwner().id

        whileHeld(hold("UPDATE owners SET toadie_team_id = ${payments.id} WHERE id = $owner")) { toadieSays(other) }

        val team = checkNotNull(admin.teamOf(owner))
        assertEquals(payments.identifier to ToadieTeamState.GONE, team.identifier to team.state)
    }

    @Test
    fun `a tied owner takes the title of its team as its name, at once and after each reading`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments").titled("Payments")
        toadieSays(payments)
        val owner = admin.addOwner().id

        admin.tied(owner, payments)

        assertEquals(payments.title, admin.owner(owner).name)
        val renamed = payments.titled("Money")
        toadieSays(renamed)
        assertEquals(renamed.title, admin.owner(owner).name)
        assertEquals(current(renamed), admin.teamOf(owner))
        val shouted = renamed.copy(title = renamed.title.uppercase())
        toadieSays(shouted)
        assertEquals(shouted.title, admin.owner(owner).name)
        val spaced = shouted.copy(title = "  $tag spaced  ")
        toadieSays(spaced)
        assertEquals("$tag spaced", admin.owner(owner).name)
        assertEquals(true, admin.teamOf(owner)?.nameFollows)
    }

    @Test
    fun `a name that another owner has, or that is too long, leaves the name as it was, and is taken once it can be`() =
        testApplication {
            readingToadie()
            val admin = administrator()
            val payments = team("payments").titled("Payments")
            val retail = team("retail").titled("Retail")
            val blocker = admin.addOwner(payments.title.uppercase())
            toadieSays(payments, retail)
            val name = "Kept ${freshName("o")}"
            val owner = admin.addOwner(name).id

            admin.tied(owner, payments)

            assertEquals(name, admin.owner(owner).name)
            assertEquals(current(payments, nameFollows = false), admin.teamOf(owner))
            val long = payments.titled("l".repeat(101 - tag.length - 1))
            toadieSays(long, retail)
            assertEquals(name, admin.owner(owner).name)
            assertEquals(current(long, nameFollows = false), admin.teamOf(owner))
            toadieSays(payments, retail)
            assertEquals(name, admin.owner(owner).name)

            val renamed = OwnerRequest(blocker.key, "Moved ${blocker.key}")
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/owners/${blocker.id}", renamed).status)
            // Toadie says nothing new: an unchanged revision is enough.
            assertEquals(ToadieAttempt.Unchanged, attempt())

            assertEquals(payments.title, admin.owner(owner).name)
            assertEquals(current(payments), admin.teamOf(owner))
            val exact = payments.titled("e".repeat(100 - tag.length - 1))
            toadieSays(exact, retail)
            assertEquals(exact.title, admin.owner(owner).name)
        }

    /** The other owner's insert is not seen when the name is looked for: the unique index refuses the name afterwards. */
    @Test
    fun `a name taken at the same moment fails neither the publish nor the other names`() = testApplication {
        readingToadie()
        val admin = administrator()
        val first = team("first").titled("First")
        val second = team("second").titled("Second")
        toadieSays(first, second)
        val lower = admin.tiedOwner(first)
        val higher = admin.tiedOwner(second)
        val wanted = first.titled("Wanted")
        val other = second.titled("Other")
        // Holds the name step at the lower owner's row, after the publish has committed: a publish does not touch that row.
        val row = hold("SELECT id FROM owners WHERE id = $lower FOR SHARE")
        try {
            coroutineScope {
                val published = async { toadieSays(wanted, other) }
                awaitWaitingFor(row.pid)
                val taker = hold("INSERT INTO owners (key, name) VALUES ('$tag-taker', '${wanted.title}')")
                try {
                    row.release()
                    awaitWaitingFor(taker.pid)
                    withContext(Dispatchers.IO) { taker.connection.commit() }
                    published.await()
                } finally {
                    taker.release()
                }
            }
        } finally {
            row.release()
        }

        assertEquals(first.title, admin.owner(lower).name)
        assertEquals(other.title, admin.owner(higher).name)
    }

    @Test
    fun `a name taken at the same moment as a tie leaves the tie made and the name as it was`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments").titled("Payments")
        toadieSays(payments)
        val name = "Kept ${freshName("o")}"
        val owner = admin.addOwner(name).id

        whileHeld(hold("INSERT INTO owners (key, name) VALUES ('$tag-taker', '${payments.title}')")) {
            admin.tied(owner, payments)
        }

        assertEquals(name, admin.owner(owner).name)
        assertEquals(current(payments, nameFollows = false), admin.teamOf(owner))
    }

    @Test
    fun `while an owner is tied a PUT keeps its name and does not judge the one sent`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments").titled("Payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        admin.tied(owner.id, payments)
        suspend fun put(name: String, contact: String) =
            admin.putJson("/api/v1/owners/${owner.id}", OwnerRequest(owner.key, name, contact))

        for ((contact, name) in listOf("Typed by hand", "", "x".repeat(101), "two\nlines").withIndex()) {
            val response = put(name, "room $contact")
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
            val saved = admin.owner(owner.id)
            assertEquals(payments.title to "room $contact", saved.name to saved.contact)
        }
        // Everything else is judged.
        assertEquals(HttpStatusCode.BadRequest, put("x", "c".repeat(201)).status)

        asideInSql(owner.id, payments)
        assertEquals(HttpStatusCode.NoContent, put("Typed while set aside", "there").status)
        assertEquals(payments.title, admin.owner(owner.id).name)

        assertEquals(HttpStatusCode.NoContent, admin.delete(path(owner.id)).status)
        assertEquals(payments.title, admin.owner(owner.id).name)
        assertEquals(HttpStatusCode.BadRequest, put("", "there").status)
        assertEquals(HttpStatusCode.NoContent, put("Typed $tag", "there").status)
        assertEquals("Typed $tag", admin.owner(owner.id).name)
    }

    @Test
    fun `a name that another tied owner gives up is taken in the same reading, along a chain`() = testApplication {
        readingToadie()
        val admin = administrator()
        val teams = listOf("a", "b", "c").map { team(it).titled(it) }
        toadieSays(*teams.toTypedArray())
        // In id order, each waits for the name of the next one, so one pass over them moves only the last.
        val owners = teams.map { admin.tiedOwner(it) }
        val titles = listOf(teams[1].title, teams[2].title, "$tag d")

        toadieSays(*teams.zip(titles) { team, title -> team.copy(title = title) }.toTypedArray())

        assertEquals(titles, owners.map { admin.owner(it).name })
        assertEquals(listOf(true, true, true), owners.map { admin.teamOf(it)?.nameFollows })
    }

    @Test
    fun `two owners whose teams swapped titles keep their names, until one is untied, renamed and tied again`() = testApplication {
        readingToadie()
        val admin = administrator()
        val first = team("first").titled("First")
        val second = team("second").titled("Second")
        toadieSays(first, second)
        val one = admin.addOwner()
        admin.tied(one.id, first)
        val two = admin.tiedOwner(second)
        val swapped = listOf(first.copy(title = second.title), second.copy(title = first.title))

        toadieSays(*swapped.toTypedArray())

        assertEquals(listOf(first.title, second.title), listOf(one.id, two).map { admin.owner(it).name })
        assertEquals(listOf(false, false), listOf(one.id, two).map { admin.teamOf(it)?.nameFollows })

        assertEquals(HttpStatusCode.NoContent, admin.delete(path(one.id)).status)
        val renamed = OwnerRequest(one.key, "Meanwhile ${one.key}")
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/owners/${one.id}", renamed).status)
        admin.tied(one.id, swapped[0])
        assertEquals(ToadieAttempt.Unchanged, attempt())

        assertEquals(listOf(second.title, first.title), listOf(one.id, two).map { admin.owner(it).name })
        assertEquals(listOf(true, true), listOf(one.id, two).map { admin.teamOf(it)?.nameFollows })
    }

    @Test
    fun `one owner whose name cannot be written stops neither the publish nor the names after it, and no name is logged`() =
        testApplication {
            readingToadie()
            val admin = administrator()
            val first = team("first").titled("First")
            val second = team("second").titled("Second")
            toadieSays(first, second)
            val failing = admin.tiedOwner(first)
            val after = admin.tiedOwner(second)
            val wanted = first.titled("Secretive")
            val other = second.titled("Other")
            // A failure that no code expects, whose message holds the name.
            ScheduledCopyDatabase.sql(
                "CREATE OR REPLACE FUNCTION refuse_owner_name() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''refused %'', NEW.name; END'",
                "CREATE TRIGGER refuse_owner_name BEFORE UPDATE OF name ON owners FOR EACH ROW WHEN (OLD.id = $failing) " +
                    "EXECUTE FUNCTION refuse_owner_name()",
            )
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                toadieSays(wanted, other)

                assertEquals(first.title, admin.owner(failing).name)
                assertEquals(other.title, admin.owner(after).name)
                assertTrue(log.text().contains("did not take the name of its team of Toadie (ownerId=$failing"), log.text())
                val said = log.text()
                for (name in listOf(wanted.title, wanted.identifier, first.title)) assertFalse(name in said, "the log says $name")
            } finally {
                log.detach()
                ScheduledCopyDatabase.sql("DROP TRIGGER refuse_owner_name ON owners", "DROP FUNCTION refuse_owner_name()")
            }
        }

    @Test
    fun `each name taken is audited with the ids alone, after the tie that brought it`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("payments").titled("Payments")
        toadieSays(payments)
        val owner = admin.addOwner().id
        withAuditCapture { capture ->
            fun ofThisOwner() = capture.events.filter { it.hasKeyValue("ownerId", owner.toLong()) }
            fun named() = ofThisOwner().filter { it.message == "owner.name_followed" }

            admin.tied(owner, payments)

            assertEquals(listOf("owner.team_tied", "owner.name_followed"), ofThisOwner().map { it.message })
            val event = named().single()
            assertEquals(listOf("ownerId", "toadieTeamId"), event.keyValuePairs.filter { it.key != "callId" }.map { it.key })
            assertTrue(event.hasKeyValue("toadieTeamId", payments.id.toLong()))

            // Nothing changes, so nothing is said.
            admin.tied(owner, payments)
            toadieSays(payments)
            assertEquals(1, named().size)

            val renamed = payments.titled("Money")
            toadieSays(renamed)
            assertEquals(2, named().size)
            val values = capture.events.flatMap { e -> e.keyValuePairs.orEmpty().map { it.value.toString() } + e.formattedMessage }
            assertFalse(values.any { payments.title in it || renamed.title in it }, "a name in the audit trail")
        }
    }

}
