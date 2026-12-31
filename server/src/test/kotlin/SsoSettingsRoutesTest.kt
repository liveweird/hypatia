package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.SsoSettingsRequest
import ch.nokillswit.auth.sso.SsoSettingsServiceKey
import ch.nokillswit.auth.sso.SsoSettingsState
import ch.nokillswit.auth.sso.SsoTestRecord
import ch.nokillswit.auth.sso.SsoTested
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

private const val SETTINGS_PATH = "/api/v1/sso/settings"
private const val ISSUER = "https://idp.routes.sso.test/realms/a"
private const val OTHER_ISSUER = "https://idp.routes.sso.test/realms/b"
private const val CLIENT_ID = "hypatia-routes-client"
private const val SECRET = "a-route-client-secret-nobody-may-see"
private const val SCOPES = "openid email profile"
private const val PUBLIC_URL = "https://hypatia.routes.sso.test"
private const val REDIRECT = "$PUBLIC_URL/api/v1/login/sso/callback"
private val CHANGE_FLAGS = listOf(
    "enabledChanged", "autoProvisionChanged", "connectionChanged", "secretChanged", "labelChanged", "domainsChanged",
)

private fun request(
    revision: Long,
    issuer: String? = ISSUER,
    clientId: String? = CLIENT_ID,
    secret: String? = SECRET,
    label: String? = "Acme",
    scopes: String? = SCOPES,
    domains: List<String> = emptyList(),
    autoProvision: Boolean = false,
    enabled: Boolean = false,
) = SsoSettingsRequest(label, issuer, clientId, secret, scopes, domains, autoProvision, enabled, revision)

/** What a form that was loaded with [state] and left alone sends. */
private fun unchanged(state: SsoSettingsState) = SsoSettingsRequest(
    state.label, state.issuer, state.clientId, null, state.scopes, state.allowedEmailDomains, state.autoProvision, state.enabled,
    state.revision,
)

/** A save as JSON, with [secret] and [revision] written as they are. */
private fun saveBody(secret: String = SECRET, revision: String = "0", enabled: Boolean = false, autoProvision: String = "false") =
    """{"label":"Acme","issuer":"$ISSUER","clientId":"$CLIENT_ID","clientSecret":"$secret","scopes":"$SCOPES",""" +
        """"allowedEmailDomains":[],"autoProvision":$autoProvision,"enabled":$enabled,"revision":$revision}"""

private suspend fun HttpClient.state(): SsoSettingsState = get(SETTINGS_PATH).body()

private suspend fun HttpClient.save(request: SsoSettingsRequest): HttpResponse = putJson(SETTINGS_PATH, request)

private suspend fun HttpClient.saveRaw(body: String): HttpResponse =
    put(SETTINGS_PATH) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

private suspend fun HttpResponse.assertSsoConflict(type: String) {
    assertEquals(HttpStatusCode.Conflict, status, bodyAsText())
    assertEquals("urn:hypatia:$type", body<ProblemDetail>().type)
}

/** The routes of the single sign-on settings (`auth/sso/SsoSettingsRoutes.kt`); what is stored is `SsoSettingsServiceTest`. */
class SsoSettingsRoutesTest {
    @BeforeTest
    fun emptySettings() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")
    }

    /** The other tests of this database expect the rows and the accounts as they were. */
    @AfterTest
    fun leaveNothing() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql("UPDATE users SET marked_as_deleted = TRUE WHERE email LIKE 'sso-settings-%'")
    }

    private suspend fun ApplicationTestBuilder.started() {
        // No reading of Toadie is left due for the clock of this application.
        ScheduledCopyDatabase.emptyCopy()
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
        )
        startApplication()
    }

    /** A new account, signed in, and its id. */
    private suspend fun ApplicationTestBuilder.signedIn(role: UserRole = UserRole.ADMIN): Pair<HttpClient, UInt> {
        val email = uniqueEmail("sso-settings-routes")
        val id = UserService(ScheduledCopyDatabase.database).create(
            User(name = "Ada $role", email = email, passwordHash = hashPassword("pw", cost = 4), role = role),
        )
        return authedClient(email, "pw") to id
    }

    /** As a test sign-in that [admin] started on the settings as saved would record it, when it passed. */
    private suspend fun ApplicationTestBuilder.passedTest(admin: UInt, revision: Long) {
        val authVersion = ssoRows("SELECT auth_version FROM users WHERE id = $admin").single().toLong()
        val session = ssoRows("SELECT id FROM auth_sessions WHERE user_id = $admin").single()
        val connection = SsoConnection(ISSUER, CLIENT_ID, SECRET, SCOPES, REDIRECT)
        assertIs<SsoTestRecord.Recorded>(
            application.attributes[SsoSettingsServiceKey].recordTest(SsoTested(revision, connection, admin, authVersion, session)),
        )
    }

    private fun revision() = ssoRows("SELECT revision FROM sso_settings").single()

    @Test
    fun `only an administrator may see or save the settings, whatever is sent`() = testApplication {
        started()
        val (person, _) = signedIn(UserRole.USER)
        val (_, admin) = signedIn()
        val key = application.attributes[IntegrationClientServiceKey]
            .create("sso-settings-probe ${UUID.randomUUID()}", admin, IntegrationScope.TRUSTED).apiKey
        val anonymous = jsonClient()

        assertEquals(HttpStatusCode.Forbidden, person.get(SETTINGS_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(SETTINGS_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(SETTINGS_PATH) { bearerAuth(key) }.status)
        withAuditCapture { audit ->
            val bodies = listOf("{", "{}", saveBody(), saveBody(revision = "\"x\""), saveBody(enabled = true))
            for (body in bodies) {
                assertEquals(HttpStatusCode.Forbidden, person.saveRaw(body).status, body)
                assertEquals(HttpStatusCode.Unauthorized, anonymous.saveRaw(body).status, body)
                val byKey = anonymous.put(SETTINGS_PATH) {
                    bearerAuth(key)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.Unauthorized, byKey.status, body)
            }
            assertEquals(emptyList(), audit.events.filter { it.message.startsWith("sso.") })
        }
        assertEquals("0", revision())
    }

    @Test
    fun `a save answers the state after it, is not cached, and the audit trail says what changed and never to what`() =
        testApplication {
            started()
            val (admin, id) = signedIn()

            val loaded = admin.get(SETTINGS_PATH)
            assertEquals("no-store", loaded.headers[HttpHeaders.CacheControl])
            val first = loaded.body<SsoSettingsState>()
            assertFalse(first.enabled)
            assertNull(first.issuer)
            assertNull(first.inUse)
            assertEquals(REDIRECT, first.redirectUri)
            assertEquals("$PUBLIC_URL/login", first.postLogoutRedirectUri)
            assertEquals(0, first.revision)

            withAuditCapture { audit ->
                val response = admin.save(
                    request(first.revision, domains = listOf("routes.sso.test"), autoProvision = true),
                )
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val saved = response.body<SsoSettingsState>()
                assertEquals("Acme", saved.label)
                assertEquals(ISSUER, saved.issuer)
                assertEquals(CLIENT_ID, saved.clientId)
                assertTrue(saved.hasClientSecret)
                assertFalse(saved.clientSecretUnreadable)
                assertEquals(SCOPES, saved.scopes)
                assertEquals(listOf("routes.sso.test"), saved.allowedEmailDomains)
                assertTrue(saved.autoProvision)
                assertFalse(saved.tested)
                assertEquals(1, saved.revision)
                assertEquals("Ada ADMIN", saved.updatedByName)
                assertEquals(saved, admin.state())

                // The same again changes nothing and is audited all the same, as a save of the mail settings is.
                val again = admin.save(unchanged(saved)).body<SsoSettingsState>()
                assertEquals(saved.copy(revision = 2, updatedAt = again.updatedAt), again)

                val open = admin.save(request(again.revision, secret = null, autoProvision = true)).body<SsoSettingsState>()
                assertEquals(emptyList(), open.allowedEmailDomains)

                val events = audit.events.filter { it.message.startsWith("sso.") }
                assertEquals(List(3) { "sso.settings_updated" }, events.map { it.message })
                val (all, none, everyDomain) = events
                assertTrue(all.hasKeyValue("anyDomain", false))
                assertTrue(none.hasKeyValue("anyDomain", false))
                assertTrue(everyDomain.hasKeyValue("anyDomain", true))
                assertTrue(everyDomain.hasKeyValue("domainsChanged", true))
                assertTrue(all.hasKeyValue("byUserId", id.toLong()))
                assertTrue(all.hasKeyValue("enabled", false))
                assertTrue(all.hasKeyValue("autoProvision", true))
                assertTrue(none.hasKeyValue("autoProvision", true))
                for (flag in CHANGE_FLAGS) {
                    assertTrue(all.hasKeyValue(flag, flag != "enabledChanged"), flag)
                    assertTrue(none.hasKeyValue(flag, false), flag)
                }
                val members = events.flatMap { it.keyValuePairs }.joinToString { "${it.key}=${it.value}" }
                assertFalse("routes.sso.test" in members || CLIENT_ID in members || "Acme" in members, members)
            }
        }

    @Test
    fun `the audit flags of switching on and of a new label are exactly those`() = testApplication {
        started()
        val (admin, id) = signedIn()
        admin.save(request(0))
        passedTest(id, 1)
        val unchangedFlags = CHANGE_FLAGS.associateWith { "false" } +
            mapOf("byUserId" to "$id", "enabled" to "true", "autoProvision" to "false", "anyDomain" to "true")

        withAuditCapture { audit ->
            assertEquals(HttpStatusCode.OK, admin.save(request(2, secret = null, enabled = true)).status)
            val renamed = admin.save(request(3, secret = null, label = "Renamed", enabled = true))
            assertEquals(HttpStatusCode.OK, renamed.status)

            val events = audit.events.filter { it.message.startsWith("sso.") }
                .map { event -> event.keyValuePairs.associate { it.key to it.value.toString() } }
            assertEquals(
                listOf(unchangedFlags + ("enabledChanged" to "true"), unchangedFlags + ("labelChanged" to "true")),
                events,
            )
        }
    }

    @Test
    fun `a body without a required member is refused and nothing is written`() = testApplication {
        started()
        val (admin, _) = signedIn()
        admin.save(request(0))
        val stored = ssoRows("SELECT revision, client_secret_enc FROM sso_settings")
        val full = Json.encodeToJsonElement(request(1, secret = "another-secret", label = "Other")).jsonObject
        val required = OpenApiSpec.parsed.components.schemas.getValue("SsoSettingsRequest").required
        assertEquals(full.keys - "clientSecret", required.toSet())

        for (member in required) {
            val response = admin.saveRaw(JsonObject(full - member).toString())
            assertEquals(HttpStatusCode.BadRequest, response.status, "$member ${response.bodyAsText()}")
            assertEquals(stored, ssoRows("SELECT revision, client_secret_enc FROM sso_settings"), member)
        }

        // The same body with all of them is saved, so each refusal was for the member that was not there.
        assertEquals(HttpStatusCode.OK, admin.saveRaw(full.toString()).status)
        assertEquals("2", revision())
    }

    @Test
    fun `the state sent back unchanged is accepted, before anything is entered and while on`() = testApplication {
        started()
        val (admin, id) = signedIn()

        val empty = admin.state()
        val saved = admin.save(unchanged(empty))
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertNull(saved.body<SsoSettingsState>().issuer)

        val entered = admin.save(request(1)).body<SsoSettingsState>()
        passedTest(id, entered.revision)
        val tested = admin.state()
        assertTrue(tested.tested)
        assertNotNull(tested.inUse)
        val on = admin.save(request(tested.revision, secret = null, enabled = true))
        assertEquals(HttpStatusCode.OK, on.status, on.bodyAsText())
        val state = on.body<SsoSettingsState>()
        assertTrue(state.enabled)
        assertTrue(state.inEffect)
        assertEquals("Ada ADMIN", state.inUse?.testedByName)

        val again = admin.save(unchanged(state))
        assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
        assertTrue(again.body<SsoSettingsState>().inEffect)
    }

    @Test
    fun `the client secret is in no answer, log or audit event`() = testApplication {
        val secret = "secret-${UUID.randomUUID()}"
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            withAuditCapture { audit ->
                started()
                val (admin, _) = signedIn()
                val answers = listOf(
                    admin.saveRaw(saveBody(secret)),
                    admin.get(SETTINGS_PATH),
                    // Refused by what is judged: the stored secret for another provider, and secrets that are none.
                    admin.save(request(1, issuer = OTHER_ISSUER, secret = null)),
                    admin.saveRaw(saveBody("$secret\\u0007x", "1")),
                    admin.saveRaw(saveBody(secret + "x".repeat(1_000), "1")),
                    admin.save(request(1, secret = secret, scopes = "email")),
                    admin.save(request(1, issuer = null, secret = secret)),
                    // Not read at all.
                    admin.saveRaw("""{"clientSecrt":"$secret"}"""),
                    admin.saveRaw("""{"clientSecret":"$secret","issuer":"""),
                    admin.saveRaw(saveBody(secret, revision = "\"$secret\"")),
                    admin.saveRaw(saveBody(secret, autoProvision = "\"$secret\"")),
                    admin.put(SETTINGS_PATH) { setBody(secret) },
                    // Refused for the state of things.
                    admin.saveRaw(saveBody(secret, "0")),
                    admin.saveRaw(saveBody(secret, "1", enabled = true)),
                )
                assertEquals(HttpStatusCode.OK, answers[0].status, answers[0].bodyAsText())
                assertEquals(HttpStatusCode.OK, answers[1].status)
                answers.drop(2).dropLast(2).forEach { assertEquals(HttpStatusCode.BadRequest, it.status, it.bodyAsText()) }
                answers.takeLast(2).forEach { assertEquals(HttpStatusCode.Conflict, it.status, it.bodyAsText()) }
                answers.forEach { assertFalse(secret in it.bodyAsText(), "${it.status} ${it.bodyAsText()}") }
                assertTrue(log.text().isNotEmpty())
                assertFalse(secret in log.text(), "no client secret in any log line")
                val members = audit.events.flatMap { it.keyValuePairs.orEmpty() }.joinToString { "${it.key}=${it.value}" }
                assertFalse(secret in members || secret in audit.text(), members)
                assertFalse(secret in ssoRows("SELECT client_secret_enc FROM sso_settings").single())
            }
        } finally {
            log.detach()
        }
    }

    @Test
    fun `a refusal of a value names the member and never the value, and nothing is written`() = testApplication {
        started()
        val (admin, _) = signedIn()
        val refused = listOf(
            "label" to "label".repeat(11),
            "issuer" to "ftp://idp.routes.sso.test",
            "issuer" to "https://169.254.169.254/latest",
            "clientId" to "c".repeat(256),
            "scopes" to "email profile",
            "allowedEmailDomains" to "not a domain",
            "clientSecret" to "s".repeat(1_001),
        )
        for ((member, value) in refused) {
            val response = admin.save(
                request(
                    0,
                    label = if (member == "label") value else "Acme",
                    issuer = if (member == "issuer") value else ISSUER,
                    clientId = if (member == "clientId") value else CLIENT_ID,
                    secret = if (member == "clientSecret") value else SECRET,
                    scopes = if (member == "scopes") value else SCOPES,
                    domains = if (member == "allowedEmailDomains") listOf(value) else emptyList(),
                ),
            )
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue(response.body<ProblemDetail>().detail.orEmpty().startsWith(member), body)
            assertFalse(value in body, body)
        }
        assertEquals("0", revision())
    }

    @Test
    fun `a save over one made meanwhile is a conflict and writes nothing`() = testApplication {
        started()
        val (admin, _) = signedIn()
        val loaded = admin.state()
        assertEquals(HttpStatusCode.OK, admin.save(request(loaded.revision)).status)
        val before = admin.state()

        withAuditCapture { audit ->
            admin.save(request(loaded.revision, label = "Late")).assertSsoConflict("sso-settings-changed")
            assertEquals(emptyList(), audit.events.filter { it.message.startsWith("sso.") })
        }

        assertEquals(before, admin.state())
    }

    @Test
    fun `switching on without a passed test is a conflict, audited, and writes nothing`() = testApplication {
        started()
        val (admin, id) = signedIn()
        admin.save(request(0))
        val before = admin.state()

        withAuditCapture { audit ->
            admin.save(request(before.revision, secret = null, label = "On", enabled = true)).assertSsoConflict("sso-not-tested")

            val event = audit.events.single { it.message.startsWith("sso.") }
            assertEquals("sso.enable_refused", event.message)
            assertTrue(event.hasKeyValue("byUserId", id.toLong()))
            assertTrue(event.hasKeyValue("reason", "not_tested"))
        }

        assertEquals(before, admin.state())
    }

    @Test
    fun `switching on while no administrator has a password is a conflict, audited, and writes nothing`() = testApplication {
        started()
        val (admin, id) = signedIn()
        admin.save(request(0))
        passedTest(id, 1)
        val hashes = ssoRows("SELECT id, password_hash FROM users WHERE \"role\" = 'ADMIN' AND password_hash IS NOT NULL")
            .map { it.substringBefore('|') to it.substringAfter('|') }
        try {
            ScheduledCopyDatabase.sql("UPDATE users SET password_hash = NULL WHERE \"role\" = 'ADMIN'")
            val before = admin.state()
            assertEquals(0, before.passwordAdministrators)

            withAuditCapture { audit ->
                admin.save(request(before.revision, secret = null, enabled = true))
                    .assertSsoConflict("sso-needs-password-administrator")

                val event = audit.events.single { it.message.startsWith("sso.") }
                assertEquals("sso.enable_refused", event.message)
                assertTrue(event.hasKeyValue("byUserId", id.toLong()))
                assertTrue(event.hasKeyValue("reason", "no_password_administrator"))
            }

            assertEquals(before, admin.state())
        } finally {
            for ((account, hash) in hashes) ScheduledCopyDatabase.sql("UPDATE users SET password_hash = '$hash' WHERE id = $account")
        }
    }

    @Test
    fun `a save that waits too long for the row is a conflict and writes nothing`() = testApplication {
        started()
        val (admin, _) = signedIn()
        ScheduledCopyDatabase.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("SELECT id FROM sso_settings WHERE id = 1 FOR UPDATE") }
            try {
                val response = admin.save(request(0))
                response.assertSsoConflict("database-busy")
                assertEquals(emptyList(), response.body<ProblemDetail>().databases)
            } finally {
                holder.rollback()
            }
        }
        assertEquals("0", revision())
    }
}
