package ch.nokillswit

import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.hashPassword
import ch.nokillswit.infra.db.SEED_ADMIN_EMAIL
import ch.nokillswit.infra.db.SEED_PASSWORD_HASH
import ch.nokillswit.infra.mail.LogMailer
import ch.nokillswit.infra.mail.MailGate
import ch.nokillswit.infra.mail.MailGateOverrideKey
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchGate
import ch.nokillswit.switches.AppSwitchGateOverrideKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import ch.nokillswit.users.discardedServiceAccountPasswordHash
import ch.nokillswit.users.insertServiceAccountInTransaction
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/** The public URL of the application under test, for the links in its mail. */
const val TEST_PUBLIC_URL = "http://localhost:8092"

/** A gate that always sends through [mailer], both parts from one answer. */
internal fun fixedMail(mailer: Mailer, publicUrl: String? = TEST_PUBLIC_URL): MailGate {
    val answer = MailNow(mailer, publicUrl)
    return MailGate { answer }
}

/**
 * Puts [gate] in place of the one [configureApp] gives, before the application starts. It is asked at every use, so a gate whose
 * answer changes is followed by the running application.
 */
internal fun ApplicationTestBuilder.mailGate(gate: MailGate) = application { attributes.put(MailGateOverrideKey, gate) }

/** The application under test sends no mail. */
internal fun ApplicationTestBuilder.mailOff() = mailGate { null }

/** The application under test sends its mail through [mailer]. */
internal fun ApplicationTestBuilder.mailThrough(mailer: Mailer, publicUrl: String? = TEST_PUBLIC_URL) =
    mailGate(fixedMail(mailer, publicUrl))

/**
 * The application under test asks its own gate, the one over the mail settings in the database, instead of the fixed one of
 * [configureApp], which has to come first. Only for a database of the test's own: the shared one's row is nobody's.
 */
internal fun ApplicationTestBuilder.storedMail() = application { attributes.remove(MailGateOverrideKey) }

/** The fixed answer about the switches: by default the one of [configureApp], agent access on and telemetry off. */
internal fun fixedSwitches(agentAccess: Boolean = true, telemetry: Boolean = false) = AppSwitchGate { switch ->
    when (switch) {
        AppSwitch.AGENT_ACCESS -> agentAccess
        AppSwitch.TELEMETRY -> telemetry
    }
}

/**
 * Puts [gate] in place of the one [configureApp] gives, before the application starts. It is asked at every use, so a gate whose
 * answer changes is followed by the running application.
 */
internal fun ApplicationTestBuilder.switchGate(gate: AppSwitchGate) = application { attributes.put(AppSwitchGateOverrideKey, gate) }

/** The application under test has agent access switched off. */
internal fun ApplicationTestBuilder.agentAccessOff() = switchGate(fixedSwitches(agentAccess = false))

/**
 * The application under test asks the switches stored in its database instead of the fixed answer of [configureApp], which has to
 * come first. Only for a database of the test's own (`AppSwitchDatabase`): the shared one's rows are nobody's.
 */
internal fun ApplicationTestBuilder.storedSwitches() = application { attributes.remove(AppSwitchGateOverrideKey) }

/**
 * Points the app at the shared Testcontainers Postgres (with CSRF off) WITHOUT starting it —
 * callers that assert startup behavior (fail-closed checks) add their own overrides and call
 * `startApplication()` themselves. Later duplicate keys win in [MapApplicationConfig], so
 * [overrides] may replace the defaults listed first. Its mail goes to the log with [TEST_PUBLIC_URL] through a fixed gate, so that
 * no test depends on the row of the mail settings in the shared database ([mailOff], [mailThrough], [mailGate], [storedMail]).
 * The switches are a fixed answer for the same reason ([fixedSwitches]; [agentAccessOff], [switchGate], [storedSwitches]).
 */
fun ApplicationTestBuilder.configureApp(vararg overrides: Pair<String, String>) {
    environment {
        config = ApplicationConfig("application.yaml").mergeWith(
            MapApplicationConfig(
                "postgres.jdbcUrl" to PostgresTestSupport.jdbcUrl,
                "postgres.r2dbcUrl" to PostgresTestSupport.r2dbcUrl,
                "postgres.user" to PostgresTestSupport.user,
                "postgres.password" to PostgresTestSupport.password,
                "security.csrf.enabled" to "false",
                // application.yaml has no JWT secret (development mode would make one per start); the tests that forge a token sign it
                // with this one, as they did with the old default. A burned value: production-mode boots set their own.
                "jwt.secret" to "secret",
                // Every test class shares one database: a clock of its own would run the schedules of the others.
                "imports.scheduleTickSeconds" to "0",
                // Likewise for the mail about waiting suggestions: its tests build the schedule directly or opt in.
                "suggestions.mailTickSeconds" to "0",
                // The suite starts no telemetry sampler: no test application may sample into the one shared container
                // (.claude/docs/testing.md "Telemetry"); telemetry tests build the sampler directly or opt in with "true".
                "telemetry.enabled" to "false",
                *overrides,
            )
        )
    }
    application {
        // A gate that the test put there itself stays, whichever of the two came first.
        if (!attributes.contains(MailGateOverrideKey)) attributes.put(MailGateOverrideKey, fixedMail(LogMailer()))
        if (!attributes.contains(AppSwitchGateOverrideKey)) attributes.put(AppSwitchGateOverrideKey, fixedSwitches())
    }
}

suspend fun ApplicationTestBuilder.usePostgresTestcontainer() {
    configureApp()
    startApplication()
}

/**
 * Shared config for every test HTTP client: JSON (+ problem+json) negotiation and the
 * [OpenApiConformance] plugin, which validates each /api/ interaction against the OpenAPI spec.
 */
fun HttpClientConfig<*>.hypatiaTestClientDefaults() {
    install(ContentNegotiation) { json(); json(contentType = ContentType.parse("application/problem+json")) }
    install(OpenApiConformance)
}

fun ApplicationTestBuilder.jsonClient(): HttpClient = createClient { hypatiaTestClientDefaults() }

/** An authenticated ADMIN-only list endpoint, for tests that need "some bearer-protected read" without a domain. */
const val USERS_PATH = "/api/v1/users"

/** A private 64-hex data-encryption key — every production-mode boot needs one (production never generates a key). */
fun strongEncryptionKey(): String =
    java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")

/** Test-only private JWT key in the production-required 64-hex format. */
fun strongJwtSecret(): String = strongEncryptionKey()

/** A unique throwaway email so tests never collide on the partial-unique active-email index. */
fun uniqueEmail(prefix: String) = "$prefix-${java.util.UUID.randomUUID()}@test"

/** POSTs [body] as JSON — the contentType+setBody ceremony, owned once. */
suspend inline fun <reified T> HttpClient.postJson(path: String, body: T): HttpResponse =
    post(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

/** PUTs [body] as JSON. */
suspend inline fun <reified T> HttpClient.putJson(path: String, body: T): HttpResponse =
    put(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

/** The raw login POST — for tests asserting login behavior itself ([authedClient] wraps it). */
suspend fun HttpClient.login(email: String, password: String): HttpResponse =
    postJson("/api/v1/login", LoginRequest(email, password))

/** Logs in as [email] and returns a client that sends the bearer token on every request. */
suspend fun ApplicationTestBuilder.authedClient(email: String, password: String): HttpClient {
    val token = jsonClient().login(email, password).body<LoginResponse>().token
    return createClient {
        hypatiaTestClientDefaults()
        install(DefaultRequest) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }
}

/** Seeds a unique throwaway user and logs them in — the standard per-test caller fixture. */
suspend fun ApplicationTestBuilder.seededClient(prefix: String, role: UserRole = UserRole.USER): HttpClient {
    val email = uniqueEmail(prefix)
    TestUsers.seed(email = email, password = "pw", role = role)
    return authedClient(email, "pw")
}

/**
 * Captures a logger's events with a thread-safe Logback appender (the audit trail on
 * `ch.nokillswit.audit`). Use in a try/finally with [detach]; [awaitEvent] polls for
 * asynchronously produced events.
 */
class LogCapture(loggerName: String) {
    private val logger = org.slf4j.LoggerFactory.getLogger(loggerName) as ch.qos.logback.classic.Logger
    // A copy-on-write list rather than Logback's ListAppender (a plain ArrayList): a capture on a
    // busy logger — the ROOT logger during application start, say — is appended to from other
    // threads while a test iterates `events`, which raised ConcurrentModificationException.
    private val captured = java.util.concurrent.CopyOnWriteArrayList<ch.qos.logback.classic.spi.ILoggingEvent>()
    private val appender = object : ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
        override fun append(eventObject: ch.qos.logback.classic.spi.ILoggingEvent) {
            captured.add(eventObject)
        }
    }

    init {
        appender.start()
        logger.addAppender(appender)
    }

    val events: List<ch.qos.logback.classic.spi.ILoggingEvent> get() = captured

    /** Everything a log file would hold: the messages, and the exceptions with theirs. */
    fun text(): String = events.joinToString("\n") { event ->
        event.formattedMessage + event.throwableProxy?.let { ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(it) }.orEmpty()
    }

    fun detach() = logger.detachAppender(appender)

    suspend fun awaitEvent(
        predicate: (ch.qos.logback.classic.spi.ILoggingEvent) -> Boolean,
    ): ch.qos.logback.classic.spi.ILoggingEvent? =
        // A bounded outer bound around an observed event (.claude/docs/testing.md), not a
        // sleep: polling every 50ms until the event lands or the deadline passes, null either way
        // a caller already treats a miss (assertNotNull's own message names the missing event).
        // Generous, because only a miss waits it out: a busy machine must not look like one.
        kotlinx.coroutines.withTimeoutOrNull(20_000) {
            var found: ch.qos.logback.classic.spi.ILoggingEvent? = null
            while (found == null) {
                found = events.firstOrNull(predicate)
                if (found == null) kotlinx.coroutines.delay(50)
            }
            found
        }
}

/**
 * audit() fields travel as SLF4J key/values, not in the message text — and TYPED: ids arrive
 * as Longs, flags as Booleans, so compare with the same type the emitter used.
 */
fun ch.qos.logback.classic.spi.ILoggingEvent.hasKeyValue(key: String, value: Any?) =
    keyValuePairs?.any { it.key == key && it.value == value } == true

/** The audit-trail capture scaffold: attaches to the audit logger and always detaches. */
suspend fun <T> withAuditCapture(block: suspend (LogCapture) -> T): T {
    val capture = LogCapture("ch.nokillswit.audit")
    return try {
        block(capture)
    } finally {
        capture.detach()
    }
}

/** Bootstrap/prod-mode scaffold: whatever [block] does to the seed admin is restored after. */
suspend fun withSeedRestored(block: suspend () -> Unit) {
    try {
        block()
    } finally {
        TestSeedState.restoreSeedAccounts()
    }
}

/** Asserts the app refuses to start and that the failure cause chain mentions [messagePart]. */
suspend fun assertStartupFails(messagePart: String, start: suspend () -> Unit) {
    val failure = runCatching { start() }.exceptionOrNull()
    kotlin.test.assertNotNull(failure, "startup must fail closed")
    val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
    kotlin.test.assertTrue(messagePart in messages, "unexpected startup failure: $messages")
}

/** A fresh blocklist service (own cache) over the shared container DB, with an injected clock. */
internal fun newTokenBlocklistService(clock: () -> Long): ch.nokillswit.auth.TokenBlocklistService =
    ch.nokillswit.auth.TokenBlocklistService(sharedTestDatabase, clock)

internal fun newAuthSessionService(clock: () -> Long): ch.nokillswit.auth.AuthSessionService =
    ch.nokillswit.auth.AuthSessionService(sharedTestDatabase, clock)

internal fun newPasswordResetService(ttlMillis: Long = 900_000, clock: () -> Long = System::currentTimeMillis) =
    ch.nokillswit.auth.PasswordResetService(sharedTestDatabase, ttlMillis, clock)

internal suspend fun resetTokenHashes(userId: UInt): List<String> = suspendTransaction(sharedTestDatabase) {
    with(ch.nokillswit.auth.PasswordResetService.Tokens) {
        selectAll().where { this@with.userId eq userId }.toList().map { it[tokenHash] }
    }
}

/** [PasswordResetService.complete]'s own digest, duplicated here so a test can insert a raw
 *  grant row `issue` would never produce (e.g. one targeting a service account) — the only way
 *  to exercise `complete`'s defense-in-depth `lockUser` check for a row that could never be
 *  issued in the first place. */
private fun rawResetTokenDigest(token: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))
        .joinToString("") { "%02x".format(it) }

/** Inserts a `password_reset_tokens` row directly, bypassing [ch.nokillswit.auth.PasswordResetService.issue]
 *  (and the `lockUser` check it applies before ever minting a token) — the `TestUsers.forcePromoteToAdmin`
 *  idiom applied to reset grants. */
internal suspend fun deleteRawResetGrants(userId: UInt) {
    suspendTransaction(sharedTestDatabase) {
        with(ch.nokillswit.auth.PasswordResetService.Tokens) {
            deleteWhere { this@with.userId eq userId }
        }
    }
}

internal suspend fun insertRawResetGrant(rawToken: String, userId: UInt, authVersion: Long, expiresAt: Long) {
    suspendTransaction(sharedTestDatabase) {
        with(ch.nokillswit.auth.PasswordResetService.Tokens) {
            insert {
                it[tokenHash] = rawResetTokenDigest(rawToken)
                it[this@with.userId] = userId
                it[this@with.authVersion] = authVersion
                it[this@with.expiresAt] = expiresAt
            }
        }
    }
}

private val sharedTestDatabase: R2dbcDatabase by lazy {
    R2dbcDatabase.connect(
        url = PostgresTestSupport.r2dbcUrl,
        user = PostgresTestSupport.user,
        password = PostgresTestSupport.password,
    )
}

/** The shared container database, for fixtures outside this file. */
internal fun sharedDatabaseForTests(): R2dbcDatabase = sharedTestDatabase

/** A key that reaches everything, for the tests that are not about what a key reaches. */
internal suspend fun ch.nokillswit.integration.IntegrationClientService.create(
    name: String,
    createdBy: UInt,
    scope: ch.nokillswit.integration.IntegrationScope = ch.nokillswit.integration.IntegrationScope.READ,
) = create(name, createdBy, ch.nokillswit.integration.KeyAccess.toEverything(scope))

object TestIntegrationClients {
    val service: ch.nokillswit.integration.IntegrationClientService by lazy {
        ch.nokillswit.integration.IntegrationClientService(sharedTestDatabase)
    }
}

/**
 * Waits, polling `pg_blocking_pids`, until some backend waits for a lock that the backend [holderPid] holds, and fails after 15 s. The
 * deterministic way to order a writer behind a held lock, with no sleep.
 */
internal suspend fun awaitBlockedBy(holderPid: Int) = withContext(Dispatchers.IO) {
    val url = PostgresTestSupport.jdbcUrl
    java.sql.DriverManager.getConnection(url, PostgresTestSupport.user, PostgresTestSupport.password).use { observer ->
        withTimeout(15_000) {
            observer.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))").use { query ->
                query.setInt(1, holderPid)
                while (!query.executeQuery().use { it.next(); it.getBoolean(1) }) delay(25)
            }
        }
    }
}

/**
 * Waits, polling `pg_blocking_pids`, until some backend waits for a lock held by a backend that itself waits for a lock that
 * [holderPid] holds: a second writer queued behind a first one that is stuck behind the holder. Orders two real writers with no
 * sleep (the first stuck at the holder, the second at the first), so a test can say which of them went first.
 */
internal suspend fun awaitBlockedBehindWaiterOf(holderPid: Int) = withContext(Dispatchers.IO) {
    val url = PostgresTestSupport.jdbcUrl
    java.sql.DriverManager.getConnection(url, PostgresTestSupport.user, PostgresTestSupport.password).use { observer ->
        withTimeout(15_000) {
            observer.prepareStatement(
                """SELECT EXISTS (SELECT 1 FROM pg_stat_activity w, unnest(pg_blocking_pids(w.pid)) AS b(pid)
                    WHERE b.pid IN (SELECT x.pid FROM pg_stat_activity x WHERE ? = ANY(pg_blocking_pids(x.pid))))""",
            ).use { query ->
                query.setInt(1, holderPid)
                while (!query.executeQuery().use { it.next(); it.getBoolean(1) }) delay(25)
            }
        }
    }
}

/**
 * A second connection that holds the locks of [lockSql] (statements run in order, in one open transaction) until it is released, so
 * a test can order a writer behind them: [awaitBlockedBy] its [pid], then change something through [connection] and commit, or
 * just [release].
 */
internal class LockHolder(val connection: java.sql.Connection, val pid: Int) {
    private var closed = false

    /** Rolls back and closes; a second call does nothing. */
    fun close() {
        if (closed) return
        closed = true
        try { connection.rollback() } finally { connection.close() }
    }
}

internal suspend fun holdLocks(
    vararg lockSql: String,
    url: String = PostgresTestSupport.jdbcUrl,
): LockHolder = withContext(Dispatchers.IO) {
    val connection = java.sql.DriverManager.getConnection(url, PostgresTestSupport.user, PostgresTestSupport.password)
    try {
        connection.autoCommit = false
        val pid = connection.createStatement().use { statement ->
            lockSql.forEach { statement.execute(it) }
            statement.executeQuery("SELECT pg_backend_pid()").use { it.next(); it.getInt(1) }
        }
        LockHolder(connection, pid)
    } catch (failure: Throwable) {
        // A statement of its own failed: nobody holds this connection yet, so nobody else would close it.
        runCatching { connection.rollback() }
        connection.close()
        throw failure
    }
}

/** Releases even when the calling coroutine was cancelled. */
internal suspend fun LockHolder.release() = withContext(NonCancellable + Dispatchers.IO) { close() }

object TestSuggestions {
    val service: ch.nokillswit.suggestions.SuggestionService by lazy { ch.nokillswit.suggestions.SuggestionService(sharedTestDatabase) }

    /** A service with a cap of its own, so a test need not make 2,000 suggestions to reach it. */
    fun withCap(maxPending: Int) = ch.nokillswit.suggestions.SuggestionService(sharedTestDatabase, maxPending)
}

object TestUsers {
    val service: UserService by lazy { UserService(sharedTestDatabase) }

    suspend fun seed(
        email: String,
        password: String,
        name: String = "Test",
        role: UserRole = UserRole.ADMIN,
        language: String = "en",
    ): UInt = service.create(
        User(
            name = name,
            email = email,
            passwordHash = hashPassword(password, cost = 4),
            role = role,
            language = language,
        )
    )

    /**
     * Seeds a service account directly through [insertServiceAccountInTransaction] — the
     * only production writer is `IntegrationClientService` (a later change), so tests exercise
     * this seam the same way. Returns the new row's id.
     */
    suspend fun seedServiceAccount(name: String, email: String): UInt {
        val passwordHash = discardedServiceAccountPasswordHash()
        return suspendTransaction(sharedTestDatabase) {
            insertServiceAccountInTransaction(name, email, passwordHash)
        }
    }

    data class RawRow(
        val id: UInt,
        val email: String,
        val role: UserRole,
        val serviceAccount: Boolean,
        val markedAsDeleted: Boolean,
    )

    /** Direct row read bypassing [UserService]'s human()-only filtering — for asserting on a
     *  service account, which the whole `/api/v1/users` surface hides. */
    suspend fun rawRow(id: UInt): RawRow? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }.map {
            RawRow(
                id = it[UserService.Users.id].value,
                email = it[UserService.Users.email],
                role = UserRole.valueOf(it[UserService.Users.role]),
                serviceAccount = it[UserService.Users.serviceAccount],
                markedAsDeleted = it[UserService.Users.markedAsDeleted],
            )
        }.singleOrNull()
    }

    /**
     * Seeds a PASSWORDLESS SSO-linked account: a NULL `password_hash` and a unique
     * `(issuer, subject)` pair, through the ordinary [UserService.create] path.
     */
    suspend fun seedPasswordless(
        email: String,
        name: String = "SSO Person",
        role: UserRole = UserRole.USER,
        issuer: String = "https://idp.test/${java.util.UUID.randomUUID()}",
        subject: String = java.util.UUID.randomUUID().toString(),
    ): UInt = service.create(
        User(name = name, email = email, passwordHash = null, role = role, ssoIssuer = issuer, ssoSubject = subject),
    )

    /** Direct `UPDATE ... SET password_hash = NULL` — turns a seeded, already-logged-in user passwordless. */
    suspend fun clearPassword(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.passwordHash] = null
            }
        }
    }

    /**
     * A direct, unguarded write of the SSO identity pair — the [forcePromoteToAdmin] idiom for the
     * `ck_users_sso_identity_pair` / `ck_users_service_account_no_sso` constraints. Lets the
     * underlying R2DBC exception propagate.
     */
    suspend fun forceSsoIdentity(id: UInt, issuer: String?, subject: String?) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.ssoIssuer] = issuer
                it[UserService.Users.ssoSubject] = subject
            }
        }
    }

    /** The stored SSO subject, deleted rows included (`service.read` hides them). */
    suspend fun rawSsoSubject(id: UInt): String? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }
            .map { it[UserService.Users.ssoSubject] }.toList().single()
    }

    /** The raw stored hash (null = passwordless), bypassing the `human()` filtering. */
    suspend fun rawPasswordHash(id: UInt): String? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }
            .map { it[UserService.Users.passwordHash] }.toList().single()
    }

    /**
     * The row-level steps of [UserService.unlinkSso] with a pause in the middle: locks the row (FOR UPDATE), runs [whileLocked]
     * (the test holds the lock open there, given this transaction's backend pid so it can observe a contender blocked behind it
     * through `pg_blocking_pids`), then clears the SSO pair and bumps `auth_version`, committing at the end. Lets a test order a
     * concurrent reader deterministically against an unlink.
     */
    suspend fun unlinkHoldingLock(id: UInt, whileLocked: suspend (holderPid: Int) -> Unit) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.selectAll().where { UserService.Users.id eq id }.forUpdate().toList()
            val pid = exec("SELECT pg_backend_pid()", explicitStatementType = StatementType.SELECT) { row ->
                row.get(0, java.lang.Integer::class.java)!!.toInt()
            }?.toList()?.single() ?: error("pg_backend_pid() returned no row")
            whileLocked(pid)
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.ssoIssuer] = null
                it[UserService.Users.ssoSubject] = null
                it[UserService.Users.authVersion] = UserService.Users.authVersion + 1
            }
        }
    }

    /** Direct soft-delete for fixtures needing to bypass the endpoint's guards. */
    suspend fun softDelete(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.markedAsDeleted] = true
            }
        }
    }

    /**
     * A direct, unguarded `UPDATE ... SET role = 'ADMIN'` bypassing every service-side check —
     * pins the `ck_users_service_account_never_admin` CHECK constraint itself, the last
     * line of defense against a service account ever holding the management role even if
     * application code bypassed every other guard. Lets the underlying R2DBC exception
     * propagate to the caller.
     */
    suspend fun forcePromoteToAdmin(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.role] = UserRole.ADMIN.name
            }
        }
    }

    /**
     * A direct, unguarded `UPDATE ... SET service_account = TRUE` bypassing every service-side
     * write path — the [forcePromoteToAdmin] idiom applied the other way, for a USER-role human
     * the CHECK constraint still permits to flip. Lets a test prove a defense-in-depth
     * `service_account = FALSE` predicate refuses an ALREADY-ESTABLISHED row (a session, a
     * reset grant…), not merely a row that never existed for a fresh id.
     */
    suspend fun forceServiceAccount(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.serviceAccount] = true
            }
        }
    }

    /**
     * Runs [block] while the users in [soloAdminIds] are the ONLY active admins — every other
     * active ADMIN row (the seed admin and other tests' fixtures included) is temporarily
     * soft-deleted and restored in a finally. Backs the last-admin-protection tests, which
     * need the active-administrator count to be exact in the shared container.
     */
    suspend fun withSoloAdmins(soloAdminIds: Set<UInt>, block: suspend () -> Unit) {
        val parked: List<UInt> = suspendTransaction(sharedTestDatabase) {
            val others = UserService.Users.selectAll()
                .where {
                    (UserService.Users.role eq UserRole.ADMIN.name) and
                        (UserService.Users.markedAsDeleted eq false)
                }
                .map { it[UserService.Users.id].value }
                .toList()
                .filter { it !in soloAdminIds }
            UserService.Users.update({ UserService.Users.id inList others }) {
                it[UserService.Users.markedAsDeleted] = true
            }
            others
        }
        try {
            block()
        } finally {
            suspendTransaction(sharedTestDatabase) {
                UserService.Users.update({ UserService.Users.id inList parked }) {
                    it[UserService.Users.markedAsDeleted] = false
                }
            }
        }
    }
}

// Bootstrap tests (and prod-mode boot tests) rotate the seed admin password in the SHARED
// container. Call this afterwards to put the V3 seed state back so later tests (and re-runs)
// see the pristine seed.
object TestSeedState {
    suspend fun restoreSeedAccounts() {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.email eq SEED_ADMIN_EMAIL }) {
                it[UserService.Users.passwordHash] = SEED_PASSWORD_HASH
                it[UserService.Users.markedAsDeleted] = false
                it[UserService.Users.passwordChangedAt] = 0
                // A test flipping the seed admin's language must not leak into other tests.
                it[UserService.Users.language] = "en"
            }
        }
    }
}

/** Whether this or a cause is PostgreSQL's `query_canceled` (SQLSTATE 57014), what `statement_timeout` raises. */
fun Throwable.isQueryCanceled(): Boolean =
    generateSequence(this) { it.cause }.any { it is io.r2dbc.spi.R2dbcException && it.sqlState == "57014" }

/**
 * Whether this or a cause is the client-side response deadline (`infra/db/ResponseDeadline.kt`, SQLSTATE 08006), what a frozen
 * database raises after `postgres.responseTimeoutSeconds`; never `isQueryCanceled()`, which is the server's own cancel.
 */
fun Throwable.isResponseTimeout(): Boolean =
    generateSequence(this) { it.cause }.any { it is ch.nokillswit.infra.db.DatabaseResponseTimeoutException }
