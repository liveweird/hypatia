package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerTeamRequest
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Toadie whose teams give owners, for the tests of ownership. The copy and the connection are one for a whole database, so whoever
 * uses it works in the schedule's own, empties it before each test (`ScheduledCopyDatabase.emptyCopy`) and creates its users there:
 * the shared test clients are of another database. Every entity has an id of its own, every name the [tag].
 */
internal class ToadieOwnerFixture {
    private val toadie = ChangingToadie()
    private val ids = AtomicInteger(Random.nextInt(1_000_000, 2_000_000_000))
    val tag = freshName("own").replace("-", "")
    lateinit var app: Application
        private set

    /** Starts the application over the schedule's database, with the connection to Toadie switched on. */
    suspend fun ApplicationTestBuilder.readingToadie(vararg extra: Pair<String, String>) {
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

    fun connections() = app.attributes[ToadieConnectionServiceKey]

    suspend fun ApplicationTestBuilder.administratorAndId(): Pair<HttpClient, UInt> {
        val email = uniqueEmail("toadie-owner")
        val id = UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN, language = "en"),
        )
        return authedClient(email, "pw") to id
    }

    suspend fun ApplicationTestBuilder.administrator() = administratorAndId().first

    /** A `_team` entity, named [name] and the tag. */
    fun team(name: String) = ToadieEntity(ids.incrementAndGet().toUInt(), "_team", "$name-$tag", "The $name", emptyList(), emptyList())

    /** An entity that Toadie says [teams] answer for. */
    fun entity(name: String, vararg teams: ToadieEntity, blueprint: String = "resource") = ToadieEntity(
        ids.incrementAndGet().toUInt(), blueprint, "$name-$tag", "", teams.map { it.identifier }, emptyList(),
    )

    suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    /** As a restored Toadie: its revision went back, and a person accepts the reading. */
    suspend fun toadieRestored(vararg entities: ToadieEntity) {
        hold("REVISION_WENT_BACK")
        toadie.says(entities.toList())
        accept(ToadieProblem.REVISION_WENT_BACK)
    }

    /** As another Toadie at another address: held first, then accepted. */
    suspend fun anotherToadie(vararg entities: ToadieEntity) {
        connections().saveForTest(baseUrl = "https://$tag.example")
        ScheduledCopyDatabase.postponeClock()
        toadie.says(entities.toList())
        val held = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertEquals(ToadieAttempt.Failed(ToadieProblem.SOURCE_IS_ANOTHER), held)
        accept(ToadieProblem.SOURCE_IS_ANOTHER)
    }

    private suspend fun accept(hold: ToadieProblem) {
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true, accept = hold)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    /** A new owner that is tied to [team], which must be in the copy. */
    suspend fun HttpClient.tiedOwner(team: ToadieEntity): OwnerResponse {
        val owner = createOwner()
        val response = putJson("/api/v1/owners/${owner.id}/toadie-team", OwnerTeamRequest(team.identifier))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
        return owner
    }

    suspend fun HttpClient.say(
        asset: UInt,
        entity: ToadieEntity,
        kind: ToadieReferenceKind = ToadieReferenceKind.SAME,
    ): ToadieReferenceResponse {
        val request = ToadieReferenceRequest(kind, entity.blueprint, entity.identifier)
        val response = postJson("/api/v1/assets/$asset/toadie-references", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    suspend fun HttpClient.unsay(reference: UInt) {
        val response = delete("/api/v1/toadie-references/$reference")
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    /**
     * A key made by the user [userId] on this application, which the shared test keys are not of; `integration.enabled` must be among
     * what [readingToadie] was given.
     */
    suspend fun ApplicationTestBuilder.agent(userId: UInt, access: KeyAccess = KeyAccess.toEverything(IntegrationScope.WRITE)): McpAgent {
        val name = "agent-$tag-${ids.incrementAndGet()}"
        val created = app.attributes[IntegrationClientServiceKey].create(name, userId, access)
        return McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId)
    }

    /** The paths of the assets of one kind of a database that the list gives for [filter]. */
    suspend fun HttpClient.listed(databaseId: UInt, kind: AssetKind, filter: String): Set<String> {
        val response = get("/api/v1/assets?kind=$kind&databaseId=$databaseId&pageSize=100&$filter")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<AssetPage>().items.map { it.path }.toSet()
    }

    /** The paths of the assets of one kind of the database called [database] that a query finds for [condition] over `x`. */
    suspend fun HttpClient.asked(database: String, kind: AssetKind, condition: String): Set<String> {
        val label = kind.name.lowercase().replaceFirstChar { it.uppercase() }
        val scope = if (kind == AssetKind.DATABASE) "x.name = '$database'" else "x.database = '$database'"
        return queryPage("MATCH (x:$label) WHERE $scope AND $condition RETURN x").items.map { it.path }.toSet()
    }
}
