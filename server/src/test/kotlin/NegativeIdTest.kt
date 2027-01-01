package ch.nokillswit

import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.savedfilters.FilterView
import ch.nokillswit.savedfilters.FilterVisibility
import ch.nokillswit.savedfilters.SavedFilterRequest
import ch.nokillswit.users.PasswordUpdateRequest
import ch.nokillswit.users.UserFeaturesUpdateRequest
import ch.nokillswit.users.UserLanguageUpdateRequest
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserUpdateRequest
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `plugins/ErrorHandling.kt`'s pre-routing negative-id interceptor rejects EVERY `/api/` path segment that looks like a
 * negative integer, on every verb, before routing/auth ever runs (kotlinx's `UInt` decoding would otherwise silently WRAP a
 * negative segment via `toInt().toUInt()`). The OpenAPI spec advertises the `400` on each by-id operation; this test pins the
 * interceptor across all of them.
 */
class NegativeIdTest {

    @Test
    fun `a negative id segment answers 400 on every by-id operation`() = testApplication {
        usePostgresTestcontainer()
        val client = jsonClient()

        assertNegative400(client.get("/api/v1/users/-1"))
        assertNegative400(client.putJson("/api/v1/users/-1", UserUpdateRequest("n", "n@test", listOf(UserRole.USER))))
        assertNegative400(client.delete("/api/v1/users/-1"))
        assertNegative400(client.putJson("/api/v1/users/-1/features", UserFeaturesUpdateRequest(emptyList())))
        assertNegative400(client.putJson("/api/v1/users/-1/language", UserLanguageUpdateRequest("en")))
        assertNegative400(client.putJson("/api/v1/users/-1/password", PasswordUpdateRequest("a-new-password-123")))
        assertNegative400(client.delete("/api/v1/users/-1/sso"))
        assertNegative400(client.get("/api/v1/integration-clients/-1"))
        assertNegative400(client.post("/api/v1/integration-clients/-1/revoke"))
        assertNegative400(client.get("/api/v1/saved-filters/-1"))
        val filter = SavedFilterRequest("n", FilterVisibility.PRIVATE, FilterView.TABLES, emptyList())
        assertNegative400(client.putJson("/api/v1/saved-filters/-1", filter))
        assertNegative400(client.delete("/api/v1/saved-filters/-1"))
    }

    /** Where an id is no segment of the path, in a query or in a body, the decoding refuses it itself, once the caller is known. */
    @Test
    fun `a negative asset or database id of the graph positions is a 400`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("negative-id")

        val kept = client.post("/api/v1/graph/positions") {
            contentType(ContentType.Application.Json)
            setBody("""{"level":"TABLE","positions":[{"assetId":-1,"x":0,"y":0}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, kept.status)
        val forgotten = client.delete("/api/v1/graph/positions?level=TABLE&databaseId=-1")
        assertEquals(HttpStatusCode.BadRequest, forgotten.status)
        assertEquals("databaseId must be a non-negative integer", forgotten.body<ProblemDetail>().detail)
    }

    private suspend fun assertNegative400(response: HttpResponse) {
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("Path id must be a non-negative integer", response.body<ProblemDetail>().detail)
    }
}
