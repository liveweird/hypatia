package ch.nokillswit

import ch.nokillswit.catalog.ToadieConfigException
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.catalog.toadieBrowserUrl
import ch.nokillswit.toadie.ToadieConfigKey
import ch.nokillswit.toadie.readToadieConfig
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `toadie.*` settings: where links into Toadie start (only ever drawn, never fetched), and what reading Toadie needs. */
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

    // ---- reading Toadie ------------------------------------------------------------------------------------------------------

    private fun read(vararg overrides: Pair<String, String>, development: Boolean = false) =
        readToadieConfig(ApplicationConfig("application.yaml").mergeWith(MapApplicationConfig(*overrides)), development)

    private val complete = arrayOf(
        "toadie.enabled" to "true",
        "toadie.baseUrl" to "https://toadie.internal.test",
        "toadie.apiKey" to "key-123",
    )

    /** The message of the refusal of [complete] with [overrides] on top. */
    private fun unreadable(vararg overrides: Pair<String, String>, development: Boolean = false): String =
        assertFailsWith<ToadieConfigException> { read(*complete, *overrides, development = development) }.message.orEmpty()

    @Test
    fun `reading Toadie is off as shipped and then asks for nothing`() {
        val shipped = read()
        assertNull(shipped.connection)
        assertEquals(300, shipped.refreshSeconds)
        assertNull(read("toadie.apiKey" to "not judged while it is off, spaces and all").connection)
        assertNull(read("toadie.baseUrl" to "https://toadie.internal.test").connection)
    }

    @Test
    fun `a complete set is read, the address normalised and its path prefix kept`() {
        val config = read(
            "toadie.enabled" to " TRUE ",
            "toadie.baseUrl" to " https://example.test:8443/toadie/ ",
            "toadie.apiKey" to " key-123 ",
            "toadie.refreshSeconds" to "600",
        )
        val connection = assertNotNull(config.connection)
        assertEquals("https://example.test:8443/toadie", connection.baseUrl)
        assertEquals("key-123", connection.apiKey)
        assertEquals(600, config.refreshSeconds)
        val plain = read(*complete, BASE to "http://toadie:8080", development = true)
        assertEquals("http://toadie:8080", assertNotNull(plain.connection).baseUrl)
    }

    @Test
    fun `an enabled reading without an address or a key is refused naming the setting`() {
        assertTrue("TOADIE_BASE_URL" in unreadable(BASE to "  "))
        assertTrue("TOADIE_API_KEY" in unreadable("toadie.apiKey" to "  "))
        assertTrue("TOADIE_ENABLED" in unreadable("toadie.enabled" to "yes"))
    }

    @Test
    fun `a key that is not printable ASCII without spaces, or too long, is refused and never quoted`() {
        for (key in listOf("se cret", "s\u00e9cret", "secret\tsecret", "secret\r\nX-Other: 1", "s".repeat(513))) {
            val message = unreadable("toadie.apiKey" to key)
            assertTrue("TOADIE_API_KEY" in message, message)
            assertFalse("cret" in message || "ssss" in message, message)
        }
        assertNotNull(read(*complete, "toadie.apiKey" to "s".repeat(512)).connection)
    }

    @Test
    fun `the refresh interval is 0 or 60 to 3600, lower in development only, and judged whether reading is on or off`() {
        for (seconds in listOf("0", "60", "3600")) assertEquals(seconds.toInt(), read("toadie.refreshSeconds" to seconds).refreshSeconds)
        for (bad in listOf("1", "59", "3601", "-1", "", "5m", "key-pasted-here")) {
            val message = assertFailsWith<ToadieConfigException> { read("toadie.refreshSeconds" to bad) }.message.orEmpty()
            assertTrue("TOADIE_REFRESH_SECONDS" in message, message)
            assertFalse("pasted" in message, message)
        }
        for (seconds in listOf("0", "1", "59")) {
            assertEquals(seconds.toInt(), read("toadie.refreshSeconds" to seconds, development = true).refreshSeconds)
        }
        assertFailsWith<ToadieConfigException> { read("toadie.refreshSeconds" to "3601", development = true) }
    }

    @Test
    fun `an address is judged on every start, on or off, and the refusal never quotes it`() {
        for (value in listOf(
            "http://toadie.internal.test",
            "toadie.internal.test",
            "ftp://toadie.internal.test",
            "https://user:hunter2@toadie.internal.test",
            "https://toadie.internal.test?x=hunter2",
            "https://toadie.internal.test/#hunter2",
        )) {
            for (enabled in listOf("true", "false")) {
                val message = unreadable("toadie.enabled" to enabled, BASE to value)
                assertTrue("toadie.baseUrl" in message && "TOADIE_BASE_URL" in message, message)
                assertFalse("hunter2" in message || "internal" in message, message)
            }
        }
        // Development takes plain http and nothing else of the above.
        assertFailsWith<ToadieConfigException> { read(BASE to "https://user@toadie.internal.test", development = true) }
    }

    @Test
    fun `an address the client cannot call is refused at start, on or off, and the refusal never quotes it`() {
        for (value in listOf(
            "https://[::1%25lo0]/secret-prefix",
            "https://169.254.169.254/secret-prefix",
            "https://0.0.0.0/secret-prefix",
            "https://224.0.0.1/secret-prefix",
            "https://100.100.100.200/secret-prefix",
            "https://[fe80::1]/secret-prefix",
            "https://[fd00:ec2::254]/secret-prefix",
            "https://[::ffff:169.254.169.254]/secret-prefix",
        )) {
            for (enabled in listOf("true", "false")) {
                val message = unreadable("toadie.enabled" to enabled, BASE to value)
                assertTrue("toadie.baseUrl" in message && "TOADIE_BASE_URL" in message, message)
                val host = java.net.URI(value).host.trim('[', ']')
                assertFalse("secret-prefix" in message || host in message, message)
            }
        }
        assertTrue("can be called" in unreadable(BASE to "https://[::1%25lo0]"), "an IPv6 zone is what the client cannot parse")
        // Loopback and private addresses are where a sister app usually is, and a name is not looked up at start.
        for (value in listOf("https://127.0.0.1", "https://10.1.2.3:8443", "https://[::1]:8082", "https://no-such-host.invalid")) {
            assertEquals(value, assertNotNull(read(*complete, BASE to value).connection).baseUrl)
        }
    }

    @Test
    fun `reading over plain http is said once in the log, naming the setting and not the address`() = testApplication {
        configureApp(*complete, BASE to "http://toadie.internal.test/secret-prefix", "toadie.refreshSeconds" to "0")
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            startApplication()
        } finally {
            capture.detach()
        }
        val warning = capture.events.single { it.level == ch.qos.logback.classic.Level.WARN && "TOADIE_BASE_URL" in it.formattedMessage }
        assertTrue("permitted in development only" in warning.formattedMessage, warning.formattedMessage)
        assertFalse("internal" in warning.formattedMessage || "secret-prefix" in warning.formattedMessage, warning.formattedMessage)
    }

    @Test
    fun `the string form holds neither the key nor more of the address than its host`() {
        val config = read(*complete, BASE to "https://toadie.internal.test/secret-prefix", "toadie.apiKey" to "hunter2")
        for (text in listOf(config.toString(), config.connection.toString())) {
            assertFalse("hunter2" in text || "secret-prefix" in text, text)
        }
        assertTrue("toadie.internal.test" in config.toString())
    }

    @Test
    fun `the started app publishes what it read`() = testApplication {
        configureApp(*complete, "toadie.refreshSeconds" to "2")
        startApplication()
        val published = application.attributes[ToadieConfigKey]
        assertEquals("https://toadie.internal.test", assertNotNull(published.connection).baseUrl)
        assertEquals(2, published.refreshSeconds, "development mode takes a short interval")
    }

    @Test
    fun `an incomplete set stops the app from starting`() = testApplication {
        configureApp("toadie.enabled" to "true", BASE to "https://toadie.internal.test")
        assertStartupFails("TOADIE_API_KEY") { startApplication() }
    }

    @Test
    fun `production refuses a plain http address at start`() = testApplication {
        configureApp(
            BASE to "http://toadie.internal.test",
            "bootstrap.adminInitialPassword" to "rotated-${java.util.UUID.randomUUID()}",
            "jwt.secret" to strongJwtSecret(),
            "security.encryption.key" to strongEncryptionKey(),
            "mail.transport" to "disabled",
        )
        serverConfig { developmentMode = false }
        withSeedRestored {
            assertStartupFails("TOADIE_BASE_URL") { startApplication() }
        }
    }

    private companion object {
        const val BASE = "toadie.baseUrl"
    }
}
