package ch.nokillswit

import ch.nokillswit.catalog.ToadieAddressException
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.catalog.toadieAddress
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

/** The shape of an address that links into Toadie start at (only drawn, never fetched), as the form gives it. */
class ToadieSettingsTest {
    private fun browserUrl(given: String?): String? = toadieAddress(given, "browserUrl")

    private fun refused(value: String): String = assertFailsWith<ToadieAddressException> { browserUrl(value) }.message.orEmpty()

    @Test
    fun `no address is none, however it is spelled`() {
        assertNull(browserUrl(null))
        assertNull(browserUrl(""))
        assertNull(browserUrl("   "))
    }

    @Test
    fun `an absolute http or https address is kept, with its path prefix, and loses its trailing slash`() {
        assertEquals("https://toadie.example.com", browserUrl("https://toadie.example.com"))
        assertEquals("https://toadie.example.com", browserUrl("  https://toadie.example.com/  "))
        assertEquals("http://localhost:8082", browserUrl("http://localhost:8082/"))
        assertEquals("https://example.com/toadie", browserUrl("https://example.com/toadie/"))
        assertEquals("https://example.com/a/b", browserUrl("https://example.com/a/b///"))
        assertEquals("https://example.com:8443/t", browserUrl("https://example.com:8443/t"))
        assertEquals("https://toadie.example.com", browserUrl("HTTPS://toadie.example.com"), "the scheme is folded, nothing else is")
        assertEquals("http://[::1]:8082", browserUrl("http://[::1]:8082"))
    }

    @Test
    fun `anything else is refused, naming the member and never the value`() {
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
            assertTrue(message.startsWith("browserUrl "), message)
            assertFalse(secret in message || "toadie.example.com" in message, "a refusal says what is wrong, never the address: $message")
        }
    }

    @Test
    fun `without an address the answer is null, and references are served all the same`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        assertEquals(ToadieSettings(null), admin.get("/api/v1/toadie").body())
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/assets/${table.id}/toadie-references").status)
    }
}
