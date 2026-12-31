package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.AuthSessionServiceKey
import ch.nokillswit.auth.ProviderSignOut
import ch.nokillswit.auth.ProviderSignOutKey
import ch.nokillswit.auth.SSO_RATE_LIMIT
import ch.nokillswit.auth.authResponse
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.infra.mail.MailEnabledHintKey
import ch.nokillswit.infra.mail.mail
import ch.nokillswit.plugins.JwtConfigKey
import ch.nokillswit.plugins.normalizedPath
import ch.nokillswit.users.UserServiceKey
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.util.date.GMTDate
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneId
import kotlin.time.Duration

/** Test seam for the flow's clock (cookie expiry, JWKS cache age, ID-token `exp`); production never sets it. */
val SsoClockKey = AttributeKey<Clock>("SsoClock")

/** Test seam for the logout's provider-step deadline; production never sets it ([SIGN_OUT_DEADLINE]). */
val SsoSignOutDeadlineKey = AttributeKey<Duration>("SsoSignOutDeadline")

/** The attempt cookie as [configureSso] set it up, for the route that starts a test (`SsoSettingsRoutes.kt`). */
val SsoAttemptCookieKey = AttributeKey<SsoAttemptCookie>("SsoAttemptCookie")

private const val COOKIE_MAX_AGE_SECONDS = 10 * 60
private val NO_STORE_PATHS = setOf(LOGIN_OPTIONS_PATH, SSO_START_PATH, SSO_CALLBACK_PATH, SSO_EXCHANGE_PATH)

/** Delegates to the clock a test published (read per call, after the module loaded); the system UTC clock otherwise. */
private class SeamClock(private val application: Application) : Clock() {
    private fun delegate(): Clock = application.attributes.getOrNull(SsoClockKey) ?: systemUTC()

    override fun getZone(): ZoneId = delegate().zone

    override fun withZone(zone: ZoneId): Clock = delegate().withZone(zone)

    override fun instant() = delegate().instant()
}

/**
 * The attempt cookie on the wire. Production: `__Host-` + Secure + Path=/ + no Domain, so a sibling subdomain cannot toss its own
 * cookie over ours. Development serves plain http, which cannot carry a `__Host-` cookie. Set and clear share these attributes
 * exactly.
 */
class SsoAttemptCookie(private val production: Boolean) {
    private val name = ssoCookieName(production)

    // Lax: the callback is a cross-site top-level navigation from the IdP, which Strict would not carry the cookie on.
    private fun cookie(value: String, maxAge: Int, expires: GMTDate? = null) = Cookie(
        name = name,
        value = value,
        maxAge = maxAge,
        expires = expires,
        path = "/",
        secure = production,
        httpOnly = true,
        extensions = mapOf("SameSite" to "Lax"),
    )

    fun set(call: ApplicationCall, sealed: String) = call.response.cookies.append(cookie(sealed, COOKIE_MAX_AGE_SECONDS))

    fun clear(call: ApplicationCall) = call.response.cookies.append(cookie("", 0, GMTDate.START))

    // RAW, never Ktor's default URI decoding: the sealed value is base64url (nothing to decode), and a client-sent `%` would
    // otherwise throw URLDecodeException outside the SSO failure handling.
    fun read(call: ApplicationCall): String? = call.request.cookies[name, CookieEncoding.RAW]
}

/**
 * OIDC sign-in (`.claude/docs/security.md` "SSO login (OIDC)"), registered after `configureAuthRoutes` (which owns the
 * `sso` rate-limit bucket). All four routes are ALWAYS registered and ask the gate ([sso]) at each use: while single sign-on is off,
 * `GET /api/v1/login/options` answers `{"sso":null}`, start is `404`, the callback redirects with `failed` and the exchange is the
 * uniform `401`. The callback of a test sign-in ([SsoSettingsTest], told by its cookie) alone does not ask the gate. The gate
 * answers from the `sso` configuration: with `sso.enabled=true`, a missing or unsafe one refuses to start (a [SsoConfigException]).
 */
fun Application.configureSso() {
    val config = SsoConfig.fromConfig(environment.config, developmentMode)
    attributes.put(SsoGateKey, configurationSsoGate(config))
    if (config == null) {
        log.info("SSO login disabled (sso.enabled=false)")
    } else {
        log.info("SSO login enabled ({})", config)
        config.bootWarnings().forEach { log.warn(it) }
    }
    val mailHint = attributes[MailEnabledHintKey]
    // Setup also covers a rate-limit rejection before any handler runs (the password-reset idiom): none of these
    // responses may ever be cached — they carry codes, redirects and the sign-in options.
    intercept(ApplicationCallPipeline.Setup) {
        if (call.request.normalizedPath() in NO_STORE_PATHS) call.response.header("Cache-Control", "no-store")
    }
    // Outside the `sso` bucket on purpose: a cheap answer (whether mail is sent is read at most once in 5 s, `MailEnabledHint`), and
    // many people signing in behind one NAT must never lose the SSO button to a 429 (the `/healthz` posture).
    routing {
        get(LOGIN_OPTIONS_PATH) {
            // The sign-in page never fails over this: settings that cannot be read offer no button.
            val offered = catchingFailures({ call.application.sso().now()?.let { SsoOption(it.label) } }) { cause ->
                call.application.log.warn(
                    "The single sign-on settings could not be read for the sign-in page ({})",
                    cause.javaClass.simpleName,
                )
                null
            }
            call.respond(HttpStatusCode.OK, LoginOptionsResponse(offered, mailHint.enabled(call.application.mail())))
        }
    }

    val clock = SeamClock(this)
    // Resolved on first use, after a test had its chance to publish a client that trusts its stub.
    val http by lazy { attributes.getOrNull(SsoHttpKey) ?: OperatorHttp.forSso(developmentMode) }
    val httpProvider: () -> OperatorHttp = { http }
    val users = attributes[UserServiceKey]
    val sessions = attributes[AuthSessionServiceKey]
    val jwtConfig = attributes[JwtConfigKey]
    val cookies = SsoStateCookie(jwtConfig.secret, clock)
    val seenStates = SsoSeenStates(clock = { clock.millis() })
    val cookie = SsoAttemptCookie(production = !developmentMode)
    val discovery = SsoDiscovery(developmentMode, httpProvider, onWarn = { log.warn(it) }) { clock.millis() }
    val handoffs = SsoHandoffs(clock = { clock.millis() })
    val flow = SsoFlow(
        gate = { sso().now() },
        http = httpProvider,
        discovery = discovery,
        verifier = IdTokenVerifier(discovery, httpProvider, clock),
        cookies = cookies,
        seenStates = seenStates,
        handoffs = handoffs,
        accounts = SsoAccounts(users),
        // The class name only (the observability.md rule): a database or driver message can quote data.
        onFailureLog = { cause -> log.warn("SSO sign-in failed unexpectedly ({})", cause.javaClass.name) },
        signOutDeadline = { attributes.getOrNull(SsoSignOutDeadlineKey) ?: SIGN_OUT_DEADLINE },
        // The cause description only (class name and failure kind): the end-session URL embeds the ID token.
        onSignOutProblem = { cause, servedFromCache ->
            if (servedFromCache) {
                log.warn("SSO provider discovery missed the sign-out deadline; used the cached end-session endpoint ({})", cause)
            } else {
                log.warn("SSO provider sign-out unavailable; signed out locally only ({})", cause)
            }
        },
    )
    // Logout (auth/AuthRoutes.kt) asks for the provider's end-session URL through this seam only; it reads no SSO type.
    attributes.put(ProviderSignOutKey, ProviderSignOut(flow::endSessionUrl))
    // The test sign-in calls through a pool of its own; resolved on first use, as the client of the sign-in is.
    val testHttp by lazy { attributes.getOrNull(SsoTestHttpKey) ?: OperatorHttp.forSsoTest(developmentMode) }
    val settingsTest = SsoSettingsTest(
        settings = attributes[SsoSettingsServiceKey],
        account = users::read,
        sessionActive = sessions::isActive,
        http = { testHttp },
        cookies = cookies,
        seenStates = seenStates,
        clock = clock,
        developmentMode = developmentMode,
        onWarn = { log.warn(it) },
        onFailureLog = { cause -> log.warn("A test of single sign-on failed unexpectedly ({})", cause.javaClass.name) },
        elapsedMillis = { attributes.getOrNull(SsoTestTimeKey)?.invoke() ?: monotonicMillis() },
    )
    // For the route that starts a test, which is the administrators' (`SsoSettingsRoutes.kt`).
    attributes.put(SsoSettingsTestKey, settingsTest)
    attributes.put(SsoAttemptCookieKey, cookie)

    routing {
        rateLimit(RateLimitName(SSO_RATE_LIMIT)) {
            get(SSO_START_PATH) {
                try {
                    val connection = flow.inUse()?.connection ?: throw NotFoundException("Single sign-on is off")
                    val attempt = flow.newAttempt(connection)
                    val location = flow.authorizationUrl(attempt, connection)
                    cookie.set(call, flow.seal(attempt))
                    call.respondRedirect(location)
                } catch (failure: SsoFlowException) {
                    audit(
                        "login.sso_failure",
                        "reason" to failure.reason,
                        "host" to failure.host,
                        *listOfNotNull(failure.failure?.let { "failure" to it.name }).toTypedArray(),
                    )
                    call.respondRedirect(ssoErrorLocation(failure.error))
                }
            }
            get(SSO_CALLBACK_PATH) {
                val query = call.request.queryParameters
                val sealed = cookie.read(call)
                // A test sign-in is told by its cookie, before anything asks the gate: it runs while single sign-on is off.
                val attempt = flow.open(sealed)
                val test = attempt?.test
                if (test != null) {
                    val end = settingsTest.callback(attempt, test, query["code"], query["state"], query["error"])
                    if (end.clearCookie) cookie.clear(call)
                    // A code of a fixed list in the fragment, never a word of the provider's, and never a sign-in.
                    call.respondRedirect("/settings#sso_test=${end.outcome.code}")
                    return@get
                }
                try {
                    val result = flow.callback(sealed, query["code"], query["state"], query["error"])
                    // The cookie stays: the exchange must present its bind secret again (a planted code is then useless).
                    call.respondRedirect("/login/sso#code=${result.code}")
                } catch (failure: SsoFlowException) {
                    // Only ids the signature vouches for, never a token, code, state or claim beyond email and subject.
                    audit(
                        "login.sso_failure",
                        "reason" to failure.reason,
                        "email" to failure.email,
                        "sub" to failure.subject,
                        "host" to failure.host,
                        "userId" to failure.userId?.toLong(),
                        *listOfNotNull(failure.failure?.let { "failure" to it.name }).toTypedArray(),
                    )
                    // A request that did not prove it owns the attempt (state mismatch, replay) leaves the cookie alone.
                    if (failure.clearCookie) cookie.clear(call)
                    call.respondRedirect(ssoErrorLocation(failure.error))
                }
            }
            post(SSO_EXCHANGE_PATH) {
                fun reject(reason: String = "handoff_invalid"): Nothing {
                    audit("login.sso_failure", "reason" to reason)
                    // Uniform for every cause: off, unknown, expired, replayed, wrong browser, account changed.
                    throw UnauthorizedException("Invalid or expired sign-in code")
                }
                // Before the body: while single sign-on is off, or cannot be told, no code is redeemed, nor used up.
                val now = try {
                    flow.inUse()
                } catch (failure: SsoFlowException) {
                    reject(failure.reason)
                }
                if (now == null) reject(SSO_REASON_OFF)
                val req = call.receive<SsoExchangeRequest>()
                // Every issued code is exactly this long: a longer one is a plain 400 before it reaches the hand-off store's lock.
                if (req.code.length > MAX_SSO_HANDOFF_CODE_LENGTH) {
                    throw BadRequestException("code must be at most $MAX_SSO_HANDOFF_CODE_LENGTH characters")
                }
                val attempt = flow.open(cookie.read(call)) ?: reject()
                // A test of the settings signs nobody in. Before the code is consumed: it belongs to another attempt.
                if (attempt.test != null) reject()
                // Before the code is consumed: it was issued under other settings than those in use.
                if (!flow.beganWith(attempt, now.connection)) reject(SSO_REASON_SETTINGS_CHANGED)
                val handoff = handoffs.consume(req.code) ?: reject()
                if (!MessageDigest.isEqual(handoff.bindHash, bindHash(attempt.bind))) reject()
                cookie.clear(call)
                // The /login/mfa verify shape: still there, still active, and no credential/identity change since the callback.
                val user = users.read(handoff.userId)
                if (user == null || user.authVersion != handoff.authVersion) reject()
                val response = jwtConfig.authResponse(handoff.userId, user, sessions, idToken = handoff.idToken)
                audit("login.sso_success", "userId" to handoff.userId.toLong(), "outcome" to handoff.outcome.wire)
                call.respond(HttpStatusCode.OK, response)
            }
        }
    }
}
