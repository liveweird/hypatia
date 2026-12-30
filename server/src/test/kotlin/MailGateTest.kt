package ch.nokillswit

import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.auth.PasswordResetConfirmRequest
import ch.nokillswit.auth.PasswordResetRequest
import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.catalog.DueImport
import ch.nokillswit.infra.mail.MailEnabledHint
import ch.nokillswit.infra.mail.MailGate
import ch.nokillswit.infra.mail.MailHintClockKey
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.sync.ImportNotices
import ch.nokillswit.sync.ScheduledImport
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.SyncSummary
import ch.nokillswit.users.UserFeaturesUpdateRequest
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The seam of outgoing mail (infra/mail/Mail.kt): every consumer asks the gate at the moment of use, so nothing needs a restart. */
class MailGateTest {
    private class Sent(val to: String, val body: String)

    private class Post : Mailer {
        val sent = Channel<Sent>(Channel.UNLIMITED)

        override suspend fun send(to: String, subject: String, body: String) {
            sent.send(Sent(to, body))
        }

        suspend fun next() = withTimeout(20_000) { sent.receive() }
    }

    @Test
    fun `a running application follows a changed gate at MFA login and password reset`() = testApplication {
        val gate = AtomicReference<MailNow?>(null)
        val clock = AtomicLong()
        configureApp()
        mailGate { gate.get() }
        hintClock(clock)
        startApplication()
        val adminEmail = uniqueEmail("gate-admin")
        TestUsers.seed(email = adminEmail, password = "pw-123456789")
        val admin = authedClient(adminEmail, "pw-123456789")
        val withCode = uniqueEmail("gate-mfa")
        val withCodeId = TestUsers.seed(email = withCode, password = "pw-123456789", role = UserRole.USER)
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/users/$withCodeId/features", UserFeaturesUpdateRequest(emptyList())).status,
        )
        val first = uniqueEmail("gate-reset-first")
        TestUsers.seed(email = first, password = "pw-123456789", role = UserRole.USER)
        val second = uniqueEmail("gate-reset-second")
        TestUsers.seed(email = second, password = "pw-123456789", role = UserRole.USER)
        val client = jsonClient()

        suspend fun signIn() = client.postJson("/api/v1/login", LoginRequest(withCode, "pw-123456789")).status
        suspend fun reset(email: String) = client.postJson("/api/v1/password-reset", PasswordResetRequest(email)).status
        // The sign-in page is told by a hint that is kept a while: each question here is a while after the last.
        suspend fun mailEnabled(): Boolean {
            clock.addAndGet(HINT_KEPT_NANOS)
            return client.get("/api/v1/login/options").body<LoginOptionsResponse>().mailEnabled
        }

        assertEquals(false, mailEnabled())
        assertEquals(HttpStatusCode.ServiceUnavailable, signIn())
        assertEquals(HttpStatusCode.ServiceUnavailable, reset(first))

        val post = Post()
        gate.set(MailNow(post, "https://first.mail.test"))
        assertEquals(true, mailEnabled())
        assertEquals(HttpStatusCode.OK, signIn())
        assertEquals(withCode, post.next().to)
        assertEquals(HttpStatusCode.Accepted, reset(first))
        assertContains(post.next().body, "https://first.mail.test/reset-password/confirm#token=")

        val other = Post()
        gate.set(MailNow(other, "https://second.mail.test"))
        assertEquals(HttpStatusCode.Accepted, reset(second))
        assertContains(other.next().body, "https://second.mail.test/reset-password/confirm#token=")

        gate.set(null)
        assertEquals(HttpStatusCode.ServiceUnavailable, signIn())
        assertEquals(HttpStatusCode.ServiceUnavailable, reset(second))
    }

    @Test
    fun `a gate that cannot answer refuses an MFA login and a reset with 503, and neither the sign-in page nor a confirmation fails`() =
        testApplication {
            val gate = AtomicReference<MailGate>(fixedMail(Post()))
            val clock = AtomicLong()
            configureApp()
            mailGate { gate.get().now() }
            hintClock(clock)
            startApplication()
            val email = uniqueEmail("gate-throws")
            val id = TestUsers.seed(email = email, password = "pw-123456789")
            val admin = authedClient(email, "pw-123456789")
            val withCode = admin.putJson("/api/v1/users/$id/features", UserFeaturesUpdateRequest(emptyList()))
            assertEquals(HttpStatusCode.NoContent, withCode.status)
            val grant = "g".repeat(43)
            insertRawResetGrant(grant, id, 0, System.currentTimeMillis() + 60_000)
            val client = jsonClient()
            suspend fun options() = client.get("/api/v1/login/options")

            gate.set { error("the database is away, said with a secret reason") }
            // Never read yet: the sign-in page is told there is no mail, and is served.
            options().let {
                assertEquals(HttpStatusCode.OK, it.status)
                assertEquals(false, it.body<LoginOptionsResponse>().mailEnabled)
            }
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                withAuditCapture { audit ->
                    assertEquals(HttpStatusCode.ServiceUnavailable, client.login(email, "pw-123456789").status)
                    assertNotNull(audit.awaitEvent { it.message == "login.mfa_unavailable" && it.hasKeyValue("email", email) })
                    for (address in listOf(email, uniqueEmail("nobody"))) {
                        val reset = client.postJson("/api/v1/password-reset", PasswordResetRequest(address))
                        assertEquals(HttpStatusCode.ServiceUnavailable, reset.status)
                    }
                }
                assertFalse("secret reason" in log.text(), "the class of the failure alone is logged")
            } finally {
                log.detach()
            }
            val confirmed = client.postJson("/api/v1/password-reset/confirm", PasswordResetConfirmRequest(grant, "chosen-password"))
            assertEquals(HttpStatusCode.NoContent, confirmed.status)

            // With a last answer, that one is served.
            gate.set(fixedMail(Post()))
            clock.addAndGet(HINT_KEPT_NANOS)
            assertEquals(true, options().body<LoginOptionsResponse>().mailEnabled)
            gate.set { error("away again") }
            clock.addAndGet(HINT_KEPT_NANOS)
            assertEquals(true, options().body<LoginOptionsResponse>().mailEnabled)
        }

    @Test
    fun `an import notice is not tried where mail is off or the gate cannot answer`() = runBlocking<Unit> {
        val due = DueImport(1u, "shop", 1u, mail = true, tellFailure = true)
        val run = SyncRunResponse(
            1u, 1u, SyncSource.CONNECTION, false, true, SyncStatus.FAILED, 0, 0, "Grace", false, null, null, SyncSummary(),
        )
        val outcome = ScheduledImport(run, changed = false)
        val asked = AtomicInteger()
        val off = ImportNotices(TestUsers.service) {
            asked.incrementAndGet()
            null
        }
        assertFalse(off.tell(due, outcome), "not done with: tried again with the next import")
        assertEquals(1, asked.get())
        val broken = ImportNotices(TestUsers.service) { error("away") }
        withAuditCapture { audit ->
            assertFalse(broken.tell(due, outcome))
            assertNotNull(audit.awaitEvent { it.message == "import_notice.send_failed" })
        }
    }

    @Test
    fun `the hint of the sign-in page is kept five seconds`() = runBlocking {
        val clock = AtomicLong()
        val hint = MailEnabledHint { clock.get() }
        val asked = AtomicInteger()
        var answer: MailNow? = MailNow(Post(), null)
        val gate = MailGate {
            asked.incrementAndGet()
            answer
        }

        assertEquals(true, hint.enabled(gate))
        answer = null
        clock.set(HINT_KEPT_NANOS - 1)
        assertEquals(true, hint.enabled(gate))
        assertEquals(1, asked.get())
        clock.set(HINT_KEPT_NANOS)
        assertEquals(false, hint.enabled(gate))
        assertEquals(2, asked.get())
    }

    @Test
    fun `those who ask while the hint is read wait for that one read, and a save meanwhile has it read again`() = runBlocking {
        val hint = MailEnabledHint { 0 }
        val asked = AtomicInteger()
        val reading = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<MailNow?>()
        val gate = MailGate {
            if (asked.incrementAndGet() == 1) {
                reading.complete(Unit)
                answer.await()
            } else {
                null
            }
        }
        withTimeout(20_000) {
            // Unconfined: each runs up to the read or to the wait for it before the next one is started.
            val first = List(10) { async(Dispatchers.Unconfined) { hint.enabled(gate) } }
            reading.await()
            assertEquals(1, asked.get())
            answer.complete(MailNow(Post(), null))
            assertEquals(List(10) { true }, first.awaitAll())
            assertEquals(1, asked.get())

            hint.forget()
            assertEquals(false, hint.enabled(gate))
            assertEquals(2, asked.get())
        }
    }

    @Test
    fun `a read that a save overtook is not kept`() = runBlocking {
        val hint = MailEnabledHint { 0 }
        val asked = AtomicInteger()
        val gate = MailGate {
            // Saved while the first read is under way.
            if (asked.incrementAndGet() == 1) hint.forget()
            MailNow(Post(), null)
        }
        assertEquals(true, hint.enabled(gate))
        assertEquals(true, hint.enabled(gate))
        assertEquals(2, asked.get())
    }

    @Test
    fun `a save in this instance is told by the sign-in page at once`() = testApplication {
        MailSettingsDatabase.emptySettings()
        configureApp(
            "postgres.jdbcUrl" to MailSettingsDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to MailSettingsDatabase.r2dbcUrl,
        )
        storedMail()
        // A clock that stands still: nothing expires by itself.
        hintClock(AtomicLong())
        startApplication()
        val (admin, _) = mailSignedIn()
        val client = jsonClient()
        suspend fun mailEnabled() = client.get("/api/v1/login/options").body<LoginOptionsResponse>().mailEnabled
        suspend fun save(transport: MailTransport, revision: Long) = assertEquals(
            HttpStatusCode.OK,
            admin.putJson(MAIL_SETTINGS_PATH, MailSettingsRequest(transport, null, null, null, null, null, null, null, revision)).status,
        )

        assertEquals(true, mailEnabled(), "never chosen is the log in development")
        save(MailTransport.OFF, 0)
        assertEquals(false, mailEnabled())
        save(MailTransport.LOG, 1)
        assertEquals(true, mailEnabled())
    }
}

private const val HINT_KEPT_NANOS = 5_000_000_000L

private fun ApplicationTestBuilder.hintClock(nanos: AtomicLong) = application { attributes.put(MailHintClockKey) { nanos.get() } }
