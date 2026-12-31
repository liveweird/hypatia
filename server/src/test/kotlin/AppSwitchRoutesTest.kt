package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchList
import ch.nokillswit.switches.AppSwitchRequest
import ch.nokillswit.switches.AppSwitchState
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private const val SWITCHES_PATH = "/api/v1/switches"

private suspend fun ApplicationTestBuilder.startedOverSwitchDatabase() {
    configureApp("postgres.jdbcUrl" to AppSwitchDatabase.jdbcUrl, "postgres.r2dbcUrl" to AppSwitchDatabase.r2dbcUrl)
    startApplication()
}

private suspend fun ApplicationTestBuilder.switchSignedIn(name: String, role: UserRole = UserRole.ADMIN): HttpClient {
    val email = uniqueEmail("switch-routes")
    UserService(AppSwitchDatabase.database).create(
        User(name = name, email = email, passwordHash = hashPassword("pw", cost = 4), role = role),
    )
    return authedClient(email, "pw")
}

private suspend fun HttpClient.state(switch: AppSwitch): AppSwitchState =
    get(SWITCHES_PATH).body<AppSwitchList>().items.single { it.name == switch }

private suspend fun HttpClient.turn(switch: AppSwitch, enabled: Boolean): HttpResponse =
    putJson("$SWITCHES_PATH/${switch.name}", AppSwitchRequest(enabled))

private suspend fun HttpClient.sendRaw(name: String, body: String): HttpResponse =
    put("$SWITCHES_PATH/$name") { contentType(ContentType.Application.Json); setBody(body) }

private fun LogCapture.changes() = events.filter { it.message == "settings.switch_changed" }

/** The routes of the switches (`switches/AppSwitchRoutes.kt`). */
class AppSwitchRoutesTest {
    @BeforeTest
    fun newInstallation() {
        AppSwitchDatabase.reset()
    }

    @Test
    fun `only an administrator may see or turn a switch, whatever is sent`() = testApplication {
        startedOverSwitchDatabase()
        val person = switchSignedIn("Sam", UserRole.USER)
        val anonymous = jsonClient()
        val before = AppSwitchDatabase.versions()

        assertEquals(HttpStatusCode.Forbidden, person.get(SWITCHES_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(SWITCHES_PATH).status)
        withAuditCapture { audit ->
            for (name in listOf("AGENT_ACCESS", "TELEMETRY", "NO_SUCH_SWITCH")) {
                for (body in listOf("{", "{}", """{"enabled":true}""", """{"enabled":false}""")) {
                    assertEquals(HttpStatusCode.Forbidden, person.sendRaw(name, body).status, "$name $body")
                    assertEquals(HttpStatusCode.Unauthorized, anonymous.sendRaw(name, body).status, "$name $body")
                }
            }
            assertEquals(emptyList(), audit.changes())
        }
        assertEquals(before, AppSwitchDatabase.versions())
    }

    @Test
    fun `a switch is turned both ways, says who and when, and the audit trail says from what to what`() = testApplication {
        startedOverSwitchDatabase()
        val admin = switchSignedIn("Grace")
        val other = switchSignedIn("Ada")

        assertEquals(
            listOf(
                AppSwitchState(AppSwitch.AGENT_ACCESS, false, null, null),
                AppSwitchState(AppSwitch.TELEMETRY, true, null, null),
            ),
            admin.get(SWITCHES_PATH).body<AppSwitchList>().items,
        )
        withAuditCapture { audit ->
            val before = System.currentTimeMillis()
            assertEquals(HttpStatusCode.NoContent, admin.turn(AppSwitch.AGENT_ACCESS, true).status)
            val on = admin.state(AppSwitch.AGENT_ACCESS)
            assertTrue(on.enabled)
            assertEquals("Grace", on.updatedByName)
            assertTrue(checkNotNull(on.updatedAt) in before..System.currentTimeMillis())
            assertNull(admin.state(AppSwitch.TELEMETRY).updatedAt)

            // The state it has already, by somebody else: still a success, and nobody changed anything.
            assertEquals(HttpStatusCode.NoContent, other.turn(AppSwitch.AGENT_ACCESS, true).status)
            assertEquals(on, admin.state(AppSwitch.AGENT_ACCESS))
            assertEquals(1, audit.changes().size)

            assertEquals(HttpStatusCode.NoContent, other.turn(AppSwitch.AGENT_ACCESS, false).status)
            assertEquals(HttpStatusCode.NoContent, admin.turn(AppSwitch.TELEMETRY, false).status)
            val off = admin.state(AppSwitch.AGENT_ACCESS)
            assertEquals(false, off.enabled)
            assertEquals("Ada", off.updatedByName)
            assertEquals(false, admin.state(AppSwitch.TELEMETRY).enabled)

            val changes = audit.changes()
            assertEquals(3, changes.size)
            val expected = listOf(
                Triple("AGENT_ACCESS", false, true),
                Triple("AGENT_ACCESS", true, false),
                Triple("TELEMETRY", true, false),
            )
            changes.zip(expected).forEach { (event, change) ->
                assertEquals(listOf("byUserId", "switch", "from", "to"), event.keyValuePairs.map { it.key })
                assertTrue(event.hasKeyValue("switch", change.first))
                assertTrue(event.hasKeyValue("from", change.second))
                assertTrue(event.hasKeyValue("to", change.third))
            }
            val who = changes.map { event -> event.keyValuePairs.single { it.key == "byUserId" }.value }
                .map { id -> AppSwitchDatabase.rows("SELECT name FROM users WHERE id = $id").single() }
            assertEquals(listOf("Grace", "Ada", "Grace"), who)
        }
    }

    @Test
    fun `an unknown switch is not found and nothing is written`() = testApplication {
        startedOverSwitchDatabase()
        val admin = switchSignedIn("Grace")
        val before = AppSwitchDatabase.versions()

        withAuditCapture { audit ->
            for (name in listOf("NO_SUCH_SWITCH", "agent_access", "1")) {
                for (body in listOf("""{"enabled":true}""", "{")) {
                    val response = admin.sendRaw(name, body)
                    assertEquals(HttpStatusCode.NotFound, response.status, "$name $body ${response.bodyAsText()}")
                }
            }
            assertEquals(emptyList(), audit.changes())
        }
        assertEquals(before, AppSwitchDatabase.versions())
    }

    @Test
    fun `a body that does not say on or off is refused and nothing is written`() = testApplication {
        startedOverSwitchDatabase()
        val admin = switchSignedIn("Grace")
        val before = AppSwitchDatabase.versions()

        withAuditCapture { audit ->
            val bodies = listOf("", "{", "{}", "[]", """{"enabled":null}""", """{"enabled":"yes"}""", """{"enabled":true,"more":1}""")
            for (body in bodies) {
                val response = admin.sendRaw("AGENT_ACCESS", body)
                assertEquals(HttpStatusCode.BadRequest, response.status, "$body ${response.bodyAsText()}")
            }
            assertEquals(emptyList(), audit.changes())
        }
        assertEquals(before, AppSwitchDatabase.versions())
    }

    @Test
    fun `two saves of the same change at once are one change`() = testApplication {
        startedOverSwitchDatabase()
        val first = switchSignedIn("Grace")
        val second = switchSignedIn("Ada")

        withAuditCapture { audit ->
            // Both saves are held at the row, so that neither can have read what the other wrote when it arrived.
            val holder = holdLocks(
                "SELECT enabled FROM app_switches WHERE name = 'AGENT_ACCESS' FOR UPDATE",
                url = AppSwitchDatabase.jdbcUrl,
            )
            coroutineScope {
                try {
                    val saves = listOf(first, second).map { admin -> async { admin.turn(AppSwitch.AGENT_ACCESS, true) } }
                    AppSwitchDatabase.awaitLockWaiters(2)
                    holder.release()

                    saves.forEach { assertEquals(HttpStatusCode.NoContent, it.await().status) }
                } finally {
                    holder.release()
                }
            }
            assertTrue(audit.changes().single().hasKeyValue("from", false))
        }
        assertTrue(first.state(AppSwitch.AGENT_ACCESS).enabled)
    }
}
