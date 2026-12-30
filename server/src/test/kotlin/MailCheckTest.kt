package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.MailProblem
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.mail.MAIL_TESTS_A_MINUTE
import ch.nokillswit.mail.MailCheck
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailSettingsService
import ch.nokillswit.mail.MailSettingsTestRequest
import ch.nokillswit.mail.MailSettingsTestResponse
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import java.net.ServerSocket
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val LOCAL = "127.0.0.1"
private const val USERNAME = "check@mail.test"
private const val STORED_PASSWORD = "the-stored-password"
private const val TYPED_PASSWORD = "a-typed-password"
private const val FROM = "hypatia@mail.test"
private const val PROVIDER_WORDS = "zxq-what-the-provider-says"

private val RECIPIENT = User(name = "Grace", email = "grace@mail.test", passwordHash = null, role = UserRole.ADMIN, language = "en")

private fun request(
    port: Int,
    host: String = LOCAL,
    encryption: MailEncryption = MailEncryption.NONE,
    username: String? = null,
    password: String? = null,
) = MailSettingsTestRequest(host, port, encryption, username, password, FROM)

private fun closedPort() = ServerSocket(0).use { it.localPort }

/** A mailer whose send does not come back until [release]. */
private class HeldMailer : Mailer {
    private val held = CountDownLatch(1)
    val began = CompletableDeferred<Unit>()

    override suspend fun send(to: String, subject: String, body: String) {
        began.complete(Unit)
        held.await(30, TimeUnit.SECONDS)
    }

    fun release() = held.countDown()
}

/** The test mail of the mail settings (`mail/MailCheck.kt`): where it goes, what it says, what comes of it and how often. */
class MailCheckTest {
    private val settings =
        MailSettingsService(MailSettingsDatabase.database, FieldCipher(strongEncryptionKey()), developmentMode = true)

    @BeforeTest
    fun emptySettings() {
        MailSettingsDatabase.emptySettings()
    }

    private suspend fun HttpClient.test(request: MailSettingsTestRequest): HttpResponse = postJson(MAIL_TEST_PATH, request)

    private fun SmtpServer.message(): MimeMessage =
        MimeMessage(Session.getInstance(Properties()), received.single().byteInputStream(Charsets.ISO_8859_1))

    private suspend fun problemOf(request: MailSettingsTestRequest, check: MailCheck = MailCheck(settings)): MailProblem? {
        val tested = check.test(request, RECIPIENT).result
        assertEquals(tested.problem == null, tested.ok)
        return tested.problem
    }

    @Test
    fun `the test mail goes to the caller's own address as the database has it, in their language and without a link`() =
        testApplication {
            startedOverMailDatabase()
            for ((language, subject) in listOf("en" to "Hypatia: test mail", "pl" to "Hypatia: wiadomość testowa")) {
                val (admin, email) = mailSignedIn(language = language)
                // Changed after the sign-in: what the token says is not where the mail goes.
                val moved = "moved-$email"
                MailSettingsDatabase.sql("UPDATE users SET email = '$moved' WHERE email = '$email'")
                SmtpServer().use { server ->
                    val response = admin.test(request(server.port))

                    assertEquals(MailSettingsTestResponse(ok = true, problem = null), response.body())
                    val message = server.message()
                    val recipients = message.getRecipients(Message.RecipientType.TO).map { it.toString() }
                    assertEquals(listOf(moved), recipients)
                    assertEquals(1, server.commands.count { it == "RCPT" })
                    assertEquals(subject, message.subject)
                    assertFalse("http" in (message.content as String), message.content as String)
                }
            }
            assertEquals("0", MailSettingsDatabase.rows("SELECT revision FROM mail_settings").single(), "a test saves nothing")
        }

    @Test
    fun `the stored password is sent to the stored server only`() = testApplication {
        startedOverMailDatabase()
        val admin = mailSignedIn().first
        SmtpServer(SmtpScript(auth = "235 welcome")).use { stored ->
            SmtpServer(SmtpScript(auth = "235 welcome")).use { other ->
                val saved = MailSettingsRequest(
                    MailTransport.SMTP, LOCAL, stored.port, MailEncryption.NONE, USERNAME, STORED_PASSWORD, FROM, null, 0,
                )
                assertEquals(HttpStatusCode.OK, admin.putJson(MAIL_SETTINGS_PATH, saved).status)

                withAuditCapture { audit ->
                    admin.test(request(stored.port, username = USERNAME))
                    admin.test(request(stored.port, username = USERNAME, password = TYPED_PASSWORD))
                    for (elsewhere in listOf(
                        request(other.port, username = USERNAME),
                        request(stored.port, host = "localhost", username = USERNAME),
                        request(stored.port, username = "somebody-else"),
                        request(stored.port, username = USERNAME, encryption = MailEncryption.STARTTLS),
                    )) {
                        val refused = admin.test(elsewhere)
                        assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
                        assertTrue("password" in refused.bodyAsText(), refused.bodyAsText())
                    }
                    admin.test(request(other.port, username = USERNAME, password = TYPED_PASSWORD))

                    assertEquals(listOf("$USERNAME:$STORED_PASSWORD", "$USERNAME:$TYPED_PASSWORD"), stored.signIns.toList())
                    assertEquals(listOf("$USERNAME:$TYPED_PASSWORD"), other.signIns.toList())
                    assertEquals(2, stored.connections.size)

                    val told = audit.events.filter { it.message == "mail.test_sent" }
                    assertEquals(listOf(true, true, false), told.map { event -> event.hasKeyValue("storedServer", true) })
                    for (event in told) {
                        assertTrue(event.hasKeyValue("ok", true))
                        assertTrue(event.hasKeyValue("host", LOCAL), "the host alone")
                        assertEquals(setOf("byUserId", "ok", "host", "storedServer"), event.keyValuePairs.map { it.key }.toSet())
                    }
                }
            }
        }
    }

    @Test
    fun `every reason why a mail does not go is one of the codes`() = runBlocking<Unit> {
        val found = mutableSetOf<MailProblem>()
        suspend fun expect(problem: MailProblem, script: SmtpScript, make: (Int) -> MailSettingsTestRequest = { request(it) }) {
            SmtpServer(script).use { assertEquals(problem, problemOf(make(it.port)), problem.name) }
            found += problem
        }
        expect(MailProblem.HOST_NOT_ALLOWED, SmtpScript()) { request(it, host = "169.254.169.254") }
        expect(MailProblem.UNREACHABLE, SmtpScript()) { request(closedPort()) }
        expect(MailProblem.TLS_FAILED, SmtpScript()) { request(it, encryption = MailEncryption.STARTTLS) }
        expect(MailProblem.SIGN_IN_REFUSED, SmtpScript(auth = "535 no")) { request(it, username = USERNAME, password = TYPED_PASSWORD) }
        expect(MailProblem.SENDER_REFUSED, SmtpScript(mailFrom = "550 no"))
        expect(MailProblem.RECIPIENT_REFUSED, SmtpScript(rcpt = "550 no"))
        expect(MailProblem.MESSAGE_REFUSED, SmtpScript(endOfMessage = "554 no"))
        expect(MailProblem.NOT_CONFIRMED, SmtpScript(closeAtEndOfMessage = true))

        // A send whose time is up while the server has not greeted yet.
        SmtpServer(SmtpScript(greetingDelayMillis = 3_000)).use { server ->
            val hasty = MailCheck(settings, mailer = { target ->
                SmtpMailer(
                    target.server.host, target.server.port, "", "", target.from, target.server.encryption,
                    timeUp = { delay(100) },
                )
            })
            assertEquals(MailProblem.TIMEOUT, problemOf(request(server.port), hasty))
            found += MailProblem.TIMEOUT
        }
        val broken = MailCheck(
            settings,
            mailer = { _ ->
                object : Mailer {
                    override suspend fun send(to: String, subject: String, body: String) = error(PROVIDER_WORDS)
                }
            },
        )
        assertEquals(MailProblem.INTERNAL_FAILURE, problemOf(request(25), broken))
        found += MailProblem.INTERNAL_FAILURE

        assertEquals(MailProblem.entries.toSet(), found)
    }

    @Test
    fun `one test runs at a time on an instance`() = runBlocking<Unit> {
        val mailer = HeldMailer()
        val check = MailCheck(settings, mailer = { _ -> mailer })
        coroutineScope {
            val first = async(Dispatchers.Default) { check.test(request(25), RECIPIENT) }
            withTimeout(20.seconds) { mailer.began.await() }

            val refused = assertFailsWith<TooManyRequestsException> { check.test(request(25), RECIPIENT) }

            assertEquals(5, refused.retryAfterSeconds)
            mailer.release()
            assertTrue(first.await().result.ok)
        }
    }

    @Test
    fun `ten tests are run in a minute on an instance, and a refused one is not counted`() = runBlocking<Unit> {
        var clock = 5_000L
        val sent = object : Mailer {
            override suspend fun send(to: String, subject: String, body: String) = Unit
        }
        val check = MailCheck(settings, mailer = { _ -> sent }, now = { clock })
        suspend fun refusedFor() =
            assertFailsWith<TooManyRequestsException> { check.test(request(25), RECIPIENT) }.retryAfterSeconds

        repeat(MAIL_TESTS_A_MINUTE) {
            assertTrue(check.test(request(25), RECIPIENT).result.ok)
            clock += 1_000
        }
        assertEquals(50, refusedFor())
        assertFailsWith<io.ktor.server.plugins.BadRequestException> { check.test(request(25, host = "a host"), RECIPIENT) }
        clock = 5_000L + 59_999
        assertEquals(1, refusedFor())
        clock += 1
        check.test(request(25), RECIPIENT)
        assertEquals(1, refusedFor(), "the second of the ten is a second younger")
    }

    @Test
    fun `the eleventh test of a minute is a 429 that says when to try again`() = testApplication {
        startedOverMailDatabase()
        val admin = mailSignedIn().first
        val nobody = closedPort()
        repeat(MAIL_TESTS_A_MINUTE) { assertEquals(HttpStatusCode.OK, admin.test(request(nobody)).status) }

        withAuditCapture { audit ->
            val refused = admin.test(request(nobody))

            assertEquals(HttpStatusCode.TooManyRequests, refused.status, refused.bodyAsText())
            assertTrue(checkNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)
            assertEquals(emptyList(), audit.events.filter { it.message.startsWith("mail.") })
        }
    }

    @Test
    fun `no word of the mail server's is in an answer, a log or an audit line`() = testApplication {
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            withAuditCapture { audit ->
                startedOverMailDatabase()
                val admin = mailSignedIn().first
                val refusal = "550 $PROVIDER_WORDS"
                val scripts = listOf(
                    SmtpScript(greeting = "554 $PROVIDER_WORDS"),
                    SmtpScript(auth = "535 $PROVIDER_WORDS"),
                    SmtpScript(mailFrom = refusal),
                    SmtpScript(rcpt = refusal),
                    SmtpScript(endOfMessage = refusal),
                )
                for (script in scripts) {
                    SmtpServer(script).use { server ->
                        val username = USERNAME.takeIf { script.auth != null }
                        val password = TYPED_PASSWORD.takeIf { script.auth != null }
                        val response = admin.test(request(server.port, username = username, password = password))
                        val body = response.bodyAsText()
                        assertEquals(HttpStatusCode.OK, response.status, body)
                        assertFalse(response.body<MailSettingsTestResponse>().ok, body)
                        assertFalse(PROVIDER_WORDS in body, body)
                    }
                }
                val told = audit.events.filter { it.message == "mail.test_sent" }
                assertEquals(
                    listOf("UNREACHABLE", "SIGN_IN_REFUSED", "SENDER_REFUSED", "RECIPIENT_REFUSED", "MESSAGE_REFUSED"),
                    told.map { event -> event.keyValuePairs.single { it.key == "problem" }.value },
                )
                assertTrue(told.all { it.hasKeyValue("ok", false) })
                val members = told.flatMap { it.keyValuePairs }.joinToString { "${it.key}=${it.value}" }
                assertFalse(PROVIDER_WORDS in members || TYPED_PASSWORD in members, members)
                assertFalse(PROVIDER_WORDS in log.text() || PROVIDER_WORDS in audit.text())
                assertFalse(TYPED_PASSWORD in log.text())
            }
        } finally {
            log.detach()
        }
    }
}
