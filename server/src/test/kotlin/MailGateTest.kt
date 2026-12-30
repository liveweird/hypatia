package ch.nokillswit

import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.auth.PasswordResetRequest
import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.users.UserFeaturesUpdateRequest
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlinx.coroutines.channels.Channel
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
        configureApp()
        mailGate { gate.get() }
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
        suspend fun mailEnabled() = client.get("/api/v1/login/options").body<LoginOptionsResponse>().mailEnabled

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
}
