package ch.nokillswit

import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserResponse
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserSuggestionMailRequest
import ch.nokillswit.users.UserUpdateRequest
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The person's own choice to be written to about suggestions that wait: off until they turn it on, theirs alone (an administrator is
 * refused like anybody else), idempotent, audited with from and to, readable in the user's response. When the mail goes out and
 * what it says is `SuggestionMailTest`.
 */
class UserSuggestionMailTest {
    private fun path(id: UInt) = "/api/v1/users/$id/suggestion-mail"

    @Test
    fun `it is off until the person turns it on, and turning it on or off again changes nothing and says nothing`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("mail-self")
        val id = TestUsers.seed(email, "pw-123456789", role = UserRole.USER)
        val me = authedClient(email, "pw-123456789")
        val admin = seededClient("mail-admin", UserRole.ADMIN)
        assertFalse(me.get("/api/v1/users/$id").body<UserResponse>().suggestionMail)

        withAuditCapture { capture ->
            assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(true)).status)
            assertTrue(me.get("/api/v1/users/$id").body<UserResponse>().suggestionMail)
            assertTrue(admin.get("/api/v1/users/$id").body<UserResponse>().suggestionMail, "an administrator may read the choice")
            val on = assertNotNull(capture.awaitEvent { it.message == "user.suggestion_mail_changed" })
            assertTrue(on.hasKeyValue("targetUserId", id.toLong()))
            assertTrue(on.hasKeyValue("byUserId", id.toLong()))
            assertTrue(on.hasKeyValue("from", false))
            assertTrue(on.hasKeyValue("to", true))

            assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(true)).status)
            assertEquals(1, capture.events.count { it.message == "user.suggestion_mail_changed" }, "a same-value PUT is not audited")

            assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(false)).status)
            assertFalse(me.get("/api/v1/users/$id").body<UserResponse>().suggestionMail)
            assertEquals(2, capture.events.count { it.message == "user.suggestion_mail_changed" })
        }
    }

    @Test
    fun `nobody else may, an administrator included, and the guard comes before the body`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("mail-target")
        val id = TestUsers.seed(email, "pw-123456789", role = UserRole.USER)
        val admin = seededClient("mail-boss", UserRole.ADMIN)
        val stranger = seededClient("mail-stranger", UserRole.USER)
        val owner = authedClient(email, "pw-123456789")

        for (other in listOf(admin, stranger)) {
            assertEquals(HttpStatusCode.Forbidden, other.putJson(path(id), UserSuggestionMailRequest(true)).status)
            val unreadable = other.put(path(id)) {
                contentType(ContentType.Application.Json)
                setBody("""{"enabled":"yes please"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, unreadable.status, "403 wins over 400")
        }
        val unknown = admin.putJson(path(999_999u), UserSuggestionMailRequest(true))
        assertEquals(HttpStatusCode.Forbidden, unknown.status, "no word on who exists")
        assertFalse(owner.get("/api/v1/users/$id").body<UserResponse>().suggestionMail)

        val unreadable = owner.put(path(id)) {
            contentType(ContentType.Application.Json)
            setBody("""{"enabled":"yes please"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, unreadable.status)
        // An administrator may of course choose it for themselves.
        val adminId = TestUsers.seed(uniqueEmail("mail-own-admin"), "pw-123456789", role = UserRole.ADMIN)
        assertEquals(HttpStatusCode.NoContent, authedClientFor(adminId).putJson(path(adminId), UserSuggestionMailRequest(true)).status)
        TestUsers.service.setSuggestionMail(adminId, false)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.authedClientFor(id: UInt): io.ktor.client.HttpClient {
        val email = checkNotNull(TestUsers.rawRow(id)).email
        return authedClient(email, "pw-123456789")
    }

    @Test
    fun `an administrator's update of the whole person and a change of role never touch the choice`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("mail-update")
        val id = TestUsers.seed(email, "pw-123456789", role = UserRole.USER)
        val admin = seededClient("mail-update-admin", UserRole.ADMIN)
        fun update(name: String, roles: List<UserRole>) = UserUpdateRequest(name = name, email = email, roles = roles)
        suspend fun chosen() = admin.get("/api/v1/users/$id").body<UserResponse>().suggestionMail

        assertFalse(chosen())
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$id", update("Renamed", listOf(UserRole.ADMIN))).status)
        assertFalse(chosen(), "an update does not sign anybody up")

        // A change of role ends the person's sessions, so they sign in afresh each time they want to choose.
        val me = authedClient(email, "pw-123456789")
        assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(true)).status)
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$id", update("Renamed again", emptyList())).status)
        assertTrue(chosen(), "a change of name and role keeps what the person chose")
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$id", update("And again", listOf(UserRole.ADMIN))).status)
        assertTrue(chosen())

        val again = authedClient(email, "pw-123456789")
        assertEquals(HttpStatusCode.NoContent, again.putJson(path(id), UserSuggestionMailRequest(false)).status)
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$id", update("Last", emptyList())).status)
        assertFalse(chosen(), "and what they turned off stays off")
    }

    @Test
    fun `no key of any scope can choose it`() = testApplication {
        configureApp()
        startApplication()
        val email = uniqueEmail("mail-key-owner")
        val owner = TestUsers.seed(email, "pw")
        val plain = jsonClient()
        for (scope in IntegrationScope.entries) {
            val (clientId, key) = TestIntegrationClients.service.create("Mail probe ${scope.name}", owner, scope)
            try {
                val denied = plain.put(path(owner)) {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"enabled":true}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, denied.status, "$scope")
            } finally {
                TestIntegrationClients.service.revoke(clientId)
            }
        }
    }

    @Test
    fun `a deployment that cannot send mail does not take it on, takes it off, and says so in the sign-in options`() = testApplication {
        configureApp()
        mailOff()
        startApplication()
        val email = uniqueEmail("mail-none")
        val id = TestUsers.seed(email, "pw-123456789", role = UserRole.USER)
        val me = authedClient(email, "pw-123456789")

        assertFalse(jsonClient().get("/api/v1/login/options").body<LoginOptionsResponse>().mailEnabled)
        assertEquals(HttpStatusCode.ServiceUnavailable, me.putJson(path(id), UserSuggestionMailRequest(true)).status)
        assertFalse(me.get("/api/v1/users/$id").body<UserResponse>().suggestionMail)
        assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(false)).status)
    }

    @Test
    fun `mail settings that cannot be read are mail that cannot be sent, and it can still be turned off`() = testApplication {
        configureApp()
        mailGate { error("the settings cannot be read") }
        startApplication()
        val email = uniqueEmail("mail-unread")
        val id = TestUsers.seed(email, "pw")
        val me = authedClient(email, "pw")

        val refused = me.putJson(path(id), UserSuggestionMailRequest(true))

        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status, refused.bodyAsText())
        assertFalse("settings cannot be read" in refused.bodyAsText())
        assertEquals(HttpStatusCode.NoContent, me.putJson(path(id), UserSuggestionMailRequest(false)).status)
    }

    @Test
    fun `the sign-in options say that this deployment sends mail`() = testApplication {
        usePostgresTestcontainer()
        assertTrue(jsonClient().get("/api/v1/login/options").body<LoginOptionsResponse>().mailEnabled)
    }

    @Test
    fun `a service account is never signed up, not even by SQL`() = testApplication {
        usePostgresTestcontainer()
        val account = TestUsers.seedServiceAccount("mail-bot", "mail-bot-${java.util.UUID.randomUUID()}@hypatia.invalid")
        assertFalse(checkNotNull(TestUsers.rawRow(account)).markedAsDeleted)
        assertEquals(null, TestUsers.service.setSuggestionMail(account, true), "the users surface does not know it")
    }
}
