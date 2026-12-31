package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.infra.fetch.OperatorHttpException
import ch.nokillswit.infra.fetch.OperatorHttpFailure
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import io.ktor.util.AttributeKey
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

val SsoSettingsTestKey = AttributeKey<SsoSettingsTest>("SsoSettingsTest")

/** Test seam for the clock of the limit of starts, in milliseconds that never go back; production never sets it. */
val SsoTestTimeKey = AttributeKey<() -> Long>("SsoTestTime")

/** The most test sign-ins that are started in a minute in an instance: each calls the address that was typed into the form. */
internal const val SSO_TESTS_A_MINUTE = 10
private const val TEST_WINDOW_MILLIS = 60_000L
private const val BUSY_RETRY_SECONDS = 5
private const val MILLIS_PER_SECOND = 1_000L
private const val NANOS_PER_MILLI = 1_000_000L

/** Milliseconds that a change of the wall clock does not move. */
internal fun monotonicMillis(): Long = System.nanoTime() / NANOS_PER_MILLI

/** What became of the start of a test: where the browser goes and what its cookie holds, or why it does not go. */
sealed interface SsoTestStart {
    class Ready(val authorizationUrl: String, val cookie: String) : SsoTestStart

    class Failed(val problem: SsoTestProblem) : SsoTestStart
}

/** How a test sign-in ended: [code] is the value of `/settings#sso_test=`. */
enum class SsoTestOutcome(val code: String) {
    OK("ok"),
    CANCELLED("cancelled"),

    /** The settings or the redirect address are not those the test began with. */
    EXPIRED("expired"),
    PROVIDER_ERROR("provider_error"),
    TOKEN_REFUSED("token_refused"),
    TOKEN_INVALID("token_invalid"),
    EMAIL_UNVERIFIED("email_unverified"),
    DOMAIN_NOT_ADMITTED("domain_not_admitted"),
    UNAVAILABLE("unavailable"),
    NOT_ADMINISTRATOR("not_administrator"),
    FAILED("failed"),
}

/** The end of the callback of a test. */
class SsoTestEnd(
    val outcome: SsoTestOutcome,
    /** The host of the issuer under test, once the row was found to hold what the test began with. */
    val issuerHost: String? = null,
    val inUseChanged: Boolean = false,
    /** False where the request did not prove that it owns the attempt: the cookie is then left alone. */
    val clearCookie: Boolean = true,
)

/**
 * The test sign-in of the settings as entered (`.claude/docs/security.md` "SSO login (OIDC)"): the whole round through the
 * provider, with single sign-on on or off, which makes exactly the values that passed the ones in use
 * ([SsoSettingsService.recordTest]) and otherwise changes nothing. It signs nobody in: it is given nothing that creates or links an
 * account or issues a session, and no token is kept. Nothing about an attempt is held here: it is all in the signed cookie.
 */
class SsoSettingsTest(
    private val settings: SsoSettingsService,
    /** The account of a person as it is now, or null where there is none any more. */
    private val account: suspend (UInt) -> User?,
    /** Whether that session of that account is still active. A question only: nothing here can begin or renew one. */
    private val sessionActive: suspend (sessionId: String, userId: UInt) -> Boolean,
    private val http: () -> OperatorHttp,
    private val cookies: SsoStateCookie,
    private val seenStates: SsoSeenStates,
    private val clock: Clock,
    /**
     * Makes a discovery and, at the callback, a key set of one request alone: the shared ones would answer for the issuer in use
     * with what was fetched then, and a test has to show what the provider publishes now.
     */
    private val discovery: () -> SsoDiscovery,
    private val onFailureLog: (Throwable) -> Unit,
    /** What the limit of starts counts time by ([monotonicMillis]). */
    private val elapsedMillis: () -> Long,
    /** A pass of [issuer] was recorded: what this instance keeps of it, and of who is offered the button, is older. */
    private val onRecorded: (issuer: String) -> Unit,
) {
    private val starting = Mutex()

    /** When the starts of the last minute called a provider, the oldest first. Under [starting]. */
    private val recent = ArrayDeque<Long>()

    /**
     * Starts a test of the settings as saved, for the administrator [adminId], in the session [sessionId] of the credential epoch
     * [adminAuthVersion], both as the request was authenticated.
     * Throws [SsoSettingsChanged] when [revision] is not the stored one, and [TooManyRequestsException] while another start is
     * calling a provider or after [SSO_TESTS_A_MINUTE] in a minute. A start that fails is audited here.
     */
    suspend fun start(revision: Long, adminId: UInt, sessionId: String, adminAuthVersion: Long): SsoTestStart {
        val entered = settings.entered()
        if (entered.revision != revision) throw SsoSettingsChanged()
        val (start, issuer) = when (entered) {
            is SsoEntered.Unusable -> SsoTestStart.Failed(entered.problem) to entered.issuer
            is SsoEntered.Ready ->
                inTurn { askProvider(entered, adminId, sessionId, adminAuthVersion) } to entered.connection.issuer
        }
        if (start is SsoTestStart.Failed) tested(adminId, start.problem.name, hostOf(issuer), inUseChanged = false)
        return start
    }

    /** Runs [block] as the one start of this moment, and counts it. */
    private suspend fun <T> inTurn(block: suspend () -> T): T {
        if (!starting.tryLock()) {
            throw TooManyRequestsException("A test sign-in is being started; try again shortly", BUSY_RETRY_SECONDS)
        }
        return try {
            count()
            block()
        } finally {
            starting.unlock()
        }
    }

    /** Under [starting]. */
    private fun count() {
        val at = elapsedMillis()
        while (recent.firstOrNull()?.let { it <= at - TEST_WINDOW_MILLIS } == true) recent.removeFirst()
        if (recent.size >= SSO_TESTS_A_MINUTE) {
            val seconds = ((recent.first() + TEST_WINDOW_MILLIS - at + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
            throw TooManyRequestsException("Single sign-on was tested often a moment ago; try again in $seconds s", seconds)
        }
        recent.addLast(at)
    }

    private suspend fun askProvider(
        entered: SsoEntered.Ready,
        adminId: UInt,
        sessionId: String,
        adminAuthVersion: Long,
    ): SsoTestStart = catchingFailures({
        val connection = entered.connection
        val endpoints = discovery().endpoints(connection.issuer)
        // The client judges a host when it calls it, and these two are called only at the callback: judged now as well, so
        // that the administrator is told here and not sent to a provider whose answer would lead nowhere.
        http().judgeHost(endpoints.tokenEndpoint)
        http().judgeHost(endpoints.jwksUri)
        val test = SsoAttemptTest(adminId, sessionId, adminAuthVersion, entered.revision, connection.redirectUri)
        val attempt = cookies.newAttempt(ssoConnectionMark(connection), test)
        SsoTestStart.Ready(ssoAuthorizationUrl(endpoints.authorizationEndpoint, attempt, connection), cookies.seal(attempt))
    }) { failure -> SsoTestStart.Failed(problemOf(failure)) }

    private fun problemOf(failure: Exception): SsoTestProblem = when (failure) {
        is OperatorHttpException -> when (failure.kind) {
            OperatorHttpFailure.HOST_NOT_ALLOWED -> SsoTestProblem.HOST_NOT_ALLOWED
            OperatorHttpFailure.TIMEOUT -> SsoTestProblem.TIMEOUT
            OperatorHttpFailure.UNAVAILABLE, OperatorHttpFailure.BUSY, OperatorHttpFailure.TOO_LARGE -> SsoTestProblem.UNREACHABLE
            // The issuer was judged before: an address that cannot be called is one that the discovery named.
            OperatorHttpFailure.INVALID_URL -> SsoTestProblem.DISCOVERY_INVALID
        }
        is SsoUpstreamException -> SsoTestProblem.DISCOVERY_INVALID
        else -> {
            onFailureLog(failure)
            SsoTestProblem.INTERNAL_FAILURE
        }
    }

    /**
     * The callback of a test: [attempt] is the opened cookie and [test] its mark; the others are the query parameters. The order is
     * that of a sign-in: the state before anything, above all before the provider's error; the starter and the row, so that the code
     * goes to nobody when what the test began with no longer holds; the error; then one use of the state and the exchange.
     *
     * From that use on it runs to its end, whoever is still listening: the settings in use may be written, and then the audit
     * event of it is written too. Every call in it is bounded.
     */
    suspend fun callback(
        attempt: SsoAttempt,
        test: SsoAttemptTest,
        code: String?,
        state: String?,
        error: String?,
    ): SsoTestEnd = catchingFailures({ complete(attempt, test, code, state, error) }) { cause ->
        audited(test, SsoTestEnd(outcomeOf(cause)))
    }

    private suspend fun complete(
        attempt: SsoAttempt,
        test: SsoAttemptTest,
        code: String?,
        state: String?,
        error: String?,
    ): SsoTestEnd {
        if (state == null || !MessageDigest.isEqual(state.toByteArray(), attempt.state.toByteArray())) {
            return audited(test, SsoTestEnd(SsoTestOutcome.FAILED, clearCookie = false))
        }
        if (!stillStarter(test)) return audited(test, SsoTestEnd(SsoTestOutcome.NOT_ADMINISTRATOR))
        // The secret comes from the row, never from the cookie. The mark also tells a row that was changed without a new revision.
        val entered = settings.entered()
        if (entered !is SsoEntered.Ready || !beganWith(attempt, test, entered)) {
            return audited(test, SsoTestEnd(SsoTestOutcome.EXPIRED))
        }
        val host = hostOf(entered.connection.issuer)
        if (error != null) {
            val outcome = if (error == "access_denied") SsoTestOutcome.CANCELLED else SsoTestOutcome.PROVIDER_ERROR
            return audited(test, SsoTestEnd(outcome, host))
        }
        // Single use, as at a sign-in: one cookie and state reach the token endpoint once.
        if (code.isNullOrEmpty() || !seenStates.firstUse(attempt.state, attempt.exp)) {
            return audited(test, SsoTestEnd(SsoTestOutcome.FAILED, host, clearCookie = false))
        }
        return withContext(NonCancellable) {
            val end = catchingFailures({ prove(attempt, test, entered, code, host) }) { cause -> SsoTestEnd(outcomeOf(cause), host) }
            audited(test, end)
        }
    }

    /** Whether whoever started the test is still that active administrator, signed in to the session they started it in. */
    private suspend fun stillStarter(test: SsoAttemptTest): Boolean {
        val starter = account(test.adminId)
        return starter != null && starter.role == UserRole.ADMIN && starter.authVersion == test.adminAuthVersion &&
            sessionActive(test.sessionId, test.adminId)
    }

    private fun beganWith(attempt: SsoAttempt, test: SsoAttemptTest, entered: SsoEntered.Ready): Boolean =
        entered.revision == test.revision && entered.connection.redirectUri == test.redirectUri &&
            attempt.conn == ssoConnectionMark(entered.connection)

    /**
     * The exchange and the check of the ID token, as a sign-in makes them, with exactly the values of [entered], which are then
     * recorded as those in use. The token is read here and goes nowhere else.
     */
    private suspend fun prove(
        attempt: SsoAttempt,
        test: SsoAttemptTest,
        entered: SsoEntered.Ready,
        code: String,
        host: String?,
    ): SsoTestEnd {
        val connection = entered.connection
        val discovery = discovery()
        val idToken = http().exchangeSsoCode(discovery.endpoints(connection.issuer).tokenEndpoint, code, attempt, connection)
            ?: return SsoTestEnd(SsoTestOutcome.TOKEN_REFUSED, host)
        IdTokenVerifier(discovery, http, clock).verify(idToken, attempt.nonce, connection, entered.allowedEmailDomains)
        val record = settings.recordTest(
            SsoTested(test.revision, connection, test.adminId, test.adminAuthVersion, test.sessionId),
        )
        return when (record) {
            is SsoTestRecord.Recorded -> {
                onRecorded(connection.issuer)
                SsoTestEnd(SsoTestOutcome.OK, host, record.inUseChanged)
            }
            SsoTestRecord.SettingsChanged, SsoTestRecord.AddressChanged -> SsoTestEnd(SsoTestOutcome.EXPIRED, host)
            SsoTestRecord.NotAdministrator -> SsoTestEnd(SsoTestOutcome.NOT_ADMINISTRATOR, host)
        }
    }

    private fun outcomeOf(cause: Exception): SsoTestOutcome = when (cause) {
        is IdTokenRejectedException -> when (cause.reason) {
            "email_unverified" -> SsoTestOutcome.EMAIL_UNVERIFIED
            "domain_not_allowed" -> SsoTestOutcome.DOMAIN_NOT_ADMITTED
            else -> SsoTestOutcome.TOKEN_INVALID
        }
        is OperatorHttpException, is SsoUpstreamException -> SsoTestOutcome.UNAVAILABLE
        // The row was held too long: nothing was written, and the administrator tests again.
        is DatabaseBusyException -> SsoTestOutcome.FAILED
        else -> {
            onFailureLog(cause)
            SsoTestOutcome.FAILED
        }
    }

    private fun hostOf(issuer: String?): String? = try {
        issuer?.let { URI(it).host }
    } catch (_: URISyntaxException) {
        null
    }

    private fun audited(test: SsoAttemptTest, end: SsoTestEnd): SsoTestEnd {
        tested(test.adminId, end.outcome.takeIf { it != SsoTestOutcome.OK }?.code, end.issuerHost, end.inUseChanged)
        return end
    }

    /** Never anything of the person who signed in at the provider: no e-mail, subject, token or claim. */
    private fun tested(byUserId: UInt, problem: String?, issuerHost: String?, inUseChanged: Boolean) {
        audit(
            "sso.settings_tested",
            "byUserId" to byUserId.toLong(),
            "ok" to (problem == null),
            "inUseChanged" to inUseChanged,
            *listOfNotNull(problem?.let { "problem" to it }, issuerHost?.let { "issuerHost" to it }).toTypedArray(),
        )
    }
}
