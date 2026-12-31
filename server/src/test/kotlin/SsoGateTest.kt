package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.LogoutResponse
import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.auth.sso.SsoSignOutDeadlineKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.setCookie
import io.ktor.server.application.log
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val OPTIONS = "/api/v1/login/options"

/**
 * The settings of single sign-on are asked of the gate at every use (`SsoGate`): what a change of them, a switch-off or a gate that
 * cannot answer does to a sign-in and a sign-out that are under way. Rules: `.claude/docs/security.md` "SSO login (OIDC)".
 */
class SsoGateTest {

    private suspend fun HttpClient.logout(session: LoginResponse): HttpResponse =
        post("/api/v1/logout") { header(HttpHeaders.Authorization, "Bearer ${session.token}") }

    private fun advertiseSignOut(stub: StubIdp) {
        stub.discoveryOverrides = mapOf("end_session_endpoint" to "${stub.issuer}/v1/logout")
    }

    private fun LogCapture.signOutOf(session: LoginResponse): String? = events
        .single { it.message == "logout" && it.hasKeyValue("userId", session.userId.toLong()) }
        .keyValuePairs.orEmpty().firstOrNull { it.key == "sso" }?.value?.toString()

    @Test
    fun `the gate over the configuration signs in with every configured value`() = testApplication {
        StubIdp().use { stub ->
            advertiseSignOut(stub)
            configureApp(
                "sso.enabled" to "true",
                "sso.label" to "Configured ID",
                "sso.issuer" to stub.issuer,
                "sso.clientId" to stub.clientId,
                "sso.clientSecret" to stub.clientSecret,
                "sso.redirectUri" to REDIRECT_URI,
                "sso.postLogoutRedirectUri" to "http://localhost:8092/signed-out",
                "sso.scopes" to "openid email",
                "sso.allowedEmailDomains" to "allowed.test",
            )
            application { attributes.put(SsoHttpKey, stub.http()) }
            startApplication()
            val browser = browser()

            assertEquals("Configured ID", browser.get(OPTIONS).body<LoginOptionsResponse>().sso?.label)
            val query = StubIdp.queryOf(browser.start().location)
            assertEquals("openid email", query["scope"])
            assertEquals(REDIRECT_URI, query["redirect_uri"])
            browser.assertRefused(browser.signIn(stub, mapOf("email" to "someone@other.test")), "not_allowed")

            val session = browser.signInAndExchange(stub, mapOf("email" to "${UUID.randomUUID()}@allowed.test"))
            val url = jsonClient().logout(session).body<LogoutResponse>().endSessionUrl
            assertEquals("http://localhost:8092/signed-out", StubIdp.queryOf(url)["post_logout_redirect_uri"])
        }
    }

    @Test
    fun `each request asks the gate once`() = testApplication {
        StubIdp().use { stub ->
            advertiseSignOut(stub)
            val gate = TestSsoGate(ssoNow(stub))
            ssoApp(stub, gate = gate)
            val browser = browser()
            fun askedSince(before: Int) = gate.asked.get() - before

            var before = gate.asked.get()
            browser.get(OPTIONS)
            assertEquals(1, askedSince(before), "options")
            before = gate.asked.get()
            val attempt = browser.start()
            assertEquals(1, askedSince(before), "start")
            before = gate.asked.get()
            val callback = browser.callback(attempt.cookie, stub.authorize(attempt.location))
            assertEquals(1, askedSince(before), "callback")
            val code = callback.headers[HttpHeaders.Location].orEmpty().substringAfter("#code=")
            before = gate.asked.get()
            val session = browser.exchange(code, attempt.cookie).body<LoginResponse>()
            assertEquals(1, askedSince(before), "exchange")
            before = gate.asked.get()
            assertEquals(HttpStatusCode.OK, jsonClient().logout(session).status)
            assertEquals(1, askedSince(before), "logout")
        }
    }

    @Test
    fun `another issuer, client ID, scopes or redirect address between start and callback ends the attempt as expired`() =
        testApplication {
            StubIdp().use { stub ->
                StubIdp().use { other ->
                    val gate = TestSsoGate(ssoNow(stub))
                    ssoApp(stub, gate = gate, alsoTrusting = listOf(other))
                    val browser = browser()
                    val changes = mapOf(
                        "issuer" to ssoNow(other),
                        "client ID" to ssoNow(stub, clientId = "another-client"),
                        "scopes" to ssoNow(stub, scopes = "openid email"),
                        "redirect address" to ssoNow(stub, redirectUri = "https://other.example.com/api/v1/login/sso/callback"),
                    )
                    changes.forEach { (what, changed) ->
                        gate.value = ssoNow(stub)
                        val attempt = browser.start()
                        val query = stub.authorize(attempt.location)
                        gate.value = changed
                        withAuditCapture { audit ->
                            // Somebody else's callback still proves nothing about the attempt and leaves its cookie alone.
                            val forged = browser.callback(attempt.cookie, "code=c&state=forged")
                            assertEquals("/login#sso_error=failed", forged.headers[HttpHeaders.Location], what)
                            assertTrue(forged.setCookie().none { it.name == COOKIE }, what)

                            val callback = browser.callback(attempt.cookie, query)
                            assertEquals("/login#sso_error=expired", callback.headers[HttpHeaders.Location], what)
                            assertNotNull(failureOf(audit, "settings_changed"), what)
                            assertTrue(callback.setCookie().any { it.name == COOKIE && it.maxAge == 0 }, what)
                        }
                    }
                    assertTrue(stub.tokenRequests.isEmpty() && other.tokenRequests.isEmpty(), "no code reaches any provider")
                }
            }
        }

    @Test
    fun `a new client secret, label, domain list or automatic accounts disturb nobody`() = testApplication {
        StubIdp().use { stub ->
            // The secret at the start is not the provider's: the callback must use the one in effect when it comes.
            val gate = TestSsoGate(ssoNow(stub, clientSecret = "the-old-secret"))
            ssoApp(stub, gate = gate)
            val browser = browser()
            // An account that exists: with automatic accounts off nobody else would be let in once the flow reads that switch.
            val email = "${UUID.randomUUID()}@allowed.test"
            val id = TestUsers.seed(email = email, password = "password-1234", role = UserRole.USER)
            val attempt = browser.start()
            gate.value = ssoNow(stub, label = "Renamed", allowedEmailDomains = setOf("sso.test", "allowed.test"), autoProvision = false)
            val query = stub.authorize(attempt.location, mapOf("email" to email))
            val location = browser.callback(attempt.cookie, query).headers[HttpHeaders.Location].orEmpty()
            assertTrue(location.startsWith("/login/sso#code="), location)
            val exchange = browser.exchange(location.substringAfter("#code="), attempt.cookie)
            assertEquals(HttpStatusCode.OK, exchange.status)
            assertEquals(id, exchange.body<LoginResponse>().userId)
        }
    }

    @Test
    fun `a code is not redeemed under another issuer, client ID, scopes or redirect address, and is under a new secret or label`() =
        testApplication {
            StubIdp().use { stub ->
                StubIdp().use { other ->
                    val gate = TestSsoGate(ssoNow(stub))
                    ssoApp(stub, gate = gate)
                    val browser = browser()
                    val issued = browser.signIn(stub)
                    val code = assertNotNull(issued.code)
                    val changes = mapOf(
                        "issuer" to ssoNow(other),
                        "client ID" to ssoNow(stub, clientId = "another-client"),
                        "scopes" to ssoNow(stub, scopes = "openid email"),
                        "redirect address" to ssoNow(stub, redirectUri = "https://other.example.com/api/v1/login/sso/callback"),
                    )
                    changes.forEach { (what, changed) ->
                        gate.value = changed
                        withAuditCapture { audit ->
                            assertEquals(HttpStatusCode.Unauthorized, browser.exchange(code, issued.attempt.cookie).status, what)
                            assertNotNull(failureOf(audit, "settings_changed"), what)
                        }
                    }
                    // Not used up by any of those; and these three change nothing about whom the code was issued for.
                    gate.value = ssoNow(stub, clientSecret = "a-new-secret", label = "Renamed", allowedEmailDomains = setOf("else.test"))
                    assertEquals(HttpStatusCode.OK, browser.exchange(code, issued.attempt.cookie).status)
                }
            }
        }

    @Test
    fun `while off there is no button, start is 404, a callback fails and a code is not redeemed`() = testApplication {
        StubIdp().use { stub ->
            advertiseSignOut(stub)
            val on = ssoNow(stub)
            val gate = TestSsoGate(on)
            ssoApp(stub, gate = gate)
            val browser = browser()
            val session = browser.signInAndExchange(stub)
            val issued = browser.signIn(stub)
            val code = assertNotNull(issued.code)
            val pending = browser.start()
            val query = stub.authorize(pending.location)
            val tokenRequests = stub.tokenRequests.size
            gate.value = null

            assertNull(browser.get(OPTIONS).body<LoginOptionsResponse>().sso)
            assertEquals(HttpStatusCode.NotFound, browser.get(START).status)
            withAuditCapture { audit ->
                val callback = browser.callback(pending.cookie, query)
                assertEquals(HttpStatusCode.Found, callback.status)
                assertEquals("/login#sso_error=failed", callback.headers[HttpHeaders.Location])
                assertTrue(callback.setCookie().none { it.name == COOKIE })
                assertEquals("/login#sso_error=failed", browser.callback(null, "state=x").headers[HttpHeaders.Location])
                assertEquals(HttpStatusCode.Unauthorized, browser.exchange(code, issued.attempt.cookie).status)
                assertEquals(3, audit.events.count { it.message == "login.sso_failure" && it.hasKeyValue("reason", "sso_off") })
                assertEquals(HttpStatusCode.NoContent, jsonClient().logout(session).status)
                assertEquals("unsupported", audit.signOutOf(session))
            }
            assertEquals(tokenRequests, stub.tokenRequests.size)

            // The refused code was not used up: it still redeems within its minute once single sign-on is on again.
            gate.value = on
            assertEquals(HttpStatusCode.OK, browser.exchange(code, issued.attempt.cookie).status)
        }
    }

    @Test
    fun `a gate that cannot answer fails the sign-in and the provider step, never with a 500`() = testApplication {
        StubIdp().use { stub ->
            advertiseSignOut(stub)
            val gate = TestSsoGate(ssoNow(stub))
            ssoApp(stub, gate = gate)
            val browser = browser()
            val session = browser.signInAndExchange(stub)
            val issued = browser.signIn(stub)
            val pending = browser.start()
            val query = stub.authorize(pending.location)
            gate.failure = IllegalStateException("a-detail-that-is-not-logged")
            val appLog = LogCapture(application.log.name)
            try {
                val options = browser.get(OPTIONS)
                assertEquals(HttpStatusCode.OK, options.status)
                assertNull(options.body<LoginOptionsResponse>().sso)
                withAuditCapture { audit ->
                    val start = browser.get(START)
                    assertEquals(HttpStatusCode.Found, start.status)
                    assertEquals("/login#sso_error=failed", start.headers[HttpHeaders.Location])
                    val callback = browser.callback(pending.cookie, query)
                    assertEquals("/login#sso_error=failed", callback.headers[HttpHeaders.Location])
                    assertTrue(callback.setCookie().none { it.name == COOKIE })
                    assertEquals(HttpStatusCode.Unauthorized, browser.exchange(assertNotNull(issued.code), issued.attempt.cookie).status)
                    assertEquals(3, audit.events.count { it.message == "login.sso_failure" && it.hasKeyValue("reason", "internal_error") })
                    assertEquals(HttpStatusCode.NoContent, jsonClient().logout(session).status)
                    assertEquals("unavailable", audit.signOutOf(session))
                }
                val lines = appLog.events.map { it.formattedMessage }
                assertTrue(lines.any { "IllegalStateException" in it })
                assertFalse(lines.any { "a-detail-that-is-not-logged" in it })

                // The code that was refused meanwhile was not used up.
                gate.failure = null
                assertEquals(HttpStatusCode.OK, browser.exchange(assertNotNull(issued.code), issued.attempt.cookie).status)
            } finally {
                appLog.detach()
            }
        }
    }

    @Test
    fun `a gate that hangs does not hold a sign-out past its deadline`() = testApplication {
        StubIdp().use { stub ->
            advertiseSignOut(stub)
            val gate = TestSsoGate(ssoNow(stub))
            ssoApp(stub, gate = gate)
            application.attributes.put(SsoSignOutDeadlineKey, 300.milliseconds)
            val session = browser().signInAndExchange(stub)
            gate.hangs = true
            withAuditCapture { audit ->
                assertEquals(HttpStatusCode.NoContent, jsonClient().logout(session).status)
                assertEquals("unavailable", audit.signOutOf(session))
            }
        }
    }

    @Test
    fun `a token of another issuer signs out locally and is sent nowhere, and each issuer has its own discovery and keys`() =
        testApplication {
            StubIdp().use { first ->
                StubIdp().use { second ->
                    advertiseSignOut(first)
                    advertiseSignOut(second)
                    // The same key ID under another key: a key set shared by the two would refuse one of them.
                    val secondKey = StubKey.rsa2048("kid-1", 1)
                    second.published = listOf(secondKey)
                    val gate = TestSsoGate(ssoNow(first))
                    ssoApp(first, gate = gate, alsoTrusting = listOf(second))
                    val browser = browser()
                    val old = browser.signInAndExchange(first)

                    gate.value = ssoNow(second)
                    withAuditCapture { audit ->
                        assertEquals(HttpStatusCode.NoContent, jsonClient().logout(old).status)
                        assertEquals("unsupported", audit.signOutOf(old))
                    }
                    assertEquals(0, second.discoveryFetches.get(), "nothing is asked of the new provider for the old token")

                    val session = browser.signInAndExchange(second)
                    assertEquals(1, second.discoveryFetches.get())
                    assertEquals(1, second.jwksFetches.get())
                    val foreign = browser.signIn(second, authorize = { second.authorize(it.location, signWith = first.published.first()) })
                    browser.assertRefused(foreign, "failed")
                    val url = jsonClient().logout(session).body<LogoutResponse>().endSessionUrl
                    assertTrue(url.startsWith("${second.issuer}/v1/logout?"), "the token of the issuer in use goes to it")

                    gate.value = ssoNow(first)
                    browser.signInAndExchange(first)
                    assertEquals(1, first.discoveryFetches.get(), "the first issuer's own copies are still there")
                    assertEquals(1, first.jwksFetches.get())
                }
            }
        }
}
