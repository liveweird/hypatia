package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailSettingsState
import ch.nokillswit.mail.MailSettingsTestRequest
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val MAIL_SETTINGS_PATH = "/api/v1/mail/settings"
internal const val MAIL_TEST_PATH = "/api/v1/mail/settings-test"

private const val HOST = "smtp.routes.mail.test"
private const val USERNAME = "routes@mail.test"
private const val PASSWORD = "a-route-password-nobody-may-see"
private const val FROM = "hypatia@mail.test"
private const val PUBLIC_URL = "https://hypatia.mail.test"
private const val REVISION = "SELECT revision FROM mail_settings"

/** The application under test over [MailSettingsDatabase], so that what is saved here sends no mail of another test. */
internal suspend fun ApplicationTestBuilder.startedOverMailDatabase() {
    configureApp(
        "postgres.jdbcUrl" to MailSettingsDatabase.jdbcUrl,
        "postgres.r2dbcUrl" to MailSettingsDatabase.r2dbcUrl,
    )
    startApplication()
}

/** A new account of [MailSettingsDatabase], signed in, and its address. */
internal suspend fun ApplicationTestBuilder.mailSignedIn(
    role: UserRole = UserRole.ADMIN,
    language: String = "en",
): Pair<HttpClient, String> {
    val email = uniqueEmail("mail-routes")
    UserService(MailSettingsDatabase.database).create(
        User(name = "Grace $role", email = email, passwordHash = hashPassword("pw", cost = 4), role = role, language = language),
    )
    return authedClient(email, "pw") to email
}

private fun request(
    revision: Long,
    host: String? = HOST,
    password: String? = PASSWORD,
    from: String? = FROM,
    transport: MailTransport = MailTransport.SMTP,
) = MailSettingsRequest(transport, host, 587, MailEncryption.STARTTLS, USERNAME, password, from, PUBLIC_URL, revision)

private suspend fun HttpClient.state(): MailSettingsState = get(MAIL_SETTINGS_PATH).body()

private suspend fun HttpClient.save(request: MailSettingsRequest): HttpResponse = putJson(MAIL_SETTINGS_PATH, request)

private suspend fun HttpClient.sendRaw(method: String, body: String): HttpResponse =
    if (method == "put") {
        put(MAIL_SETTINGS_PATH) { contentType(ContentType.Application.Json); setBody(body) }
    } else {
        post(MAIL_TEST_PATH) { contentType(ContentType.Application.Json); setBody(body) }
    }

/** A save and a test as JSON, with [transport] and [encryption] as any word. */
private fun saveBody(transport: String = "SMTP", encryption: String = "STARTTLS", password: String = PASSWORD, revision: Long = 0) =
    """{"transport":"$transport","host":"$HOST","port":587,"encryption":"$encryption","username":"$USERNAME",""" +
        """"password":"$password","from":"$FROM","publicUrl":"$PUBLIC_URL","revision":$revision}"""

private fun testBody(encryption: String = "STARTTLS", password: String = PASSWORD) =
    """{"host":"$HOST","port":587,"encryption":"$encryption","username":"$USERNAME","password":"$password","from":"$FROM"}"""

/** The routes of the mail settings (`mail/MailRoutes.kt`); the test mail itself is `MailCheckTest`. */
class MailSettingsTest {
    @BeforeTest
    fun emptySettings() {
        MailSettingsDatabase.emptySettings()
    }

    private fun revision() = MailSettingsDatabase.rows(REVISION).single()

    @Test
    fun `only an administrator may see, save or test the settings, whatever is sent`() = testApplication {
        startedOverMailDatabase()
        val person = mailSignedIn(UserRole.USER).first
        val anonymous = jsonClient()

        assertEquals(HttpStatusCode.Forbidden, person.get(MAIL_SETTINGS_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(MAIL_SETTINGS_PATH).status)
        withAuditCapture { audit ->
            for (body in listOf("{", "{}", saveBody(), saveBody(transport = "PIGEON"), testBody())) {
                for (method in listOf("put", "test")) {
                    assertEquals(HttpStatusCode.Forbidden, person.sendRaw(method, body).status, "$method $body")
                    assertEquals(HttpStatusCode.Unauthorized, anonymous.sendRaw(method, body).status, "$method $body")
                }
            }
            assertEquals(emptyList(), audit.events.filter { it.message.startsWith("mail.") })
        }
        assertEquals("0", revision())
    }

    @Test
    fun `a save answers what it stored with who saved it, and the audit trail says what changed and never to what`() =
        testApplication {
            startedOverMailDatabase()
            val admin = mailSignedIn().first

            val first = admin.state()
            assertEquals(MailTransport.LOG, first.transport)
            assertNull(first.host)
            assertFalse(first.hasPassword)
            assertTrue(first.logAllowed)
            assertEquals(0, first.revision)

            withAuditCapture { audit ->
                val response = admin.save(request(first.revision))
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val saved = response.body<MailSettingsState>()
                assertEquals(MailTransport.SMTP, saved.transport)
                assertEquals(HOST, saved.host)
                assertEquals(587, saved.port)
                assertEquals(MailEncryption.STARTTLS, saved.encryption)
                assertEquals(USERNAME, saved.username)
                assertEquals(FROM, saved.from)
                assertEquals(PUBLIC_URL, saved.publicUrl)
                assertTrue(saved.hasPassword)
                assertFalse(saved.passwordUnreadable)
                assertFalse(saved.unusable)
                assertEquals(1, saved.revision)
                assertEquals("Grace ADMIN", saved.updatedByName)
                assertEquals(saved, admin.state())

                admin.save(request(saved.revision, password = null, from = "other@mail.test"))

                val events = audit.events.filter { it.message == "mail.settings_updated" }
                assertEquals(2, events.size)
                val (all, one) = events
                assertTrue(all.keyValuePairs.any { it.key == "byUserId" })
                assertTrue(all.hasKeyValue("transport", "SMTP"))
                for (changed in listOf("serverChanged", "passwordChanged", "fromChanged", "publicUrlChanged")) {
                    assertTrue(all.hasKeyValue(changed, true), changed)
                    assertTrue(one.hasKeyValue(changed, changed == "fromChanged"), changed)
                }
                val members = events.flatMap { it.keyValuePairs }.joinToString { "${it.key}=${it.value}" }
                assertFalse("mail.test" in members, members)
            }
        }

    @Test
    fun `the password is in no answer, log or audit event`() = testApplication {
        val secret = "secret-${UUID.randomUUID()}"
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            withAuditCapture { audit ->
                startedOverMailDatabase()
                val admin = mailSignedIn().first
                val answers = listOf(
                    admin.sendRaw("put", saveBody(password = secret)),
                    admin.get(MAIL_SETTINGS_PATH),
                    // Refused: the stored password for another server, and a password that is none.
                    admin.save(request(1, host = "elsewhere.mail.test", password = null)),
                    admin.sendRaw("put", saveBody(password = "$secret\\n", revision = 1)),
                    // Not read at all.
                    admin.sendRaw("put", """{"passwrd":"$secret"}"""),
                    admin.sendRaw("put", """{"password":"$secret","transport":"""),
                    admin.sendRaw("put", saveBody(transport = "PIGEON", password = secret)),
                    admin.sendRaw("test", testBody(encryption = "SSL", password = secret)),
                    admin.sendRaw("test", """{"password":"$secret","more":1}"""),
                    admin.put(MAIL_SETTINGS_PATH) { setBody(secret) },
                )
                assertEquals(HttpStatusCode.OK, answers.first().status, answers.first().bodyAsText())
                answers.drop(2).forEach { assertEquals(HttpStatusCode.BadRequest, it.status, it.bodyAsText()) }
                answers.forEach { assertFalse(secret in it.bodyAsText(), "${it.status} ${it.bodyAsText()}") }
                assertTrue(log.text().isNotEmpty())
                assertFalse(secret in log.text(), "no password in any log line")
                val members = audit.events.flatMap { it.keyValuePairs.orEmpty() }.joinToString { "${it.key}=${it.value}" }
                assertFalse(secret in members || secret in audit.text(), members)
                assertFalse(secret in MailSettingsDatabase.rows("SELECT password_enc FROM mail_settings").single())
            }
        } finally {
            log.detach()
        }
    }

    @Test
    fun `a save over one made meanwhile is a conflict and writes nothing`() = testApplication {
        startedOverMailDatabase()
        val admin = mailSignedIn().first
        val loaded = admin.state()
        assertEquals(HttpStatusCode.OK, admin.save(request(loaded.revision)).status)
        val before = admin.state()

        val response = admin.save(request(loaded.revision, from = "late@mail.test"))

        assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
        assertEquals("urn:hypatia:mail-settings-changed", response.body<ProblemDetail>().type)
        assertEquals(before, admin.state())
    }

    @Test
    fun `a word that is no transport or encryption is refused and nothing is written`() = testApplication {
        startedOverMailDatabase()
        val admin = mailSignedIn().first
        val refused = listOf(
            admin.sendRaw("put", saveBody(transport = "PIGEON")),
            admin.sendRaw("put", saveBody(encryption = "SSL")),
            admin.sendRaw("test", testBody(encryption = "SSL")),
        )
        for (response in refused) {
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertFalse("PIGEON" in body || "SSL\"" in body, body)
        }
        assertEquals("0", revision())
    }

    @Test
    fun `a test without a password for another server than the stored one is refused and no event`() = testApplication {
        startedOverMailDatabase()
        val admin = mailSignedIn().first
        admin.save(request(0))
        withAuditCapture { audit ->
            val response = admin.postJson(
                MAIL_TEST_PATH,
                MailSettingsTestRequest("elsewhere.mail.test", 587, MailEncryption.STARTTLS, USERNAME, null, FROM),
            )
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue("password" in body, body)
            assertFalse("elsewhere" in body, body)
            assertEquals(emptyList(), audit.events.filter { it.message.startsWith("mail.") })
        }
    }
}
