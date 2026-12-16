package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.plugins.API_MAX_JSON_DEPTH
import ch.nokillswit.plugins.API_MAX_JSON_VALUES
import ch.nokillswit.plugins.JSON_CHARSET_REFUSAL
import ch.nokillswit.plugins.JSON_DEPTH_REFUSAL
import ch.nokillswit.plugins.JSON_VALUES_REFUSAL
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The structural scan in front of every JSON `call.receive` body (`plugins/JsonShapeLimit.kt`: keyed on the BODY, not the
 * path): an over-deep or over-wide body is a `400` BEFORE ContentNegotiation builds a tree, on every route that decodes a JSON
 * document. The bodies are raw strings through a client WITHOUT the OpenAPI conformance plugin (they are deliberately not valid
 * requests).
 */
class JsonShapeLimitTest {

    private val tooDeep = "[".repeat(API_MAX_JSON_DEPTH + 10) + "]".repeat(API_MAX_JSON_DEPTH + 10)
    private val tooWide = "[" + "0,".repeat(API_MAX_JSON_VALUES) + "0]"

    private suspend fun ApplicationTestBuilder.rawClient(role: UserRole): HttpClient {
        val email = uniqueEmail("shape")
        TestUsers.seed(email = email, password = "pw", role = role)
        val token = jsonClient().login(email, "pw").body<LoginResponse>().token
        return createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") } }
    }

    private suspend fun HttpClient.rawPost(path: String, json: String): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private suspend fun HttpClient.rawPut(path: String, json: String): HttpResponse = put(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    /** A login-shaped body carrying [extra] as an unknown member: the scan judges the shape before any decode. */
    private fun loginDoc(extra: String) = """{"email":"nobody@test","password":"pw","extra":$extra}"""

    private fun userDoc(extra: String) = """{"name":"N","email":"nobody@test","password":"pw-123456789","roles":[],"extra":$extra}"""

    private suspend fun HttpResponse.assertRefused(label: String) {
        assertEquals(HttpStatusCode.BadRequest, status, "$label: ${bodyAsText()}")
        val text = bodyAsText()
        assertTrue(JSON_DEPTH_REFUSAL in text || JSON_VALUES_REFUSAL in text, "$label: $text")
    }

    @Test
    fun `an over-deep or over-wide body is a 400 on every route that decodes a document`() = testApplication {
        usePostgresTestcontainer()
        val admin = rawClient(UserRole.ADMIN)
        for ((shape, label) in listOf(tooDeep to "deep", tooWide to "wide")) {
            admin.rawPost("/api/v1/users", userDoc(shape)).assertRefused("user create/$label")
            admin.rawPut("/api/v1/users/1", userDoc(shape)).assertRefused("user update/$label")
            admin.rawPut("/api/v1/users/1/features", """{"disabledFeatures":[],"extra":$shape}""").assertRefused("features/$label")
            admin.rawPut("/api/v1/users/1/password", """{"password":"x","extra":$shape}""").assertRefused("password/$label")
            admin.rawPost("/api/v1/integration-clients", """{"name":"x","extra":$shape}""").assertRefused("integration client/$label")
            // The public routes decode a document too: no token is needed to be judged.
            createClient { }.rawPost("/api/v1/login", loginDoc(shape)).assertRefused("login/$label")
        }
    }

    @Test
    fun `the guards still run first and a gzip body is scanned decoded`() = testApplication {
        usePostgresTestcontainer()
        // 401: no token, nothing of the body is read.
        assertEquals(HttpStatusCode.Unauthorized, createClient { }.rawPost("/api/v1/users", userDoc(tooDeep)).status)
        // 403: a non-admin write is refused before the body is received.
        val user = rawClient(UserRole.USER)
        assertEquals(HttpStatusCode.Forbidden, user.rawPost("/api/v1/users", userDoc(tooDeep)).status)
        // The scan sees the DECODED bytes: a tiny gzip body that inflates into a too-wide document is refused the same way.
        val admin = rawClient(UserRole.ADMIN)
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(userDoc(tooWide).toByteArray()) }
        val gzipped = admin.post("/api/v1/users") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(out.toByteArray())
        }
        gzipped.assertRefused("gzip")
    }

    private suspend fun HttpClient.rawPostAt(encodedPath: String, json: String, contentType: String = "application/json"): HttpResponse =
        post {
            url {
                protocol = io.ktor.http.URLProtocol.HTTP
                host = "localhost"
                this.encodedPath = encodedPath
            }
            header(HttpHeaders.ContentType, contentType)
            setBody(json)
        }

    @Test
    fun `a non-canonical path reaches the same handler and the same scan`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.ADMIN)
        val document = userDoc(tooDeep)
        // Ktor's router drops empty segments and percent-decodes: both of these ARE POST /api/v1/users.
        for (path in listOf("//api/v1/users", "/api//v1/users", "/api/v1/%75sers", "/%61pi/v1/users")) {
            client.rawPostAt(path, document).assertRefused(path)
        }
    }

    @Test
    fun `a JSON body in a charset other than UTF-8 is refused before the byte scan`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        // UTF-16LE: the byte 0x22 (a quote) can sit inside another character, so an ASCII scan would desync from the decoder.
        val utf16 = client.post("/api/v1/login") {
            header(HttpHeaders.ContentType, "application/json; charset=utf-16le")
            setBody(loginDoc("{}").toByteArray(Charsets.UTF_16LE))
        }
        assertEquals(HttpStatusCode.BadRequest, utf16.status)
        assertContains(utf16.bodyAsText(), JSON_CHARSET_REFUSAL)
        val unknown = client.rawPostAt("/api/v1/login", loginDoc("{}"), "application/json; charset=nonsense")
        assertContains(unknown.bodyAsText(), JSON_CHARSET_REFUSAL)
        // UTF-8 spelled either way, or absent, is the normal case: the body reaches the route (an unknown account is its uniform 401).
        val plain = """{"email":"nobody@test","password":"pw"}"""
        val ok = client.rawPostAt("/api/v1/login", plain, "application/json; charset=UTF-8")
        assertEquals(HttpStatusCode.Unauthorized, ok.status)
    }

    @Test
    fun `non-JSON content types are not scanned`() = testApplication {
        usePostgresTestcontainer()
        val response = createClient { }.rawPostAt("/api/v1/login", tooWide, "text/plain")
        assertTrue(JSON_VALUES_REFUSAL !in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun `the refusal names which limit was hit and how to proceed, without echoing the body`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val deep = client.rawPost("/api/v1/login", loginDoc(tooDeep))
        assertContains(deep.bodyAsText(), JSON_DEPTH_REFUSAL)
        val wide = client.rawPost("/api/v1/login", loginDoc(tooWide))
        assertContains(wide.bodyAsText(), JSON_VALUES_REFUSAL)
        assertContains(wide.bodyAsText(), "split a larger batch")
        assertTrue(wide.bodyAsText().length < 500, "nothing of the body is echoed")
    }

    @Test
    fun `the value cap is aggregate per body, so many modest members are refused as a whole`() = testApplication {
        usePostgresTestcontainer()
        val array = (1..1001).joinToString(",", "[", "]")
        val members = (1..200).joinToString(",") { array }
        val response = createClient { }.rawPost("/api/v1/login", loginDoc("[$members]"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.bodyAsText(), JSON_VALUES_REFUSAL)
    }

    @Test
    fun `a gzip body inflating past the ceiling is a 413, read through the scan`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write("""{"email":"nobody@test","password":"pw","extra":"""".toByteArray())
            repeat(11 * 16) { gzip.write(ByteArray(64 * 1024) { ' '.code.toByte() }) }
            gzip.write("\"}".toByteArray())
        }
        val response = client.post("/api/v1/login") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(out.toByteArray())
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
    }

    @Test
    fun `a large but legitimate body is still accepted`() = testApplication {
        usePostgresTestcontainer()
        // 50,000 values: far beyond a real request, well within the caps — the scan lets the body through and the route's own decoder
        // answers (the login DTO refuses the unknown `extra` member with the generic schema 400, never the scan's fixed refusals).
        val values = (1..50_000).joinToString(",", "[", "]")
        val response = createClient { }.rawPost("/api/v1/login", loginDoc(values))
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.BadRequest, response.status, text.take(300))
        assertContains(text, "does not match the expected schema")
        assertTrue(JSON_VALUES_REFUSAL !in text && JSON_DEPTH_REFUSAL !in text, text.take(300))
    }

    @Test
    fun `a PUT to a missing id with a malformed-shape body is the 400, like any malformed body`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.ADMIN)
        // Documented order: the body is received (and scanned) where call.receive sits, before the service's 404 — exactly where a
        // syntactically malformed body's 400 already is.
        client.rawPut("/api/v1/users/999999", userDoc(tooDeep)).assertRefused("put/missing")
        val valid = """{"name":"N","email":"nobody@test","roles":[]}"""
        assertEquals(HttpStatusCode.NotFound, client.rawPut("/api/v1/users/999999", valid).status)
    }
}
