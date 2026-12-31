package ch.nokillswit

import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.SsoGateOverrideKey
import ch.nokillswit.auth.sso.SsoNow
import ch.nokillswit.infra.fetch.OperatorHttp
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private const val FAILED = "/login#sso_error=failed"

/** What [StubIdp.REFUSED_NAME] resolves to here: an address that is refused and that reaches the stub all the same. */
private val toUnspecified: (String) -> Array<InetAddress> = { name ->
    if (name == StubIdp.REFUSED_NAME) arrayOf(InetAddress.getByName(StubIdp.UNSPECIFIED)) else InetAddress.getAllByName(name)
}

/**
 * The address rule of single sign-on through the real routes (`.claude/docs/security.md` "Operator-configured outbound HTTP"): the
 * issuer and every endpoint that its discovery names are judged, what is refused is never connected to, and the person is told no
 * more than of any other failure of the provider. The stub answers at [StubIdp.UNSPECIFIED] too and its certificate names it, so
 * that without the rule each of those calls would reach it and be counted.
 */
class SsoAddressRuleTest {
    private val capture = LogCapture("ch.nokillswit.audit")
    private var told = 0

    @AfterTest
    fun detach() {
        capture.detach()
    }

    /**
     * The one `login.sso_failure` since the last call here says that the provider was unavailable, and [failure] why: null where
     * it did answer, and then the event has no such member.
     */
    private fun assertAudited(failure: String?) {
        val events = capture.events.filter { it.message == "login.sso_failure" }
        assertEquals(++told, events.size)
        val event = events.last()
        assertTrue(event.hasKeyValue("reason", "idp_unavailable"))
        assertEquals(failure, event.keyValuePairs.singleOrNull { it.key == "failure" }?.value)
    }

    /** At start and at the callback the person is told the same, whatever the audit trail says. */
    private fun assertFailedAsUnavailable(response: HttpResponse, failure: String?) {
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals(FAILED, response.headers[HttpHeaders.Location])
        assertAudited(failure)
    }

    @Test
    fun `an issuer on a refused address is never called, written out or as a name`() {
        StubIdp().use { stub ->
            for (host in listOf(StubIdp.UNSPECIFIED, StubIdp.REFUSED_NAME)) {
                testApplication {
                    val issuer = stub.issuerAt(host)
                    stub.discoveryIssuer = issuer
                    ssoApp(stub, gate = TestSsoGate(ssoNow(stub, issuer = issuer)), lookup = toUnspecified)

                    assertFailedAsUnavailable(browser().get(START), "HOST_NOT_ALLOWED")
                    assertEquals(0, stub.discoveryFetches.get(), host)
                }
            }
        }
    }

    @Test
    fun `a link-local issuer fails the sign-in as an unreachable provider does`() = testApplication {
        StubIdp().use { stub ->
            ssoApp(stub, gate = TestSsoGate(ssoNow(stub, issuer = "https://169.254.169.254/realms/a")))

            assertFailedAsUnavailable(browser().get(START), "HOST_NOT_ALLOWED")
        }
    }

    @Test
    fun `a discovered token endpoint on a refused address is sent neither the code nor the secret`() {
        StubIdp().use { stub ->
            val refused = listOf(
                "${stub.issuerAt(StubIdp.UNSPECIFIED)}/v1/token",
                "${stub.issuerAt(StubIdp.REFUSED_NAME)}/v1/token",
                // Numbers: a metadata address as itself and as an IPv6 form of it.
                "https://169.254.169.254/token",
                "https://[::ffff:169.254.169.254]/token",
                "https://2852039166/token",
            )
            for (endpoint in refused) {
                testApplication {
                    stub.discoveryOverrides = mapOf("token_endpoint" to endpoint)
                    ssoApp(stub, lookup = toUnspecified)
                    val browser = browser()

                    browser.assertRefused(browser.signIn(stub), "failed")
                    assertAudited("HOST_NOT_ALLOWED")
                    assertTrue(stub.tokenRequests.isEmpty(), endpoint)
                }
            }
        }
    }

    @Test
    fun `a discovered key endpoint on a refused address is never asked`() {
        StubIdp().use { stub ->
            for (host in listOf(StubIdp.UNSPECIFIED, StubIdp.REFUSED_NAME)) {
                testApplication {
                    stub.discoveryOverrides = mapOf("jwks_uri" to "${stub.issuerAt(host)}/v1/keys")
                    ssoApp(stub, lookup = toUnspecified)
                    val browser = browser()

                    browser.assertRefused(browser.signIn(stub), "failed")
                    assertAudited("HOST_NOT_ALLOWED")
                    assertEquals(0, stub.jwksFetches.get(), host)
                }
            }
        }
    }

    @Test
    fun `a provider that is down is told apart from a refused one, in the audit trail only`() {
        // Nothing listens on the reserved port 1.
        val down = "https://127.0.0.1:1"
        StubIdp().use { stub ->
            testApplication {
                ssoApp(stub, gate = TestSsoGate(ssoNow(stub, issuer = "$down/realms/a")))
                assertFailedAsUnavailable(browser().get(START), "UNAVAILABLE")
            }
            testApplication {
                stub.discoveryOverrides = mapOf("token_endpoint" to "$down/token")
                ssoApp(stub)
                val browser = browser()

                browser.assertRefused(browser.signIn(stub), "failed")
                assertAudited("UNAVAILABLE")
            }
            // One that answers, and not as it should: there is no failure of a call to name.
            testApplication {
                stub.discoveryStatus = 500
                ssoApp(stub)
                assertFailedAsUnavailable(browser().get(START), null)
            }
        }
    }

    @Test
    fun `the client that the application builds applies the rule`() {
        val hits = AtomicInteger()
        // Every address: a JDK makes a connect to 0.0.0.0 one to what the host's name resolves to, which need not be 127.0.0.1.
        val server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        try {
            val issuer = "http://${StubIdp.UNSPECIFIED}:${server.address.port}/realms/a"
            // The address does reach this server, for a client without the rule.
            assertEquals(404, runBlocking { OperatorHttp(allowHttp = true).getJson(issuer) }.status)
            hits.set(0)
            testApplication {
                configureApp()
                val connection = SsoConnection(issuer, "hypatia", "a-secret", "openid", REDIRECT_URI)
                val now = SsoNow(connection, "Okta", emptySet(), autoProvision = false)
                application { attributes.put(SsoGateOverrideKey, TestSsoGate(now)) }
                // No client of a test is published, so this is the one that the application builds.
                startApplication()

                assertFailedAsUnavailable(browser().get(START), "HOST_NOT_ALLOWED")
                assertEquals(0, hits.get())
            }
        } finally {
            server.stop(0)
        }
    }
}
