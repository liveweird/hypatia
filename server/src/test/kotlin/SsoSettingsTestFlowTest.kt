package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.LogoutResponse
import ch.nokillswit.auth.RefreshRequest
import ch.nokillswit.auth.hashPassword
import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.auth.sso.SsoClockKey
import ch.nokillswit.auth.sso.SsoEntered
import ch.nokillswit.auth.sso.SsoGate
import ch.nokillswit.auth.sso.SsoGateOverrideKey
import ch.nokillswit.auth.sso.SsoHintClockKey
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.auth.sso.SsoSettingsRequest
import ch.nokillswit.auth.sso.SsoSettingsService
import ch.nokillswit.auth.sso.SsoSettingsState
import ch.nokillswit.auth.sso.SsoSettingsTestKey
import ch.nokillswit.auth.sso.SsoStateCookie
import ch.nokillswit.auth.sso.SsoTestHttpKey
import ch.nokillswit.auth.sso.SsoTestProblem
import ch.nokillswit.auth.sso.SsoTestRequest
import ch.nokillswit.auth.sso.SsoTestResponse
import ch.nokillswit.auth.sso.SsoTestTimeKey
import ch.nokillswit.infra.StartEnvironmentKey
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.configureBootstrap
import ch.nokillswit.infra.fetch.MAX_FETCH_BYTES
import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.JwtConfigKey
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.setCookie
import io.ktor.server.testing.ApplicationTestBuilder
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.Logger

private const val SETTINGS_PATH = "/api/v1/sso/settings"
private const val TEST_PATH = "/api/v1/sso/settings-test"
private const val PUBLIC_URL = "https://hypatia.flow.sso.test"
private const val REDIRECT = "$PUBLIC_URL/api/v1/login/sso/callback"
private const val SETTINGS_TESTED = "sso.settings_tested"
private const val NOTHING_IN_USE = "-|-|-|-|-|-|-"
private const val IN_USE = "SELECT used_issuer, used_client_id, used_client_secret_enc, used_scopes, used_redirect_uri, tested_at, " +
    "tested_by FROM sso_settings"

/** A name that a test makes the resolver fail on in a way that no resolver does. */
private const val BROKEN_NAME = "broken.sso.test"

/** A name that does not resolve. */
private const val UNKNOWN_NAME = "unknown.sso.test"

private val lookup: (String) -> Array<InetAddress> = { name ->
    when (name) {
        StubIdp.REFUSED_NAME -> arrayOf(InetAddress.getByName(StubIdp.UNSPECIFIED))
        BROKEN_NAME -> error("the resolver broke")
        UNKNOWN_NAME -> throw UnknownHostException(name)
        else -> InetAddress.getAllByName(name)
    }
}

private class Administrator(val client: HttpClient, val id: UInt)

/** A client whose pool takes no call: one that uses it fails as busy. */
private fun noRoom(): OperatorHttp = OperatorHttp.forSso(
    allowHttp = false,
    lookup = lookup,
    timeout = Duration.ofSeconds(5),
    executor = { throw RejectedExecutionException("full") },
) {}

private fun HttpResponse.attemptCookie(): String? = setCookie().firstOrNull { it.name == COOKIE && it.value.isNotEmpty() }?.value

private fun HttpResponse.clearsCookie(): Boolean = setCookie().any { it.name == COOKIE && it.value.isEmpty() && it.maxAge == 0 }

private fun HttpResponse.outcome(): String {
    assertEquals(HttpStatusCode.Found, status)
    val location = headers[HttpHeaders.Location].orEmpty()
    assertTrue(location.startsWith("/settings#sso_test="), "not the end of a test: $location")
    return location.removePrefix("/settings#sso_test=")
}

private suspend fun HttpClient.state(): SsoSettingsState = get(SETTINGS_PATH).body()

private suspend fun HttpClient.testRaw(body: String): HttpResponse = post(TEST_PATH) {
    contentType(ContentType.Application.Json)
    setBody(body)
}

private suspend fun HttpClient.requestTest(revision: Long): HttpResponse = postJson(TEST_PATH, SsoTestRequest(revision))

/** A start that goes to the provider: the cookie it sets and the provider's address, as [Attempt] of a sign-in. */
private suspend fun HttpClient.startTest(revision: Long? = null): Attempt {
    val response = requestTest(revision ?: state().revision)
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    val body = response.body<SsoTestResponse>()
    assertNull(body.problem)
    return Attempt(assertNotNull(response.attemptCookie()), assertNotNull(body.authorizationUrl))
}

private fun payload(cookie: String) = String(Base64.getUrlDecoder().decode(cookie.substringBefore('.')))

/** [cookie] with another payload under its old signature. */
private fun resealed(cookie: String, payload: String) =
    Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + "." + cookie.substringAfter('.')

private fun LogCapture.tests(): List<Map<String, Any?>> =
    events.filter { it.message == SETTINGS_TESTED }.map { event -> event.keyValuePairs.associate { it.key to it.value } }

/**
 * The test sign-in of the single sign-on settings end to end (`auth/sso/SsoSettingsTest.kt`): an administrator starts it with a
 * bearer token, the provider is [StubIdp] and the browser is played by hand. What the row accepts is `SsoSettingsServiceTest`. The
 * settings are one row, so these run on a database that is not the shared one.
 */
class SsoSettingsTestFlowTest {
    @BeforeTest
    fun emptySettings() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")
    }

    /** The other tests of this database expect the rows and the accounts as they were. */
    @AfterTest
    fun leaveNothing() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql(
            "UPDATE users SET marked_as_deleted = TRUE WHERE email LIKE 'sso-settings-%' OR email LIKE '%.sso.test' " +
                "OR email LIKE '%@sso.test'",
        )
    }

    private suspend fun ApplicationTestBuilder.started(
        stub: StubIdp,
        gate: SsoGate? = null,
        clock: Clock? = null,
        timeout: Duration = Duration.ofSeconds(10),
        /** In place of the stub's: the client people sign in through, the test's, and the time its limit counts by. */
        signInClient: OperatorHttp? = null,
        testClient: OperatorHttp? = null,
        elapsed: (() -> Long)? = null,
        /** The clock of the sign-in page's hint. */
        hintClock: AtomicLong? = null,
        vararg overrides: Pair<String, String>,
    ) {
        // No reading of Toadie is left due for the clock of this application.
        ScheduledCopyDatabase.emptyCopy()
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            *overrides,
        )
        application {
            if (hintClock != null) attributes.put(SsoHintClockKey) { hintClock.get() }
            attributes.put(SsoHttpKey, signInClient ?: stub.http(timeout = timeout, lookup = lookup))
            attributes.put(SsoTestHttpKey, testClient ?: stub.http(timeout = timeout, lookup = lookup))
            if (elapsed != null) attributes.put(SsoTestTimeKey, elapsed)
            if (gate != null) attributes.put(SsoGateOverrideKey, gate)
            if (clock != null) attributes.put(SsoClockKey, clock)
        }
        startApplication()
    }

    private suspend fun account(role: UserRole, email: String = uniqueEmail("sso-settings-flow")): UInt =
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Grace $role", email = email, passwordHash = hashPassword("pw", cost = 4), role = role),
        )

    /** An administrator with the whole answer of their sign-in, so that the session can be refreshed. */
    private suspend fun ApplicationTestBuilder.signedInWithTokens(): Pair<Administrator, LoginResponse> {
        val email = uniqueEmail("sso-settings-flow")
        val id = account(UserRole.ADMIN, email)
        val session = jsonClient().login(email, "pw").body<LoginResponse>()
        val client = createClient {
            hypatiaTestClientDefaults()
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer ${session.token}") }
        }
        return Administrator(client, id) to session
    }

    private suspend fun ApplicationTestBuilder.signedIn(role: UserRole = UserRole.ADMIN): Administrator {
        val email = uniqueEmail("sso-settings-flow")
        val id = account(role, email)
        return Administrator(authedClient(email, "pw"), id)
    }

    /** Saves the settings for [stub] and answers the revision after it. */
    private suspend fun Administrator.save(
        stub: StubIdp,
        issuer: String = stub.issuer,
        clientSecret: String? = stub.clientSecret,
        domains: List<String> = emptyList(),
        label: String = "Acme",
    ): Long {
        val request = SsoSettingsRequest(
            label, issuer, stub.clientId, clientSecret, null, domains, autoProvision = false, enabled = false, client.state().revision,
        )
        val response = client.putJson(SETTINGS_PATH, request)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<SsoSettingsState>().revision
    }

    /** A test sign-in that passes, by an identity of the address [email]. */
    private suspend fun Administrator.pass(stub: StubIdp, browser: HttpClient, email: String = uniqueEmail("sso-settings-flow")) {
        val attempt = client.startTest()
        assertEquals("ok", browser.callback(attempt.cookie, stub.authorize(attempt.location, mapOf("email" to email))).outcome())
    }

    /** A save of the settings as they are, with what needs no test changed; a blank secret keeps the stored one. */
    private suspend fun Administrator.turn(enabled: Boolean, autoProvision: Boolean = false, label: String? = null) {
        val state = client.state()
        val request = SsoSettingsRequest(
            label ?: state.label, state.issuer, state.clientId, null, state.scopes, state.allowedEmailDomains, autoProvision, enabled,
            state.revision,
        )
        val response = client.putJson(SETTINGS_PATH, request)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.button(): String? = get("/api/v1/login/options").body<LoginOptionsResponse>().sso?.label

    private fun value(query: String): String = ssoRows(query).single()

    private fun inUse() = value(IN_USE)

    private fun revision() = value("SELECT revision FROM sso_settings").toLong()

    private fun accounts() = value("SELECT count(*) FROM users")

    private fun sessions() = value("SELECT count(*) FROM auth_sessions")

    private fun demote(id: UInt) =
        ScheduledCopyDatabase.sql("UPDATE users SET \"role\" = 'USER', auth_version = auth_version + 1 WHERE id = $id")

    @Test
    fun `a passed test puts the saved values into use while single sign-on is off, and signs nobody in`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            val person = uniqueEmail("sso-settings-flow")
            val personId = account(UserRole.USER, person)
            val saved = admin.save(stub)
            val browser = browser()
            assertEquals(HttpStatusCode.NotFound, browser.get(START).status)
            val accounts = accounts()
            val sessions = sessions()

            withAuditCapture { audit ->
                val response = admin.client.requestTest(saved)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                val cookie = assertNotNull(response.attemptCookie())
                val location = assertNotNull(response.body<SsoTestResponse>().authorizationUrl)
                assertTrue(location.startsWith("${stub.issuer}/v1/authorize?"), location)
                val query = StubIdp.queryOf(location)
                assertEquals(REDIRECT, query["redirect_uri"])
                assertEquals(stub.clientId, query["client_id"])
                assertEquals("openid email profile", query["scope"])
                assertEquals("S256", query["code_challenge_method"])
                assertFalse(stub.clientSecret in payload(cookie), "the secret never goes into the cookie")
                assertEquals(emptyList(), audit.tests(), "a start that goes to the provider is no event")

                // The identity of an existing account, which a sign-in would link.
                val callback = browser.callback(cookie, stub.authorize(location, mapOf("email" to person)))
                assertEquals("ok", callback.outcome())
                assertTrue(callback.clearsCookie())
                assertEquals("no-store", callback.headers[HttpHeaders.CacheControl])

                assertEquals(
                    listOf(
                        mapOf(
                            "byUserId" to admin.id.toLong(),
                            "ok" to true,
                            "inUseChanged" to true,
                            "issuerHost" to "127.0.0.1",
                        ),
                    ),
                    audit.tests(),
                )
                assertEquals(emptyList(), audit.events.map { it.message }.filter { it.startsWith("login.") })
                assertEquals(emptyList(), audit.events.map { it.message }.filter { it.startsWith("user.") })
            }

            assertEquals(accounts, accounts())
            assertEquals(sessions, sessions())
            assertEquals("-|-|0", value("SELECT sso_issuer, sso_subject, auth_version FROM users WHERE id = $personId"))
            assertEquals("0", value("SELECT count(*) FROM auth_sessions WHERE id_token IS NOT NULL AND user_id = $personId"))
            val state = admin.client.state()
            val used = assertNotNull(state.inUse)
            assertEquals(saved + 1, state.revision)
            assertTrue(state.tested)
            assertFalse(state.enabled, "a test switches nothing on")
            assertEquals(stub.issuer, used.issuer)
            assertEquals(stub.clientId, used.clientId)
            assertEquals(REDIRECT, used.redirectUri)
            assertEquals(admin.id.toString(), value("SELECT tested_by FROM sso_settings"))
            assertEquals(1, stub.tokenRequests.size)
            assertEquals(REDIRECT, stub.tokenRequests.single().form["redirect_uri"])
            assertEquals(1, stub.jwksFetches.get())

            // The same values again: a pass, and nothing other than before for who signs in. Each test reads the provider anew.
            withAuditCapture { audit ->
                val again = admin.client.startTest()
                assertEquals("ok", browser.callback(again.cookie, stub.authorize(again.location)).outcome())
                assertEquals(false, audit.tests().single()["inUseChanged"])
            }
            assertEquals(accounts, accounts(), "an identity without an account gets none")
            assertEquals(2, stub.jwksFetches.get())
            assertEquals(4, stub.discoveryFetches.get())
        }
    }

    @Test
    fun `after a pass and the switch people sign in with the copy in use, and a save counts at once`() = testApplication {
        StubIdp().use { stub ->
            stub.discoveryOverrides = mapOf("end_session_endpoint" to "${stub.issuer}/v1/logout")
            // A clock that stands still: only a save or a passed test changes the button.
            started(stub, hintClock = AtomicLong())
            val admin = signedIn()
            val browser = browser()
            assertNull(browser.button())
            admin.save(stub, domains = listOf("test"), label = "Tested ID")
            admin.pass(stub, browser)
            assertNull(browser.button(), "passed, and not switched on")
            admin.turn(enabled = true)
            assertEquals("Tested ID", browser.button())
            val query = StubIdp.queryOf(browser.start().location)
            assertEquals(stub.clientId, query["client_id"])
            assertEquals("openid email profile", query["scope"])
            assertEquals(REDIRECT, query["redirect_uri"])

            // Accounts are not made at a first sign-in until the administrator says so.
            val stranger = uniqueEmail("sso-settings-flow")
            val accounts = accounts()
            withAuditCapture { audit ->
                browser.assertRefused(browser.signIn(stub, mapOf("email" to stranger)), "not_allowed")
                assertNotNull(failureOf(audit, "account_missing"))
                browser.assertRefused(browser.signIn(stub, mapOf("email" to "someone@elsewhere.sso.test")), "not_allowed")
                assertNotNull(failureOf(audit, "domain_not_allowed"))
            }
            assertEquals(accounts, accounts())
            val person = uniqueEmail("sso-settings-flow")
            val personId = account(UserRole.USER, person)
            assertEquals(personId, browser.signInAndExchange(stub, mapOf("email" to person)).userId, "a matching account is linked")

            admin.turn(enabled = true, autoProvision = true, label = "Renamed")
            assertEquals("Renamed", browser.button())
            val session = browser.signInAndExchange(stub, mapOf("email" to stranger))
            val url = jsonClient().post("/api/v1/logout") { bearerAuth(session.token) }.body<LogoutResponse>().endSessionUrl
            assertEquals("$PUBLIC_URL/login", StubIdp.queryOf(url)["post_logout_redirect_uri"])

            admin.turn(enabled = false, autoProvision = true)
            assertNull(browser.button())
            assertEquals(HttpStatusCode.NotFound, browser.get(START).status)
        }
    }

    @Test
    fun `a passed test has this instance offer the button and read the provider anew`() = testApplication {
        StubIdp().use { stub ->
            started(stub, hintClock = AtomicLong())
            val admin = signedIn()
            val browser = browser()
            admin.save(stub)
            admin.pass(stub, browser)
            admin.turn(enabled = true, autoProvision = true)
            browser.signInAndExchange(stub, mapOf("email" to uniqueEmail("sso-settings-flow")))
            val discovery = stub.discoveryFetches.get()
            val keys = stub.jwksFetches.get()
            browser.signInAndExchange(stub, mapOf("email" to uniqueEmail("sso-settings-flow")))
            assertEquals(discovery to keys, stub.discoveryFetches.get() to stub.jwksFetches.get(), "both are kept")

            // A copy in use that cannot be read offers no button, and that answer is kept.
            ScheduledCopyDatabase.sql("UPDATE sso_settings SET used_client_secret_enc = 'not an envelope'")
            admin.turn(enabled = true, autoProvision = true)
            assertNull(browser.button())
            admin.pass(stub, browser)
            assertEquals("Acme", browser.button(), "a pass clears the hint: the clock has not moved")

            browser.signInAndExchange(stub, mapOf("email" to uniqueEmail("sso-settings-flow")))
            // The test reads the discovery twice (its start and its callback) and the keys once; the sign-in after it, each once.
            assertEquals(discovery + 3 to keys + 2, stub.discoveryFetches.get() to stub.jwksFetches.get())
        }
    }

    @Test
    fun `the application's own gate gives up by the database's limit, and nothing answers 500`() = testApplication {
        StubIdp().use { stub ->
            stub.discoveryOverrides = mapOf("end_session_endpoint" to "${stub.issuer}/v1/logout")
            started(stub, overrides = arrayOf("postgres.statementTimeoutSeconds" to "3"))
            val admin = signedIn()
            val browser = browser()
            admin.save(stub)
            admin.pass(stub, browser)
            admin.turn(enabled = true, autoProvision = true)
            val session = browser.signInAndExchange(stub, mapOf("email" to uniqueEmail("sso-settings-flow")))

            val held = holdLocks("LOCK TABLE sso_settings IN ACCESS EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                withTimeout(30_000) {
                    assertNull(browser.button())
                    withAuditCapture { audit ->
                        assertEquals("/login#sso_error=failed", browser.get(START).headers[HttpHeaders.Location])
                        val logout = jsonClient().post("/api/v1/logout") { bearerAuth(session.token) }
                        assertEquals(HttpStatusCode.NoContent, logout.status)
                        val event = audit.events.single { it.message == "logout" }
                        assertTrue(event.hasKeyValue("sso", "unavailable"))
                    }
                }
            } finally {
                held.release()
            }
        }
    }

    @Test
    fun `with every removed variable set single sign-on is off, and a start warns once without a value`() = testApplication {
        StubIdp().use { stub ->
            val old = listOf(
                "SSO_ENABLED", "SSO_LABEL", "SSO_ISSUER", "SSO_CLIENT_ID", "SSO_CLIENT_SECRET", "SSO_REDIRECT_URI",
                "SSO_POST_LOGOUT_REDIRECT_URI", "SSO_SCOPES", "SSO_ALLOWED_EMAIL_DOMAINS",
            )
            started(stub)
            // A test cannot set the variables of its own process, and the application's modules have run before a test's: the
            // bootstrap of a start runs again with them. That nothing else reads them is `RemovedVariablesTest`.
            application.attributes.put(StartEnvironmentKey, old.associateWith { if (it == "SSO_ENABLED") "true" else "old-$it" })
            val log = LogCapture(Logger.ROOT_LOGGER_NAME)
            try {
                application.configureBootstrap()
                val warning = log.events.single { "no longer read" in it.formattedMessage }
                assertEquals(Level.WARN, warning.level)
                old.forEach { assertTrue(it in warning.formattedMessage, it) }
                assertFalse("old-" in log.text())
                assertEquals(1, log.events.count { it.formattedMessage == "Single sign-on is off" })
                assertNull(browser().button())
                assertEquals(HttpStatusCode.NotFound, browser().get(START).status)
            } finally {
                log.detach()
            }
        }
    }

    @Test
    fun `a test runs while single sign-on is on too, and its callback never asks the gate`() = testApplication {
        StubIdp().use { stub ->
            val gate = TestSsoGate(ssoNow(stub))
            started(stub, gate = gate)
            val admin = signedIn()
            admin.save(stub)
            val attempt = admin.client.startTest()
            gate.failure = IllegalStateException("the gate is not asked")

            assertEquals("ok", browser().callback(attempt.cookie, stub.authorize(attempt.location)).outcome())
            assertEquals(0, gate.asked.get())
        }
    }

    @Test
    fun `what the provider answers wrongly ends the test and writes nothing`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            val revision = admin.save(stub, domains = listOf("admitted.sso.test"))
            val browser = browser()
            val cases = listOf<Pair<String, (Attempt) -> String>>(
                "token_invalid" to { stub.authorize(it.location, mapOf("aud" to "another-client")) },
                "token_invalid" to { stub.authorize(it.location, nonce = "another-nonce") },
                "token_invalid" to { stub.authorize(it.location, mapOf("iss" to "https://elsewhere.sso.test")) },
                "token_invalid" to { stub.authorize(it.location, signWith = StubKey.rsa2048("kid-1", 1)) },
                "email_unverified" to { stub.authorize(it.location, mapOf("email_verified" to false)) },
                "domain_not_admitted" to { stub.authorize(it.location, mapOf("email" to "who@other.sso.test")) },
            )
            for ((expected, authorize) in cases) {
                val attempt = admin.client.startTest(revision)
                withAuditCapture { audit ->
                    val callback = browser.callback(attempt.cookie, authorize(attempt))
                    assertEquals(expected, callback.outcome())
                    assertTrue(callback.clearsCookie())
                    val event = audit.tests().single()
                    assertEquals(false, event["ok"])
                    assertEquals(false, event["inUseChanged"])
                    assertEquals(expected, event["problem"])
                    assertEquals("127.0.0.1", event["issuerHost"])
                    assertEquals(
                        setOf("byUserId", "ok", "inUseChanged", "problem", "issuerHost"),
                        event.keys,
                        "nothing of who signed in",
                    )
                }
                assertEquals(NOTHING_IN_USE, inUse(), expected)
                assertEquals(revision, revision())
            }
            // The same settings and an admitted identity pass.
            val attempt = admin.client.startTest(revision)
            val query = stub.authorize(attempt.location, mapOf("email" to "who@admitted.sso.test"))
            assertEquals("ok", browser.callback(attempt.cookie, query).outcome())
        }
    }

    @Test
    fun `a wrong client secret is told as a refused exchange and leaves what is in use`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val browser = browser()
            val first = admin.client.startTest()
            val passed = stub.authorize(first.location)
            assertEquals("ok", browser.callback(first.cookie, passed).outcome())
            val used = inUse()
            // A repeat after a pass finds the row a revision on: expired, and the cookie goes.
            val repeated = browser.callback(first.cookie, passed)
            assertEquals("expired", repeated.outcome())
            assertTrue(repeated.clearsCookie())

            val revision = admin.save(stub, clientSecret = "not-the-secret-of-the-client")
            val attempt = admin.client.startTest()
            val query = stub.authorize(attempt.location)
            val callback = browser.callback(attempt.cookie, query)
            assertEquals("token_refused", callback.outcome())
            assertTrue(callback.clearsCookie())
            assertEquals(used, inUse())
            assertEquals(revision, revision())

            // The same callback again reaches no token endpoint, and leaves the cookie alone.
            val requests = stub.tokenRequests.size
            val replay = browser.callback(attempt.cookie, query)
            assertEquals("failed", replay.outcome())
            assertFalse(replay.clearsCookie())
            assertEquals(requests, stub.tokenRequests.size)
        }
    }

    @Test
    fun `a passed test cannot be replayed`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val browser = browser()
            val attempt = admin.client.startTest()
            val query = stub.authorize(attempt.location)
            assertEquals("ok", browser.callback(attempt.cookie, query).outcome())
            val used = inUse()

            assertEquals("expired", browser.callback(attempt.cookie, query).outcome())
            assertEquals(1, stub.tokenRequests.size)
            assertEquals(used, inUse())
        }
    }

    @Test
    fun `the state comes before the provider's error, and only the attempt's own request ends it`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            val revision = admin.save(stub)
            val browser = browser()
            val attempt = admin.client.startTest()
            val state = stateOf(attempt)

            withAuditCapture { audit ->
                for (query in listOf("error=access_denied&state=forged", "code=planted&state=forged", "code=planted")) {
                    val forged = browser.callback(attempt.cookie, query)
                    assertEquals("failed", forged.outcome(), query)
                    assertTrue(forged.setCookie().none { it.name == COOKIE }, query)
                }
                val noCode = browser.callback(attempt.cookie, "state=$state")
                assertEquals("failed", noCode.outcome())
                assertTrue(noCode.setCookie().none { it.name == COOKIE })

                val cancelled = browser.callback(attempt.cookie, "error=access_denied&state=$state")
                assertEquals("cancelled", cancelled.outcome())
                assertTrue(cancelled.clearsCookie())
                val refused = browser.callback(attempt.cookie, "error=a-text-of-the-provider&state=$state")
                assertEquals("provider_error", refused.outcome())
                assertEquals(
                    listOf("failed", "failed", "failed", "failed", "cancelled", "provider_error"),
                    audit.tests().map { it["problem"] },
                )
                assertTrue(audit.tests().none { event -> event.values.any { "a-text-of-the-provider" in it.toString() } })
            }
            assertEquals(NOTHING_IN_USE, inUse())
            assertEquals(revision, revision())
            assertTrue(stub.tokenRequests.isEmpty())
            // None of those used the state up.
            assertEquals("ok", browser.callback(attempt.cookie, stub.authorize(attempt.location)).outcome())
        }
    }

    @Test
    fun `a change while the browser is at the provider sends the code to nobody`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val browser = browser()
            val changes = listOf<Pair<String, suspend () -> Unit>>(
                "a save" to { admin.save(stub, label = "Another") },
                "another public address" to {
                    ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = 'https://moved.sso.test'")
                },
                "no public address" to { ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = NULL") },
                // Outside the application, so without a new revision: the mark of the attempt tells.
                "scopes written with SQL" to { ScheduledCopyDatabase.sql("UPDATE sso_settings SET scopes = 'openid email'") },
                "a secret that no longer opens" to { ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_id = 'x'") },
            )
            for ((change, make) in changes) {
                ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")
                admin.save(stub)
                val attempt = admin.client.startTest()
                val query = stub.authorize(attempt.location)
                make()

                withAuditCapture { audit ->
                    val callback = browser.callback(attempt.cookie, query)
                    assertEquals("expired", callback.outcome(), change)
                    assertTrue(callback.clearsCookie(), change)
                    assertEquals("expired", audit.tests().single()["problem"])
                    assertNull(audit.tests().single()["issuerHost"])
                }
                assertTrue(stub.tokenRequests.isEmpty(), change)
                assertEquals(NOTHING_IN_USE, inUse(), change)
            }
        }
    }

    @Test
    fun `a starter who is no longer the same administrator ends the test before the code is sent`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val saver = signedIn()
            saver.save(stub)
            val browser = browser()
            val changes = listOf(
                "demoted" to "\"role\" = 'USER', auth_version = auth_version + 1",
                "another password" to "auth_version = auth_version + 1",
                "deleted" to "marked_as_deleted = TRUE",
                "role changed with SQL" to "\"role\" = 'USER'",
            )
            for ((change, set) in changes) {
                val starter = signedIn()
                val attempt = starter.client.startTest()
                val query = stub.authorize(attempt.location)
                ScheduledCopyDatabase.sql("UPDATE users SET $set WHERE id = ${starter.id}")

                val callback = browser.callback(attempt.cookie, query)
                assertEquals("not_administrator", callback.outcome(), change)
                assertTrue(callback.clearsCookie(), change)
                assertTrue(stub.tokenRequests.isEmpty(), change)
                assertEquals(NOTHING_IN_USE, inUse(), change)
            }
        }
    }

    @Test
    fun `signing out of the session a test was started in ends the test`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val (admin, _) = signedInWithTokens()
            admin.save(stub)
            val attempt = admin.client.startTest()
            val query = stub.authorize(attempt.location)
            assertEquals(HttpStatusCode.NoContent, admin.client.post("/api/v1/logout").status)

            withAuditCapture { audit ->
                val callback = browser().callback(attempt.cookie, query)
                assertEquals("not_administrator", callback.outcome())
                assertTrue(callback.clearsCookie())
                assertEquals("not_administrator", audit.tests().single()["problem"])
            }
            assertTrue(stub.tokenRequests.isEmpty())
            assertEquals(NOTHING_IN_USE, inUse())
        }
    }

    @Test
    fun `a refresh of the tokens during a test keeps the session and the test`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val (admin, session) = signedInWithTokens()
            admin.save(stub)
            val attempt = admin.client.startTest()
            val id = value("SELECT id FROM auth_sessions WHERE user_id = ${admin.id}")

            val refreshed = jsonClient().postJson("/api/v1/refresh", RefreshRequest(session.refreshToken))
            assertEquals(HttpStatusCode.OK, refreshed.status)
            assertEquals(id, value("SELECT id FROM auth_sessions WHERE user_id = ${admin.id}"))

            assertEquals("ok", browser().callback(attempt.cookie, stub.authorize(attempt.location)).outcome())
        }
    }

    @Test
    fun `a callback whose browser has left still records the pass and its audit event`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val attempt = admin.client.startTest()
            val answer = stub.authorize(attempt.location)
            val opened = assertNotNull(SsoStateCookie(application.attributes[JwtConfigKey].secret).open(attempt.cookie))
            val mark = assertNotNull(opened.test)
            val code = answer.substringAfter("code=").substringBefore('&')
            val test = application.attributes[SsoSettingsTestKey]
            val asked = stub.discoveryFetches.get()
            val release = CountDownLatch(1)
            stub.onDiscovery = { release.await(EVENT_LIMIT.inWholeSeconds, TimeUnit.SECONDS) }

            withAuditCapture { audit ->
                coroutineScope {
                    // As the handler of a request, which is cancelled while the provider is asked.
                    val handler = launch(Dispatchers.Default) { test.callback(opened, mark, code, stateOf(attempt), error = null) }
                    try {
                        withTimeout(EVENT_LIMIT) { while (stub.discoveryFetches.get() == asked) delay(20.milliseconds) }
                        handler.cancel()
                    } finally {
                        release.countDown()
                    }
                    withTimeout(EVENT_LIMIT) { handler.join() }
                    assertTrue(handler.isCancelled)
                }
                assertEquals(true, audit.tests().single()["ok"])
            }
            assertEquals(1, stub.tokenRequests.size)
            assertNotEquals(NOTHING_IN_USE, inUse())
        }
    }

    @Test
    fun `a start that is cancelled gives the turn back`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            val revision = admin.save(stub)
            val session = value("SELECT id FROM auth_sessions WHERE user_id = ${admin.id}")
            val test = application.attributes[SsoSettingsTestKey]
            val release = CountDownLatch(1)
            stub.onDiscovery = { release.await(EVENT_LIMIT.inWholeSeconds, TimeUnit.SECONDS) }
            try {
                coroutineScope {
                    val start = launch(Dispatchers.Default) { test.start(revision, admin.id, session, adminAuthVersion = 0) }
                    withTimeout(EVENT_LIMIT) { while (stub.discoveryFetches.get() == 0) delay(20.milliseconds) }
                    // The provider still holds its answer.
                    withTimeout(EVENT_LIMIT) { start.cancelAndJoin() }
                }
            } finally {
                release.countDown()
            }
            stub.onDiscovery = null

            admin.client.startTest(revision)
        }
    }

    @Test
    fun `every call of a test goes through its own client, not the one people sign in through`() = testApplication {
        StubIdp().use { stub ->
            started(stub, signInClient = noRoom())
            val admin = signedIn()
            admin.save(stub)
            val attempt = admin.client.startTest()

            assertEquals("ok", browser().callback(attempt.cookie, stub.authorize(attempt.location)).outcome())
        }
    }

    @Test
    fun `a call that finds no room in the pool is a provider that could not be reached`() = testApplication {
        StubIdp().use { stub ->
            started(stub, testClient = noRoom())
            val admin = signedIn()
            admin.save(stub)

            admin.refused(SsoTestProblem.UNREACHABLE, "127.0.0.1", "a full pool")
            assertEquals(0, stub.discoveryFetches.get())
        }
    }

    @Test
    fun `a test's callback whose cookie is past its ten minutes ends as a failed sign-in`() = testApplication {
        StubIdp().use { stub ->
            val gate = TestSsoGate(ssoNow(stub))
            val clock = MovableClock()
            started(stub, gate = gate, clock = clock)
            val admin = signedIn()
            admin.save(stub)
            val attempt = admin.client.startTest()
            val query = stub.authorize(attempt.location)
            clock.advanceSeconds(601)

            withAuditCapture { audit ->
                // Nothing tells the server that it was a test: it is a sign-in without an attempt, on or off.
                val on = browser().callback(attempt.cookie, query)
                assertEquals("/login#sso_error=expired", on.headers[HttpHeaders.Location])
                gate.value = null
                val off = browser().callback(attempt.cookie, query)
                assertEquals("/login#sso_error=failed", off.headers[HttpHeaders.Location])
                assertEquals(emptyList(), audit.tests())
            }
            assertTrue(stub.tokenRequests.isEmpty())
            assertEquals(NOTHING_IN_USE, inUse())
        }
    }

    @Test
    fun `what changes while the provider is asked is judged again when the pass is recorded`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val saver = signedIn()
            saver.save(stub)
            val browser = browser()
            val meanwhile = listOf<Triple<String, String, (UInt) -> Unit>>(
                Triple("a save", "expired") { _ ->
                    ScheduledCopyDatabase.sql("UPDATE sso_settings SET revision = revision + 1")
                },
                Triple("another public address", "expired") { _ ->
                    ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = 'https://moved.sso.test'")
                },
                Triple("a demotion", "not_administrator") { id -> demote(id) },
                Triple("a sign-out", "not_administrator") { id ->
                    ScheduledCopyDatabase.sql("DELETE FROM auth_sessions WHERE user_id = $id")
                },
            )
            for ((change, expected, make) in meanwhile) {
                ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")
                val starter = signedIn()
                val attempt = starter.client.startTest()
                val query = stub.authorize(attempt.location)
                // The discovery of the callback: after the first reading of the row and of the account, before the exchange.
                stub.onDiscovery = { make(starter.id) }
                val requests = stub.tokenRequests.size

                assertEquals(expected, browser.callback(attempt.cookie, query).outcome(), change)
                stub.onDiscovery = null
                assertEquals(requests + 1, stub.tokenRequests.size, change)
                assertEquals(NOTHING_IN_USE, inUse(), change)
            }
        }
    }

    @Test
    fun `a row that is held when the pass is recorded is a failed test, not an error`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            val revision = admin.save(stub)
            val attempt = admin.client.startTest()
            ScheduledCopyDatabase.connect().use { db ->
                db.autoCommit = false
                db.createStatement().use { it.execute("SELECT id FROM sso_settings WHERE id = 1 FOR UPDATE") }
                try {
                    assertEquals("failed", browser().callback(attempt.cookie, stub.authorize(attempt.location)).outcome())
                } finally {
                    db.rollback()
                }
            }
            assertEquals(NOTHING_IN_USE, inUse())
            assertEquals(revision, revision())
        }
    }

    @Test
    fun `a provider that cannot be asked at the callback is unavailable`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val attempt = admin.client.startTest()
            val query = stub.authorize(attempt.location)
            stub.discoveryStatus = 500

            assertEquals("unavailable", browser().callback(attempt.cookie, query).outcome())
            assertTrue(stub.tokenRequests.isEmpty())
            assertEquals(NOTHING_IN_USE, inUse())
        }
    }

    @Test
    fun `of two tests in one browser the later one's cookie is there, and of two administrators the first to pass wins`() =
        testApplication {
            StubIdp().use { stub ->
                started(stub)
                val admin = signedIn()
                val other = signedIn()
                admin.save(stub)
                val browser = browser()

                val first = admin.client.startTest()
                val second = admin.client.startTest()
                val overtaken = browser.callback(second.cookie, stub.authorize(first.location))
                assertEquals("failed", overtaken.outcome())
                assertTrue(overtaken.setCookie().none { it.name == COOKIE })
                assertEquals("ok", browser.callback(second.cookie, stub.authorize(second.location)).outcome())

                val mine = admin.client.startTest()
                val theirs = other.client.startTest()
                assertEquals("ok", browser.callback(mine.cookie, stub.authorize(mine.location)).outcome())
                val requests = stub.tokenRequests.size
                assertEquals("expired", browser.callback(theirs.cookie, stub.authorize(theirs.location)).outcome())
                assertEquals(requests, stub.tokenRequests.size)
                assertEquals(admin.id.toString(), value("SELECT tested_by FROM sso_settings"))
            }
        }

    @Test
    fun `a test cookie signs nobody in, and a sign-in cookie cannot be made a test or a test a sign-in`() = testApplication {
        StubIdp().use { stub ->
            // In use are exactly the values under test, so that the two kinds of cookie bear the same mark.
            started(stub, gate = TestSsoGate(ssoNow(stub, redirectUri = REDIRECT)))
            val admin = signedIn()
            admin.save(stub)
            val browser = browser()
            val test = admin.client.startTest()
            val real = browser.signIn(stub)
            val code = assertNotNull(real.code)

            // With the cookie of a test the exchange is the uniform 401, and the code is not used up.
            withAuditCapture { audit ->
                assertEquals(HttpStatusCode.Unauthorized, browser.exchange(code, test.cookie).status)
                assertNotNull(failureOf(audit, "handoff_invalid"))
            }
            assertEquals(HttpStatusCode.OK, browser.exchange(code, real.attempt.cookie).status)

            // The cookie of a sign-in is a sign-in: no test, and nothing in use.
            withAuditCapture { audit ->
                assertNotNull(browser.signIn(stub).code)
                assertEquals(emptyList(), audit.tests())
            }
            assertEquals(NOTHING_IN_USE, inUse())

            // The mark of a test is under the signature: added or taken away, the cookie is no cookie.
            val pending = browser.start()
            val mark = """{"adminId":${admin.id},"sessionId":"a-session","adminAuthVersion":0,"revision":${revision()},""" +
                """"redirectUri":"$REDIRECT"}"""
            val added = resealed(pending.cookie, payload(pending.cookie).dropLast(1) + ",\"test\":$mark}")
            val refused = browser.callback(added, stub.authorize(pending.location))
            assertEquals("/login#sso_error=expired", refused.headers[HttpHeaders.Location])
            val stripped = resealed(test.cookie, payload(test.cookie).substringBefore(",\"test\":") + "}")
            assertNotEquals(payload(test.cookie), payload(stripped))
            val ignored = browser.callback(stripped, stub.authorize(test.location))
            assertEquals("/login#sso_error=expired", ignored.headers[HttpHeaders.Location])
            assertEquals(NOTHING_IN_USE, inUse())
        }
    }

    @Test
    fun `the file of the test sign-in names nothing that creates, links or signs in`() {
        val source = Path.of("src/main/kotlin/auth/sso/SsoSettingsTest.kt").readText()
        for (name in listOf("SsoAccounts", "SsoHandoffs", "SsoFlow", "AuthSessionService", "UserService", "authResponse")) {
            assertFalse(name in source, "$name in the test sign-in (security.md)")
        }
    }

    @Test
    fun `only an administrator starts a test, whatever is sent`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val person = signedIn(UserRole.USER)
            val admin = signedIn()
            val revision = admin.save(stub)
            val key = application.attributes[IntegrationClientServiceKey]
                .create("sso-test-probe ${UUID.randomUUID()}", admin.id, IntegrationScope.TRUSTED).apiKey
            val anonymous = jsonClient()

            withAuditCapture { audit ->
                for (body in listOf("{", "{}", """{"revision":$revision}""", """{"revision":"x"}""")) {
                    assertEquals(HttpStatusCode.Forbidden, person.client.testRaw(body).status, body)
                    assertEquals(HttpStatusCode.Unauthorized, anonymous.testRaw(body).status, body)
                    val byKey = anonymous.post(TEST_PATH) {
                        bearerAuth(key)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.Unauthorized, byKey.status, body)
                }
                for (body in listOf("{", "{}", """{"revision":$revision,"issuer":"https://elsewhere.sso.test"}""")) {
                    assertEquals(HttpStatusCode.BadRequest, admin.client.testRaw(body).status, body)
                }
                assertEquals(emptyList(), audit.tests())
            }
            assertEquals(0, stub.discoveryFetches.get())

            val old = admin.client.requestTest(revision - 1)
            assertEquals(HttpStatusCode.Conflict, old.status)
            assertEquals("urn:hypatia:sso-settings-changed", old.body<ProblemDetail>().type)
            assertNull(old.attemptCookie())
            assertEquals(0, stub.discoveryFetches.get())
        }
    }

    /** A start that does not go: the answer, no cookie, and its audit event. */
    private suspend fun Administrator.refused(problem: SsoTestProblem, host: String?, case: String = problem.name) {
        val revision = client.state().revision
        withAuditCapture { audit ->
            val response = client.requestTest(revision)
            assertEquals(HttpStatusCode.OK, response.status, case)
            val body = response.body<SsoTestResponse>()
            assertEquals(problem, body.problem, case)
            assertNull(body.authorizationUrl, case)
            assertNull(response.attemptCookie(), case)
            val expected = mutableMapOf<String, Any?>(
                "byUserId" to id.toLong(),
                "ok" to false,
                "inUseChanged" to false,
                "problem" to problem.name,
            )
            if (host != null) expected["issuerHost"] = host
            assertEquals(listOf<Map<String, Any?>>(expected), audit.tests(), case)
        }
    }

    @Test
    fun `settings that are not whole or cannot be used start nothing and call nobody`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.refused(SsoTestProblem.INCOMPLETE, null, "nothing saved")
            admin.save(stub)

            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = NULL")
            admin.refused(SsoTestProblem.NO_PUBLIC_ADDRESS, "127.0.0.1")
            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")

            ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_id = 'changed-with-sql'")
            admin.refused(SsoTestProblem.SECRET_UNREADABLE, "127.0.0.1")

            ScheduledCopyDatabase.sql("UPDATE sso_settings SET scopes = 'email'")
            admin.refused(SsoTestProblem.INCOMPLETE, "127.0.0.1", "scopes without openid")
            ScheduledCopyDatabase.sql("UPDATE sso_settings SET scopes = 'openid'")

            ScheduledCopyDatabase.sql("UPDATE sso_settings SET issuer = 'https://169.254.169.254/realms/a'")
            admin.refused(SsoTestProblem.HOST_NOT_ALLOWED, "169.254.169.254")
            assertEquals(0, stub.discoveryFetches.get())

            // The same row in another mode: an issuer of development is not one of production.
            ScheduledCopyDatabase.sql("UPDATE sso_settings SET issuer = 'http://idp.sso.test/realms/a'")
            val production = SsoSettingsService(ScheduledCopyDatabase.database, FieldCipher(strongEncryptionKey()), false)
            val entered = assertIs<SsoEntered.Unusable>(production.entered())
            assertEquals(SsoTestProblem.HOST_NOT_ALLOWED, entered.problem)
        }
    }

    @Test
    fun `a provider that cannot be used is told at the start, by what went wrong`() = testApplication {
        StubIdp().use { stub ->
            started(stub, timeout = Duration.ofSeconds(3))
            val admin = signedIn()
            admin.save(stub)
            val overrides = listOf(
                Triple("token_endpoint", "https://169.254.169.254/token", SsoTestProblem.HOST_NOT_ALLOWED),
                Triple("token_endpoint", "https://2852039166/token", SsoTestProblem.HOST_NOT_ALLOWED),
                Triple("token_endpoint", "https://${StubIdp.REFUSED_NAME}/token", SsoTestProblem.HOST_NOT_ALLOWED),
                Triple("jwks_uri", "https://${StubIdp.REFUSED_NAME}/keys", SsoTestProblem.HOST_NOT_ALLOWED),
                Triple("jwks_uri", "https://[fe80::1]/keys", SsoTestProblem.HOST_NOT_ALLOWED),
                Triple("token_endpoint", "https://$UNKNOWN_NAME/token", SsoTestProblem.UNREACHABLE),
                Triple("token_endpoint", "https://$BROKEN_NAME/token", SsoTestProblem.INTERNAL_FAILURE),
                Triple("token_endpoint", "ftp://idp.sso.test/token", SsoTestProblem.DISCOVERY_INVALID),
            )
            for ((member, endpoint, problem) in overrides) {
                stub.discoveryOverrides = mapOf(member to endpoint)
                admin.refused(problem, "127.0.0.1", endpoint)
            }
            assertEquals(0, stub.jwksFetches.get(), "the keys are not asked at a start")

            stub.discoveryOverrides = emptyMap()
            stub.discoveryStatus = 500
            admin.refused(SsoTestProblem.DISCOVERY_INVALID, "127.0.0.1", "discovery answers 500")
            stub.discoveryStatus = 200
            stub.discoveryIssuer = "https://elsewhere.sso.test"
            admin.refused(SsoTestProblem.DISCOVERY_INVALID, "127.0.0.1", "another issuer")
        }
    }

    @Test
    fun `an unreachable or silent provider is told apart`() = testApplication {
        StubIdp().use { stub ->
            started(stub, timeout = Duration.ofSeconds(1))
            val admin = signedIn()
            // Nothing listens on the reserved port 1.
            admin.save(stub, issuer = "https://127.0.0.1:1/realms/a")
            admin.refused(SsoTestProblem.UNREACHABLE, "127.0.0.1")

            admin.save(stub)
            stub.discoveryOverrides = mapOf("padding" to "x".repeat(MAX_FETCH_BYTES))
            admin.refused(SsoTestProblem.UNREACHABLE, "127.0.0.1", "more than is read")
            stub.discoveryOverrides = emptyMap()

            val release = CountDownLatch(1)
            stub.onDiscovery = { release.await(EVENT_LIMIT.inWholeSeconds, TimeUnit.SECONDS) }
            try {
                admin.refused(SsoTestProblem.TIMEOUT, "127.0.0.1")
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `one start at a time calls a provider, and ten a minute`() = testApplication {
        StubIdp().use { stub ->
            val clock = MovableClock()
            val elapsed = AtomicLong()
            started(stub, clock = clock, elapsed = elapsed::get)
            val admin = signedIn()
            val revision = admin.save(stub)

            val release = CountDownLatch(1)
            stub.onDiscovery = { release.await(EVENT_LIMIT.inWholeSeconds, TimeUnit.SECONDS) }
            coroutineScope {
                val first = async { admin.client.requestTest(revision) }
                try {
                    withTimeout(EVENT_LIMIT) { while (stub.discoveryFetches.get() == 0) delay(20.milliseconds) }
                    val second = admin.client.requestTest(revision)
                    assertEquals(HttpStatusCode.TooManyRequests, second.status)
                    assertEquals("5", second.headers[HttpHeaders.RetryAfter])
                } finally {
                    release.countDown()
                }
                assertEquals(HttpStatusCode.OK, first.await().status)
            }
            stub.onDiscovery = null

            repeat(9) { admin.client.startTest(revision) }
            val limited = admin.client.requestTest(revision)
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertNotNull(limited.headers[HttpHeaders.RetryAfter]).toInt().also { assertTrue(it in 1..60, "$it") }
            assertNull(limited.attemptCookie())
            assertEquals(10, stub.discoveryFetches.get())

            // One that calls nobody is not held back by the count.
            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = NULL")
            admin.refused(SsoTestProblem.NO_PUBLIC_ADDRESS, "127.0.0.1")
            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")

            // The wall clock does not count: set a minute on, it frees nothing.
            clock.advanceSeconds(61)
            assertEquals(HttpStatusCode.TooManyRequests, admin.client.requestTest(revision).status)
            elapsed.addAndGet(61_000)
            admin.client.startTest(revision)
        }
    }

    @Test
    fun `no answer, log line or audit event holds the secret, the code or a token`() = testApplication {
        StubIdp().use { stub ->
            started(stub)
            val admin = signedIn()
            admin.save(stub)
            val browser = browser()
            val secrets = mutableListOf(
                stub.clientSecret,
                URLEncoder.encode(stub.clientSecret, Charsets.UTF_8),
                // A member of the token endpoint's answer, and who signs in at the provider.
                "access_token",
                "subject-of-the-test",
                "person-of-the-test",
                "a-text-of-the-provider",
            )
            val answers = mutableListOf<String>()
            suspend fun note(response: HttpResponse) {
                answers += response.bodyAsText()
                answers += response.headers.entries().joinToString { "${it.key}=${it.value}" }
            }
            val capture = LogCapture(Logger.ROOT_LOGGER_NAME)
            try {
                // A refused exchange, then a pass.
                val refused: Pair<Int, String> = 400 to """{"error":"invalid_grant","error_description":"a-text-of-the-provider"}"""
                for (override in listOf(refused, null)) {
                    stub.tokenOverride = override
                    val response = admin.client.requestTest(admin.client.state().revision)
                    note(response)
                    val location = assertNotNull(response.body<SsoTestResponse>().authorizationUrl)
                    val idToken = stub.mint(
                        mapOf(
                            "iss" to stub.issuer,
                            "aud" to stub.clientId,
                            "sub" to "subject-of-the-test",
                            "email" to "person-of-the-test@sso.test",
                            "email_verified" to true,
                            "nonce" to StubIdp.queryOf(location).getValue("nonce"),
                        ),
                    )
                    val query = stub.authorize(location, rawIdToken = idToken)
                    secrets += idToken
                    secrets += query.substringAfter("code=").substringBefore('&')
                    note(browser.callback(assertNotNull(response.attemptCookie()), query))
                }
                secrets += stub.tokenRequests.mapNotNull { it.form["code_verifier"] }
                secrets += stub.tokenRequests.mapNotNull { it.authorization?.removePrefix("Basic ") }
                note(admin.client.get(SETTINGS_PATH))
            } finally {
                capture.detach()
            }
            val logged = capture.text() + capture.events.joinToString { event: ILoggingEvent ->
                event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
            }
            assertTrue(capture.events.any { it.message == SETTINGS_TESTED }, "the capture saw the audit trail")
            assertNotNull(admin.client.state().inUse, "the second round passed")
            for (secret in secrets) {
                assertTrue(answers.none { secret in it }, "in an answer")
                assertFalse(secret in logged, "in a log line or an audit event")
            }
            val row = value("SELECT row_to_json(s) FROM sso_settings s")
            assertTrue(secrets.none { it in row }, "in the row")
        }
    }
}
