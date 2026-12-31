package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.sso.SsoClockKey
import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.auth.sso.SsoGate
import ch.nokillswit.auth.sso.SsoGateOverrideKey
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.auth.sso.SsoNow
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.setCookie
import io.ktor.server.testing.ApplicationTestBuilder
import java.net.InetAddress
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.awaitCancellation

// The SSO login harness shared by `SsoLoginTest`, `SsoSignOutTest`, `SsoUnlinkTest` and `SsoGateTest`: boot the real app against
// an in-process [StubIdp] and play the browser (no redirect following, the attempt cookie carried by hand). Rules:
// `.claude/docs/security.md` "SSO login (OIDC)".

internal const val START = "/api/v1/login/sso/start"
internal const val CALLBACK = "/api/v1/login/sso/callback"
internal const val EXCHANGE = "/api/v1/login/sso/exchange"
internal const val COOKIE = "hypatia_sso"
internal const val HOST_COOKIE = "__Host-hypatia_sso"
internal const val TEST_JWT_SECRET = "sso-test-jwt-secret-0123456789abcdef"
internal const val REDIRECT_URI = "http://localhost:8092/api/v1/login/sso/callback"

internal class Attempt(val cookie: String, val location: String)

internal class SignIn(val attempt: Attempt, val callback: HttpResponse) {
    val location: String get() = callback.headers[HttpHeaders.Location].orEmpty()
    val code: String? get() = location.substringAfter("#code=", "").ifEmpty { null }
    val error: String? get() = location.substringAfter("#sso_error=", "").ifEmpty { null }
}

/** The settings in effect for [stub], with what a test changes about them. */
internal fun ssoNow(
    stub: StubIdp,
    clientId: String = stub.clientId,
    clientSecret: String = stub.clientSecret,
    scopes: String = "openid email profile",
    redirectUri: String = REDIRECT_URI,
    label: String = "Okta",
    allowedEmailDomains: Set<String> = emptySet(),
    autoProvision: Boolean = true,
    postLogoutRedirectUri: String? = null,
    issuer: String = stub.issuer,
) = SsoNow(
    SsoConnection(issuer, clientId, clientSecret, scopes, redirectUri, postLogoutRedirectUri),
    label,
    allowedEmailDomains,
    autoProvision,
)

/** A gate the test sets: what is in effect from the next request on, or a gate that cannot answer. */
internal class TestSsoGate(@Volatile var value: SsoNow?) : SsoGate {
    @Volatile
    var failure: Exception? = null

    /** A gate that never answers. */
    @Volatile
    var hangs = false

    val asked = AtomicInteger()

    override suspend fun now(): SsoNow? {
        asked.incrementAndGet()
        if (hangs) awaitCancellation()
        failure?.let { throw it }
        return value
    }
}

/** Boots the app with single sign-on in effect as [gate] tells it, by default fixed to [stub]; the configuration says nothing. */
internal suspend fun ApplicationTestBuilder.ssoApp(
    stub: StubIdp,
    vararg overrides: Pair<String, String>,
    clock: Clock? = null,
    production: Boolean = false,
    gate: SsoGate = TestSsoGate(ssoNow(stub)),
    /** Further stubs the outbound client trusts, for a gate that moves to another issuer. */
    alsoTrusting: List<StubIdp> = emptyList(),
    /** What the outbound client resolves names with. */
    lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    configureApp(*overrides)
    if (production) serverConfig { developmentMode = false }
    application {
        attributes.put(SsoGateOverrideKey, gate)
        attributes.put(SsoHttpKey, stub.http(alsoTrusting = alsoTrusting, lookup = lookup))
        if (clock != null) attributes.put(SsoClockKey, clock)
    }
    startApplication()
}

internal fun ApplicationTestBuilder.browser(): HttpClient = createClient {
    followRedirects = false
    hypatiaTestClientDefaults()
}

internal suspend fun HttpClient.start(): Attempt {
    val response = get(START)
    assertEquals(HttpStatusCode.Found, response.status)
    val cookie = response.setCookie().first { it.name == COOKIE }.value
    return Attempt(cookie, response.headers[HttpHeaders.Location].orEmpty())
}

internal suspend fun HttpClient.callback(cookie: String?, query: String): HttpResponse = get("$CALLBACK?$query") {
    cookie?.let { header(HttpHeaders.Cookie, "$COOKIE=$it") }
}

internal suspend fun HttpClient.exchange(code: String, cookie: String?): HttpResponse = post(EXCHANGE) {
    contentType(ContentType.Application.Json)
    setBody(SsoExchangeRequest(code))
    cookie?.let { header(HttpHeaders.Cookie, "$COOKIE=$it") }
}

/** start -> provider -> callback, with the claims/overrides of [authorize]. */
internal suspend fun HttpClient.signIn(
    stub: StubIdp,
    claims: Map<String, Any?> = emptyMap(),
    authorize: (Attempt) -> String = { stub.authorize(it.location, claims) },
): SignIn {
    val attempt = start()
    return SignIn(attempt, callback(attempt.cookie, authorize(attempt)))
}

internal suspend fun HttpClient.signInAndExchange(stub: StubIdp, claims: Map<String, Any?> = emptyMap()): LoginResponse {
    val result = signIn(stub, claims)
    val code = assertNotNull(result.code, "expected a success redirect, got ${result.location}")
    val response = exchange(code, result.attempt.cookie)
    assertEquals(HttpStatusCode.OK, response.status)
    return response.body()
}

internal suspend fun HttpClient.assertRefused(result: SignIn, error: String) {
    assertEquals(HttpStatusCode.Found, result.callback.status)
    assertEquals("/login#sso_error=$error", result.location)
    assertNull(result.code)
}

internal fun stateOf(attempt: Attempt): String = StubIdp.queryOf(attempt.location).getValue("state")

internal fun failureOf(capture: LogCapture, reason: String) =
    capture.events.firstOrNull { it.message == "login.sso_failure" && it.hasKeyValue("reason", reason) }
