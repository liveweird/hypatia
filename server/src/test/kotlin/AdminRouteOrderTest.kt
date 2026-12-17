package ch.nokillswit

import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

/** 403 wins over 400 and 404 (`.claude/docs/authorization.md`): what only an administrator may do is refused before it is read. */
class AdminRouteOrderTest {
    private val writes = listOf(
        HttpMethod.Post to "/api/v1/databases",
        HttpMethod.Put to "/api/v1/databases/999999999",
        HttpMethod.Delete to "/api/v1/databases/999999999",
        HttpMethod.Post to "/api/v1/databases/999999999/connection-test",
        HttpMethod.Post to "/api/v1/databases/999999999/sync-runs",
        HttpMethod.Post to "/api/v1/databases/999999999/schema-document",
        HttpMethod.Post to "/api/v1/classifications",
        HttpMethod.Put to "/api/v1/classifications/999999999",
        HttpMethod.Delete to "/api/v1/classifications/999999999",
        HttpMethod.Post to "/api/v1/integration-clients",
        HttpMethod.Post to "/api/v1/integration-clients/999999999/revoke",
        HttpMethod.Post to "/api/v1/users",
        HttpMethod.Put to "/api/v1/users/999999999",
        HttpMethod.Delete to "/api/v1/users/999999999",
        HttpMethod.Put to "/api/v1/users/999999999/features",
        HttpMethod.Delete to "/api/v1/users/999999999/sso",
    )

    private suspend fun HttpClient.sendGarbage(method: HttpMethod, path: String) = request(path) {
        this.method = method
        if (method != HttpMethod.Delete) {
            contentType(ContentType.Application.Json)
            setBody("{")
        }
    }.status

    @Test
    fun `somebody who is no administrator is refused whatever they send and wherever`() = testApplication {
        usePostgresTestcontainer()
        val user = catalogUser()
        val nobody = jsonClient()
        for ((method, path) in writes) {
            assertEquals(HttpStatusCode.Forbidden, user.sendGarbage(method, path), "${method.value} $path")
            assertEquals(HttpStatusCode.Unauthorized, nobody.sendGarbage(method, path), "${method.value} $path")
        }
    }
}
