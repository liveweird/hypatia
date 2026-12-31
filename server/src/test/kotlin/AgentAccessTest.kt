package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.integration.IntegrationClientCreateResponse
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchRequest
import ch.nokillswit.switches.AppSwitchService
import ch.nokillswit.switches.agentAccessAtStart
import ch.nokillswit.telemetry.TelemetryCurrent
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

private const val SWITCH_PATH = "/api/v1/switches/AGENT_ACCESS"
private const val UNKNOWN_KEY = "hypatia_int_0000000000000000000000000000000000000000000"

/**
 * The switch `AGENT_ACCESS` in front of `POST /integration/mcp` (`integration/Integration.kt`). The application under test asks
 * the stored switches, so the database is the one of the switch tests ([AppSwitchDatabase]), never the shared one.
 */
class AgentAccessTest {
    private val switches = AppSwitchService(AppSwitchDatabase.database)

    @BeforeTest
    fun newInstallation() {
        AppSwitchDatabase.reset()
    }

    private suspend fun ApplicationTestBuilder.overStoredSwitches(vararg overrides: Pair<String, String>) {
        configureApp(
            "postgres.jdbcUrl" to AppSwitchDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to AppSwitchDatabase.r2dbcUrl,
            *overrides,
        )
        storedSwitches()
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.administrator(): Pair<HttpClient, UInt> {
        val email = uniqueEmail("agent-access")
        val id = UserService(AppSwitchDatabase.database).create(
            User(name = "Ada", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN),
        )
        return authedClient(email, "pw") to id
    }

    private fun ApplicationTestBuilder.clients(): IntegrationClientService = application.attributes[IntegrationClientServiceKey]

    private suspend fun ApplicationTestBuilder.agent(owner: UInt): McpAgent {
        val name = "agent-${java.util.UUID.randomUUID().toString().take(8)}"
        val created = clients().create(name, owner)
        return McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId)
    }

    private suspend fun HttpClient.knock(key: String?, path: String = "/integration/mcp"): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
    }

    private suspend fun HttpClient.turnAgentAccess(on: Boolean) {
        val response = putJson(SWITCH_PATH, AppSwitchRequest(on))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    @Test
    fun `off, on and off again count at the next request, with no restart`() = testApplication {
        overStoredSwitches()
        val (admin, adminId) = administrator()
        val agent = agent(adminId)
        val http = jsonClient()
        assertEquals(HttpStatusCode.NotFound, http.knock(agent.key).status, "a new installation has it off")

        admin.turnAgentAccess(true)
        assertTrue("list_databases" in agent.toolNames())

        admin.turnAgentAccess(false)
        assertEquals(HttpStatusCode.NotFound, http.knock(agent.key).status)
    }

    @Test
    fun `a second application over the same database follows`() = testApplication {
        overStoredSwitches()
        val agent = agent(AppSwitchDatabase.administrator("Ada"))
        val first = jsonClient()
        assertEquals(HttpStatusCode.NotFound, first.knock(agent.key).status)

        // The second runs on a thread of its own: its `testApplication` blocks the one it is called on.
        withContext(Dispatchers.IO) {
            testApplication {
                overStoredSwitches()
                administrator().first.turnAgentAccess(true)
                assertEquals(HttpStatusCode.OK, jsonClient().knock(agent.key).status)
            }
        }

        assertEquals(HttpStatusCode.OK, first.knock(agent.key).status, "the first one was told nothing")
    }

    @Test
    fun `while off every caller gets the answer of a path that is not there, and no key is looked at`() = testApplication {
        overStoredSwitches()
        val owner = AppSwitchDatabase.administrator("Ada")
        val agent = agent(owner)
        val http = jsonClient()
        val unknownPath = http.knock(agent.key, "/integration/nothing")
        assertEquals(HttpStatusCode.NotFound, unknownPath.status)

        withAuditCapture { capture ->
            for (key in listOf(agent.key, UNKNOWN_KEY, "not-a-key", null)) {
                val answer = http.knock(key)
                assertEquals(HttpStatusCode.NotFound, answer.status)
                assertEquals(unknownPath.bodyAsText(), answer.bodyAsText())
                assertEquals(unknownPath.headers[HttpHeaders.ContentType], answer.headers[HttpHeaders.ContentType])
                assertEquals(unknownPath.headers.names(), answer.headers.names(), "nor do the headers tell the two apart")
            }
            assertEquals(emptyList(), capture.events.map { it.message }.filter { it.startsWith("integration.") })
        }
        assertNull(assertNotNull(clients().read(agent.clientId)).lastUsedAt, "no stamp")
        assertEquals(HttpStatusCode.NotFound, http.get("/integration/mcp").status, "another method, off")

        // The same calls while on: the capture above was able to see what did not happen.
        switches.set(AppSwitch.AGENT_ACCESS, true, owner)
        withAuditCapture { capture ->
            assertEquals(HttpStatusCode.Unauthorized, http.knock(UNKNOWN_KEY).status)
            assertNotNull(capture.awaitEvent { it.message == "integration.auth_failed" })
        }
        assertEquals(HttpStatusCode.OK, http.knock(agent.key).status)
        assertNotNull(assertNotNull(clients().read(agent.clientId)).lastUsedAt)
        val otherMethod = http.get("/integration/mcp")
        assertEquals(HttpStatusCode.NotFound, otherMethod.status, "another method, on")
        assertEquals(unknownPath.bodyAsText(), otherMethod.bodyAsText())
    }

    @Test
    fun `keys are made, listed, changed and revoked while it is off`() = testApplication {
        overStoredSwitches()
        val admin = administrator().first
        val clients = "/api/v1/integration-clients"

        val made = admin.post(clients) {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"prepared","scope":"read"}""")
        }
        assertEquals(HttpStatusCode.Created, made.status, made.bodyAsText())
        val client = made.body<IntegrationClientCreateResponse>().client
        assertTrue("prepared" in admin.get("$clients?pageSize=100&sort=-id").bodyAsText())
        val changed = admin.put("$clients/${client.id}/access") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"scope":"write","seesAll":true,"seesDatabaseIds":[],"changesAll":true,"changesDatabaseIds":[],""" +
                    """"revision":${client.accessRevision}}""",
            )
        }
        assertEquals(HttpStatusCode.NoContent, changed.status, changed.bodyAsText())
        assertEquals(HttpStatusCode.NoContent, admin.post("$clients/${client.id}/revoke").status)
        assertFalse(switches.isOn(AppSwitch.AGENT_ACCESS))
    }

    @Test
    fun `the limit of the address stands before the switch`() = testApplication {
        overStoredSwitches("security.rateLimit.integrationPerMinute" to "2")
        val http = jsonClient()

        val answers = List(3) { http.knock(null).status }

        assertEquals(listOf(HttpStatusCode.NotFound, HttpStatusCode.NotFound, HttpStatusCode.TooManyRequests), answers)
    }

    @Test
    fun `a path that is not there spends the same limit, so that it does not tell the endpoint apart`() = testApplication {
        overStoredSwitches("security.rateLimit.integrationPerMinute" to "2")
        val http = jsonClient()

        val answers = List(2) { http.knock(null, "/integration/nothing").status } + http.knock(null).status

        assertEquals(listOf(HttpStatusCode.NotFound, HttpStatusCode.NotFound, HttpStatusCode.TooManyRequests), answers)
    }

    @Test
    fun `nothing in production puts an answer in place of the stored switches`() {
        val root = Path.of("src/main/kotlin")
        val naming = Files.walk(root).use { files ->
            files.filter { it.name.endsWith(".kt") && "AppSwitchGateOverrideKey" in it.readText() }
                .map { root.relativize(it).invariantSeparatorsPathString }.toList()
        }
        assertEquals(listOf("switches/AppSwitchGate.kt"), naming, "only the place that asks for it")
        val asking = root.resolve("switches/AppSwitchGate.kt").readText()
        assertFalse(Regex("""put\(\s*AppSwitchGateOverrideKey|\[AppSwitchGateOverrideKey]\s*=""").containsMatchIn(asking))
    }

    @Test
    fun `the log of a start says whether agents get in`() {
        assertEquals("Agent access (MCP) is on.", agentAccessAtStart(on = true))
        assertTrue("is off until an administrator turns it on" in agentAccessAtStart(on = false))
    }

    @Test
    fun `a call that runs when agent access is switched off finishes`() = testApplication {
        overStoredSwitches()
        val owner = AppSwitchDatabase.administrator("Ada")
        switches.set(AppSwitch.AGENT_ACCESS, true, owner)
        val agent = agent(owner)
        val holder = holdLocks("LOCK TABLE classifications IN ACCESS EXCLUSIVE MODE", url = AppSwitchDatabase.jdbcUrl)
        try {
            coroutineScope {
                val running = async(Dispatchers.IO) { agent.call("list_classifications") }
                AppSwitchDatabase.awaitLockWaiters(1)

                switches.set(AppSwitch.AGENT_ACCESS, false, owner)
                assertEquals(HttpStatusCode.NotFound, jsonClient().knock(agent.key).status, "a new call")
                assertTrue(running.isActive, "the running one is still held")

                holder.release()
                val outcome = running.await()
                assertFalse(outcome.isError, "${outcome.data}")
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a switch that cannot be read is answered as keys that cannot be read, never as on`() = testApplication {
        overStoredSwitches()
        val owner = AppSwitchDatabase.administrator("Ada")
        switches.set(AppSwitch.AGENT_ACCESS, true, owner)
        val agent = agent(owner)
        val http = jsonClient()

        suspend fun answerWithout(table: String): Pair<HttpStatusCode, String> {
            AppSwitchDatabase.sql("ALTER TABLE $table RENAME TO ${table}_away")
            try {
                val answer = http.knock(agent.key)
                return answer.status to answer.bodyAsText()
            } finally {
                AppSwitchDatabase.sql("ALTER TABLE ${table}_away RENAME TO $table")
            }
        }

        val withoutKeys = answerWithout("integration_clients")
        val withoutSwitches = answerWithout("app_switches")

        assertEquals(HttpStatusCode.InternalServerError, withoutKeys.first)
        assertEquals(withoutKeys, withoutSwitches)
        assertNull(assertNotNull(clients().read(agent.clientId)).lastUsedAt, "neither call reached the key's row")
    }

    @Test
    fun `the switch is read inside the deadline of authentication`() = testApplication {
        // The database is the one to give up the held read, after the five seconds of the deadline are over.
        overStoredSwitches("postgres.statementTimeoutSeconds" to "8")
        val owner = AppSwitchDatabase.administrator("Ada")
        switches.set(AppSwitch.AGENT_ACCESS, true, owner)
        val agent = agent(owner)
        val holder = holdLocks("LOCK TABLE app_switches IN ACCESS EXCLUSIVE MODE", url = AppSwitchDatabase.jdbcUrl)
        try {
            assertEquals(HttpStatusCode.RequestTimeout, jsonClient().knock(agent.key).status)
        } finally {
            holder.release()
        }
        assertNull(assertNotNull(clients().read(agent.clientId)).lastUsedAt)
    }

    @Test
    fun `the telemetry's integration limits follow the switch`() = testApplication {
        overStoredSwitches()
        val (admin, _) = administrator()

        suspend fun limits() = admin.get("/api/v1/telemetry/current").body<TelemetryCurrent>().limits

        assertFalse(limits().integrationEnabled)
        assertNull(limits().integrationPermits)

        admin.turnAgentAccess(true)
        assertTrue(limits().integrationEnabled)
        assertEquals(4, limits().integrationPermits)

        admin.turnAgentAccess(false)
        assertFalse(limits().integrationEnabled)
        assertNull(limits().integrationPermits)
    }
}
