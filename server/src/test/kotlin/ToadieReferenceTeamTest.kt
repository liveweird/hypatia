package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerTeamRequest
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.catalog.ToadieReferenceTeam
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The teams that a reference says its entity names, each with the owner tied to it (`catalog/ToadieReferenceTeams.kt`). The copy and
 * the connection are one for a whole database, so these tests have the schedule's own, empty it and take every tie off before each of
 * them, and give every entity an id and a name of its own.
 */
class ToadieReferenceTeamTest {
    private val toadie = ChangingToadie()
    private lateinit var app: Application
    private val tag = freshName("teams")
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
        val email = uniqueEmail("reference-teams")
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN, language = "en"),
        )
        return authedClient(email, "pw")
    }

    private fun team(identifier: String, title: String = "$tag The $identifier") =
        ToadieEntity(ids.incrementAndGet().toUInt(), "_team", "$tag-$identifier", title, emptyList(), emptyList())

    /** A resource of these tests' own that names [teams], whether or not Toadie has an entity for them. */
    private fun store(vararg teams: ToadieEntity, identifier: String = "store") = ToadieEntity(
        ids.incrementAndGet().toUInt(), "resource", "$tag-$identifier", "", teams.map { it.identifier }, emptyList(),
    )

    private suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    /** An owner tied to [team], as the references say it. */
    private suspend fun HttpClient.ownerOf(team: ToadieEntity): OwnerRef {
        val response = postJson("/api/v1/owners", OwnerRequest(freshName("o"), "Name of ${freshName("o")}", "#squad"))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val owner: OwnerResponse = response.body()
        val tie = putJson("/api/v1/owners/${owner.id}/toadie-team", OwnerTeamRequest(team.identifier))
        assertEquals(HttpStatusCode.NoContent, tie.status, tie.bodyAsText())
        // Tied, it takes the team's title as its name.
        val tied: OwnerResponse = get("/api/v1/owners/${owner.id}").body()
        return OwnerRef(tied.id, tied.key, tied.name, tied.contact)
    }

    /** A team that Toadie has, as a reference says it. */
    private fun said(team: ToadieEntity, owner: OwnerRef? = null) =
        ToadieReferenceTeam(team.identifier, team.title.ifEmpty { null }, owner, inToadie = true)

    /** A team that an entity names and Toadie does not have. */
    private fun missing(team: ToadieEntity) = ToadieReferenceTeam(team.identifier, null, null, inToadie = false)

    private suspend fun HttpClient.say(
        asset: UInt,
        entity: ToadieEntity,
        kind: ToadieReferenceKind = ToadieReferenceKind.SAME,
    ): ToadieReferenceResponse {
        val request = ToadieReferenceRequest(kind, entity.blueprint, entity.identifier)
        val response = postJson("/api/v1/assets/$asset/toadie-references", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.references(asset: UInt): List<ToadieReferenceResponse> {
        val response = get("/api/v1/assets/$asset/toadie-references")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<ToadieReferenceList>().items
    }

    /** The database, and a table in it. */
    private suspend fun HttpClient.shop(): Pair<UInt, UInt> {
        val db = shopDatabase()
        return assetAt(db.id, db.name).id to assetAt(db.id, "${db.name}.public.orders").id
    }

    @Test
    fun `a same as says the team its entity names with the owner tied to it, also above and to a create and a read by id`() =
        testApplication {
            readingToadie()
            val admin = administrator()
            val (root, table) = admin.shop()
            val squad = team("payments")
            val entity = store(squad)
            toadieSays(squad, entity)
            val owner = admin.ownerOf(squad)
            val expected = listOf(said(squad, owner))

            val created = admin.say(root, entity)

            assertEquals(expected, created.teams)
            assertEquals(expected, admin.references(root).single().teams)
            val below = admin.references(table).single()
            assertEquals(true, below.inherited)
            assertEquals(expected, below.teams)
            assertEquals(expected, admin.get("/api/v1/toadie-references/${created.id}").body<ToadieReferenceResponse>().teams)
        }

    @Test
    fun `several teams are all said, by title, else identifier, without case`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        // Titles that start before and after what the untitled one's identifier starts with, whatever the collation.
        val last = team("a", "zulu $tag")
        val first = team("b", "Alpha $tag")
        val untitled = team("c", "")
        val entity = store(last, first, untitled)
        toadieSays(last, first, untitled, entity)
        val owner = admin.ownerOf(last)

        admin.say(table, entity)

        assertEquals(listOf(said(first), said(untitled), said(last).copy(owner = owner)), admin.references(table).single().teams)
    }

    @Test
    fun `two references of one asset say each the team of its own entity`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val payments = team("payments")
        val retail = team("retail")
        val one = store(payments, identifier = "one")
        val two = store(retail, identifier = "two")
        toadieSays(payments, retail, one, two)

        val first = admin.say(table, one)
        val second = admin.say(table, two)

        assertEquals(
            mapOf(first.id to listOf(said(payments)), second.id to listOf(said(retail))),
            admin.references(table).associate { it.id to it.teams },
        )
    }

    @Test
    fun `a team tied to no owner has none, also one that Toadie has no team entity of`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val known = team("known")
        val ghost = team("ghost")
        val entity = store(known, ghost)
        toadieSays(known, entity)

        admin.say(table, entity)

        val teams = admin.references(table).single().teams
        assertEquals(setOf(missing(ghost), said(known)), teams.toSet())
    }

    @Test
    fun `a team whose team entity has left Toadie is not in it, and the owner tied to it does not count`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val leaving = team("leaving")
        val entity = store(leaving)
        toadieSays(leaving, entity)
        val owner = admin.ownerOf(leaving)
        admin.say(table, entity)
        assertEquals(listOf(said(leaving, owner)), admin.references(table).single().teams)

        toadieSays(entity)

        assertEquals(listOf(missing(leaving)), admin.references(table).single().teams)
    }

    @Test
    fun `a used by says no team`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val squad = team("payments")
        val entity = store(squad)
        toadieSays(squad, entity)

        admin.say(table, entity, ToadieReferenceKind.USED_BY)

        assertEquals(emptyList(), admin.references(table).single().teams)
    }

    @Test
    fun `a reference whose entity is gone says no team`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val squad = team("payments")
        val entity = store(squad)
        toadieSays(squad, entity)
        admin.say(table, entity)

        toadieSays(squad)

        val reference = admin.references(table).single()
        assertEquals(ToadieState.GONE, reference.toadieState)
        assertEquals(emptyList(), reference.teams)
    }

    @Test
    fun `no team is said where Toadie is not read`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val squad = team("payments")
        val entity = store(squad)
        toadieSays(squad, entity)
        admin.say(table, entity)

        app.attributes[ToadieConnectionServiceKey].saveForTest(apiKey = null, enabled = false)

        val reference = admin.references(table).single()
        assertEquals(ToadieState.NOT_READ, reference.toadieState)
        assertEquals(emptyList(), reference.teams)
    }

    @Test
    fun `a reference that no reading has given its entity yet says no team, though it reads as current`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val squad = team("payments")
        val entity = store(squad)
        toadieSays(squad, entity)
        admin.say(table, entity)

        ScheduledCopyDatabase.sql("UPDATE asset_toadie_references SET toadie_id = NULL, created_at = 0")

        val reference = admin.references(table).single()
        assertEquals(ToadieState.CURRENT, reference.toadieState)
        assertEquals(emptyList(), reference.teams)
    }

    @Test
    fun `at most 10 teams are said`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        val teams = (0..11).map { team("t${it.toString().padStart(2, '0')}") }
        val entity = store(*teams.shuffled().toTypedArray())
        toadieSays(*teams.toTypedArray(), entity)

        admin.say(table, entity)

        assertEquals(teams.take(10).map { said(it) }, admin.references(table).single().teams)
    }

    @Test
    fun `a team is the team entity of exactly its identifier that is still there, the lowest id of two`() = testApplication {
        readingToadie()
        val admin = administrator()
        val (_, table) = admin.shop()
        // Made first, so that it has the lowest id: only the exact comparison keeps it out.
        val otherwiseSpelled = team("PAYMENTS", "$tag Another spelling")
        val lower = team("payments", "$tag Lower id")
        val higher = team("payments", "$tag Higher id")
        val entity = store(lower)
        toadieSays(lower, higher, otherwiseSpelled, entity)
        val owner = admin.ownerOf(lower)
        // The tie names an identifier, so which of the two it took is set here.
        ScheduledCopyDatabase.sql("UPDATE owners SET toadie_team_id = ${higher.id} WHERE id = ${owner.id}")
        admin.say(table, entity)

        assertEquals(listOf(said(lower)), admin.references(table).single().teams)

        toadieSays(higher, otherwiseSpelled, entity)

        // The reading has also given the owner the title of its team as the name.
        val renamed: OwnerResponse = admin.get("/api/v1/owners/${owner.id}").body()
        assertEquals(listOf(said(higher, owner.copy(name = renamed.name))), admin.references(table).single().teams)
    }
}
