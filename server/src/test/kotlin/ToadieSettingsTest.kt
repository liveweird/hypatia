package ch.nokillswit

import ch.nokillswit.catalog.ToadieConfigException
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.catalog.toadieBrowserUrl
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `TOADIE_BROWSER_URL`: where links into Toadie start. Only ever drawn as a link by the SPA, never fetched. */
class ToadieSettingsTest {
    private fun refused(value: String): String = assertFailsWith<ToadieConfigException> { toadieBrowserUrl(value) }.message.orEmpty()

    @Test
    fun `no address is none, however it is spelled`() {
        assertNull(toadieBrowserUrl(null))
        assertNull(toadieBrowserUrl(""))
        assertNull(toadieBrowserUrl("   "))
    }

    @Test
    fun `an absolute http or https address is kept, with its path prefix, and loses its trailing slash`() {
        assertEquals("https://toadie.example.com", toadieBrowserUrl("https://toadie.example.com"))
        assertEquals("https://toadie.example.com", toadieBrowserUrl("  https://toadie.example.com/  "))
        assertEquals("http://localhost:8082", toadieBrowserUrl("http://localhost:8082/"))
        assertEquals("https://example.com/toadie", toadieBrowserUrl("https://example.com/toadie/"))
        assertEquals("https://example.com/a/b", toadieBrowserUrl("https://example.com/a/b///"))
        assertEquals("https://example.com:8443/t", toadieBrowserUrl("https://example.com:8443/t"))
        assertEquals("https://toadie.example.com", toadieBrowserUrl("HTTPS://toadie.example.com"), "the scheme is folded, nothing else is")
        assertEquals("http://[::1]:8082", toadieBrowserUrl("http://[::1]:8082"))
    }

    @Test
    fun `anything else refuses to start, naming the setting and never the value`() {
        val secret = "hunter2"
        for (value in listOf(
            "toadie.example.com",
            "/toadie",
            "ftp://toadie.example.com",
            "javascript:alert(1)",
            "https://",
            "https:///x",
            "https://user:$secret@toadie.example.com",
            "https://$secret@toadie.example.com",
            "https://toadie.example.com?x=$secret",
            "https://toadie.example.com/?",
            "https://toadie.example.com/#$secret",
            "https://toadie.example.com/a b",
            "https://toadie.example.com/\u0000",
            "https://toadie.example.com:99999",
            "https://toadie.example.com:0",
            "https://toadie_example.com",
            "https://example.com/" + "a".repeat(2100),
        )) {
            val message = refused(value)
            assertTrue("toadie.browserUrl" in message && "TOADIE_BROWSER_URL" in message, message)
            assertFalse(secret in message || "toadie.example.com" in message, "a refusal says what is wrong, never the address: $message")
        }
    }

    @Test
    fun `the app answers with the address that is set, normalised, and with none where there is none`() = testApplication {
        configureApp("toadie.browserUrl" to " https://toadie.example.test/prefix/ ")
        startApplication()
        val client = seededClient("toadie-settings")
        val response = client.get("/api/v1/toadie")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ToadieSettings("https://toadie.example.test/prefix"), response.body())
    }

    @Test
    fun `a deployment that sets no address answers null, and references are served all the same`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        assertEquals(ToadieSettings(null), admin.get("/api/v1/toadie").body())
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/assets/${table.id}/toadie-references").status)
    }

    @Test
    fun `a bad address stops the app from starting`() = testApplication {
        configureApp("toadie.browserUrl" to "ftp://toadie.example.test")
        assertStartupFails("toadie.browserUrl") { startApplication() }
    }
}
