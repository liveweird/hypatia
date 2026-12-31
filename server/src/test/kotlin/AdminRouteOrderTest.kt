package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.TlsMode
import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
        HttpMethod.Post to "/api/v1/owners",
        HttpMethod.Put to "/api/v1/owners/999999999",
        HttpMethod.Delete to "/api/v1/owners/999999999",
        HttpMethod.Put to "/api/v1/owners/999999999/toadie-team",
        HttpMethod.Delete to "/api/v1/owners/999999999/toadie-team",
        HttpMethod.Post to "/api/v1/integration-clients",
        HttpMethod.Post to "/api/v1/integration-clients/999999999/revoke",
        HttpMethod.Put to "/api/v1/integration-clients/999999999/access",
        HttpMethod.Post to "/api/v1/users",
        HttpMethod.Put to "/api/v1/users/999999999",
        HttpMethod.Delete to "/api/v1/users/999999999",
        HttpMethod.Put to "/api/v1/users/999999999/features",
        HttpMethod.Delete to "/api/v1/users/999999999/sso",
        HttpMethod.Post to "/api/v1/toadie/refresh",
        HttpMethod.Put to "/api/v1/toadie/connection",
        HttpMethod.Post to "/api/v1/toadie/connection-test",
        HttpMethod.Put to "/api/v1/mail/settings",
        HttpMethod.Post to "/api/v1/mail/settings-test",
        HttpMethod.Put to "/api/v1/sso/settings",
        HttpMethod.Post to "/api/v1/sso/settings-test",
        HttpMethod.Put to "/api/v1/switches/AGENT_ACCESS",
        HttpMethod.Put to "/api/v1/switches/999999999",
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

    /** The certificates are read after the guard, so what is wrong with them is not something a person who may not ask is told. */
    @Test
    fun `a request with a private key where the certificates go is refused as 403 and the key is not read`() = testApplication {
        usePostgresTestcontainer()
        val user = catalogUser()
        val nobody = jsonClient()
        val key = TestCertificates.server("a.example.test").privateKeyPkcs8Pem()
        val texts = listOf(key, "x".repeat(40_000), "file:///etc/passwd")
        for (text in texts) {
            val connection = connectionTo("db.example.test", 5432, "orders", "reader", "pw", TlsMode.VERIFIED)
                .copy(trustedCertificates = text)
            val request = DatabaseRequest("x", DatabaseEngine.POSTGRESQL, connection)
            val refused = listOf(
                user.postJson("/api/v1/databases", request),
                user.putJson("/api/v1/databases/999999999", request),
            )
            for (response in refused) {
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.Forbidden, response.status, body)
                assertFalse(key.lines()[1] in body, "the key came back")
            }
            assertEquals(HttpStatusCode.Unauthorized, nobody.postJson("/api/v1/databases", request).status)
            assertEquals(HttpStatusCode.Unauthorized, nobody.putJson("/api/v1/databases/999999999", request).status)
        }
    }
}
