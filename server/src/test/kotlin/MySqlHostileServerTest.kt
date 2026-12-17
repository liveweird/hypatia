package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.MySqlConnector
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [MySqlConnector] against a server that answers as no MySQL would: it gets no password, no file and not much of the heap. */
class MySqlHostileServerTest {
    private val connector = MySqlConnector(DatabaseEngine.MYSQL)

    /**
     * [maxSent] is what the server got rid of, and that includes what the network of the machine holds, several MiB on Linux: where it
     * sends without an end, the test says with [limit] which of the limits stopped it.
     */
    private fun refused(
        problem: ConnectionProblem,
        maxSent: Long,
        limit: String? = null,
        answer: FakeMySqlServer.(String) -> Boolean,
    ) =
        FakeMySqlServer(answer = answer).use { server ->
            val failure = assertFailsWith<ConnectorException> { connector.test(server.target()) }
            assertEquals(problem, failure.problem, "${failure.cause}")
            if (limit != null) assertEquals(limit, generateSequence<Throwable>(failure) { it.cause }.last().message)
            assertTrue(server.sentBytes < maxSent, "the server could send ${server.sentBytes} bytes")
            assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it }, "the password as it is")
        }

    @Test
    fun `a server that behaves is tested`() = FakeMySqlServer { "SCHEMATA" in it && run { result("name", "shop"); true } }.use { server ->
        val facts = connector.test(server.target())
        assertEquals("8.4.0" to listOf("shop"), facts.version to facts.schemas)
    }

    @Test
    fun `a statement gets one result and not one after the other`() =
        refused(ConnectionProblem.TOO_LARGE, 32 * MEBIBYTE, limit = "It sent a second result") { statement ->
            while ("SCHEMATA" in statement) {
                send(1)
                column("name")
                end(more = true)
            }
            false
        }

    @Test
    fun `rows nobody asked for in such a number are not collected`() {
        for (asked in listOf("version()", "read_only", "SET SESSION sql_mode", "x")) {
            refused(ConnectionProblem.TOO_LARGE, 32 * MEBIBYTE, limit = "It sent more than 100 rows") { statement ->
                if (if (asked == "x") statement == "x" else asked.lowercase() in statement.lowercase().replace("read only", "read_only")) {
                    send(1)
                    column("v")
                    while (true) send(0)
                }
                false
            }
        }
    }

    /** The limit is 4 MiB, and `MySqlConnectorTest` checks that it is kept to the byte: this tells it from the 64 MiB of an import. */
    @Test
    fun `endless rows end at the limit of a test`() = refused(ConnectionProblem.TOO_LARGE, 32 * MEBIBYTE) { statement ->
        if ("SCHEMATA" in statement) {
            send(1)
            column("name")
            while (true) row("a schema")
        }
        false
    }

    @Test
    fun `one row over the limit of a row is not read`() = refused(ConnectionProblem.TOO_LARGE, 2 * MEBIBYTE) { statement ->
        if ("SCHEMATA" in statement) {
            send(1)
            column("name")
            send(ByteArray(MEBIBYTE.toInt() + 1))
            end()
        }
        "SCHEMATA" in statement
    }

    @Test
    fun `an answer without rows to a question for rows is a failure and not an empty catalog`() =
        refused(ConnectionProblem.FAILED, MEBIBYTE) { statement ->
            if ("SCHEMATA" in statement) ok()
            "SCHEMATA" in statement
        }

    @Test
    fun `a server that sends the client on to another host is not followed`() = FakeMySqlServer { false }.use { elsewhere ->
        FakeMySqlServer { statement ->
            if (statement.isEmpty()) redirect("mariadb://127.0.0.1:${elsewhere.target().port}")
            statement.isEmpty()
        }.use { server ->
            assertEquals("8.4.0", connector.test(server.target()).version)
            assertTrue(server.received.any { "version()" in it }, "the first server is the one that is read")
            assertEquals(emptyList(), elsewhere.received.toList())
            assertEquals(0L, elsewhere.sentBytes, "somebody came")
        }
    }

    @Test
    fun `more columns than any statement asks for are refused before they are read`() =
        refused(ConnectionProblem.FAILED, MEBIBYTE) { statement ->
            if ("SCHEMATA" in statement) send(252, 0xFF, 0xFF)
            "SCHEMATA" in statement
        }

    @Test
    fun `a file of this machine stays here`() {
        val file = File.createTempFile("secret", ".txt").apply { writeText("local-file-content") }
        FakeMySqlServer { statement ->
            if ("SCHEMATA" !in statement) return@FakeMySqlServer false
            send(byteArrayOf(0xFB.toByte()) + file.path.toByteArray())
            receive()
            ok()
            true
        }.use { server ->
            runCatching { connector.test(server.target()) }
            assertFalse(server.received.any { "local-file-content" in it })
        }
        file.delete()
    }

    @Test
    fun `a server that asks for the password as it is does not get it`() = refused(ConnectionProblem.TLS_FAILED, MEBIBYTE) { statement ->
        if (statement.isEmpty()) {
            send(byteArrayOf(0xFE.toByte()) + "mysql_clear_password\u0000".toByteArray())
            receive()
            ok()
        }
        statement.isEmpty()
    }

    @Test
    fun `a server that behaves is tested inside TLS`() =
        FakeMySqlServer(secure = true) { "SCHEMATA" in it && run { result("name", "shop"); true } }.use { server ->
            val facts = connector.test(server.target())
            assertEquals("8.4.0" to listOf("shop"), facts.version to facts.schemas)
            assertTrue(server.encrypted, "the test would prove nothing about TLS")
        }

    /**
     * A server that nobody vouches for, reached inside TLS, which asks for the password itself the way [plugin] does: MySQL 8 with
     * `caching_sha2_password`, or `mysql_clear_password`. It greets with [greets] and switches to [plugin] when the client has answered.
     * [block] gets it and the target to sign in to it.
     */
    private fun <T> impostor(
        plugin: String,
        permitted: Boolean,
        tls: TlsMode = TlsMode.REQUIRED,
        greets: String = "mysql_native_password",
        block: (FakeMySqlServer, ConnectionTarget) -> T,
    ): T = FakeMySqlServer(secure = true, plugin = greets) { statement ->
        if (statement.isEmpty()) {
            val data = when (plugin) {
                CACHING_SHA2 -> SCRAMBLE
                // The first question of the dialog: the kind that wants a password, and its words.
                DIALOG -> "\u0004Password: "
                else -> ""
            }
            send(byteArrayOf(0xFE.toByte()) + "$plugin\u0000$data".toByteArray())
            if (plugin == CACHING_SHA2) {
                receive()
                // "Perform full authentication": the password is wanted as it is.
                send(0x01, 0x04)
            }
            receive()
            ok()
        }
        statement.isEmpty()
    }.use { block(it, it.target(tls, permitted)) }

    @Test
    fun `an impostor inside TLS that asks for the password as it is does not get it`() {
        val wrong = WAYS_TO_ASK.mapNotNull { (plugin, greets) ->
            impostor(plugin, permitted = false, greets = greets) { server, target ->
                val problem = (runCatching { connector.test(target) }.exceptionOrNull() as? ConnectorException)?.problem
                buildList {
                    if (server.received.any { FakeMySqlServer.PASSWORD in it }) add("handed the password to an unverified server")
                    if (problem != ConnectionProblem.PASSWORD_WITHHELD) add("said $problem")
                }.joinToString().takeIf { it.isNotEmpty() }?.let { "$plugin after a greeting with $greets: $it" }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** The canary: the same server, with the administrator's word, does get the password, so that the test above can see a leak. */
    @Test
    fun `the same impostor gets the password when an administrator allowed it`() {
        val wrong = WAYS_TO_ASK.mapNotNull { (plugin, greets) ->
            impostor(plugin, permitted = true, greets = greets) { server, target ->
                val signedIn = runCatching { connector.test(target).version }.getOrNull() == "8.4.0"
                buildList {
                    if (!signedIn) add("did not sign in")
                    if (!server.encrypted) add("was not reached inside TLS")
                    if (server.received.none { FakeMySqlServer.PASSWORD in it }) add("never got the password")
                }.joinToString().takeIf { it.isNotEmpty() }?.let { "$plugin after a greeting with $greets: $it" }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** The driver's refusal, word for word, as the first thing a server says: it is the server's error, and not the driver's refusal. */
    @Test
    fun `the words of the refusal sent in place of the greeting do not make a withholding of it`() {
        val words = "Client restrict authentication plugin to a limited set of authentication plugin and doesn't permit requested " +
            "plugin ('$CACHING_SHA2'). Current list is `restrictedAuth=mysql_native_password,client_ed25519,parsec`"
        val packet = byteArrayOf(0xFF.toByte(), 0xE3.toByte(), 0x04, '#'.code.toByte()) + "08004".toByteArray() + words.toByteArray()
        for (permitted in listOf(false, true)) {
            FakeMySqlServer(secure = true, instead = packet) { false }.use { server ->
                val failure = assertFailsWith<ConnectorException> { connector.test(server.target(TlsMode.REQUIRED, permitted)) }
                assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, failure.problem, "permitted $permitted")
                assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it })
            }
        }
    }

    /**
     * The driver's own check of a name is the JDK's, inside our trust manager, so a word of that kind in a server's error is nothing but
     * the server's error: a server that writes it must not be able to give itself the label of a certificate for another host.
     */
    @Test
    fun `a server's error that says that the host name was not verified is the server's error and nothing else`() {
        val sentences = listOf("hostname verification failed", "Hostname verification failed: no names", "the hostname verification failed")
        for (words in sentences) {
            val packet = byteArrayOf(0xFF.toByte(), 0x15, 0x04, '#'.code.toByte()) + "28000".toByteArray() + words.toByteArray()
            for (tls in listOf(TlsMode.DISABLED, TlsMode.REQUIRED)) {
                FakeMySqlServer(secure = tls != TlsMode.DISABLED, instead = packet) { false }.use { server ->
                    val failure = assertFailsWith<ConnectorException> { connector.test(server.target(tls)) }
                    assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, failure.problem, "$tls: $words")
                    assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it })
                }
            }
        }
    }

    /** What a MySQL 8 server says after the proof when it wants the whole password; here, with no switch of plugin before it. */
    @Test
    fun `the request for the whole password straight after a greeting with caching_sha2 is not answered with the password`() {
        for (permitted in listOf(false, true)) {
            FakeMySqlServer(secure = true, plugin = CACHING_SHA2) { statement ->
                if (statement.isEmpty()) {
                    send(0x01, 0x04)
                    receive()
                    ok()
                }
                statement.isEmpty()
            }.use { server ->
                assertFailsWith<ConnectorException> { connector.test(server.target(TlsMode.REQUIRED, permitted)) }
                assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it }, "permitted $permitted")
            }
        }
    }

    @Test
    fun `a certificate nobody vouches for is not trusted by a connection that verifies, and no password goes`() {
        impostor(CACHING_SHA2, permitted = false, tls = TlsMode.VERIFIED) { server, target ->
            val failure = assertFailsWith<ConnectorException> { connector.test(target) }
            assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, failure.problem)
            assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it })
        }
    }

    /** What the driver says when it turns a plugin away, written by a server in its own error (which the driver prefixes) or not at all. */
    @Test
    fun `a server's own words never make a refusal into the withholding of the password`() {
        val list = "mysql_native_password,client_ed25519,parsec"
        val spoof = "Client restrict authentication plugin to a limited set of authentication plugin and doesn't permit requested " +
            "plugin ('$CACHING_SHA2'). Current list is `restrictedAuth=$list`"
        val answers = mapOf<String, FakeMySqlServer.() -> Unit>(
            "the same words in an error of the server" to { error(1251, "08004", spoof) },
            "a plugin named so that its name carries them" to {
                send(byteArrayOf(0xFE.toByte()) + "$CACHING_SHA2'). Current list is `restrictedAuth=$list\u0000".toByteArray())
            },
            "a plugin the driver has not got" to { send(byteArrayOf(0xFE.toByte()) + "sha256_password\u0000".toByteArray()) },
        )
        for ((way, answer) in answers) FakeMySqlServer(secure = true) { statement ->
            if (statement.isEmpty()) answer()
            statement.isEmpty()
        }.use { server ->
            val failure = assertFailsWith<ConnectorException> { connector.test(server.target()) }
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, failure.problem, way)
            assertEquals(
                "The server asks for a way of signing in that Hypatia does not support, or the user name is wrong",
                failure.detail,
                way,
            )
            assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it }, way)
        }
    }

    /** Under REQUIRED a server that says it has no TLS is not one to hand a password to, with the word or without. */
    @Test
    fun `a server that hides its TLS is not given the password as it is, even when that is allowed`() {
        for (permitted in listOf(false, true)) {
            FakeMySqlServer { statement ->
                if (statement.isEmpty()) {
                    send(byteArrayOf(0xFE.toByte()) + "$CACHING_SHA2\u0000$SCRAMBLE".toByteArray())
                    receive()
                    send(0x01, 0x04)
                    receive()
                    ok()
                }
                statement.isEmpty()
            }.use { server ->
                val failure = assertFailsWith<ConnectorException> { connector.test(server.target(TlsMode.REQUIRED, permitted)) }
                assertEquals(ConnectionProblem.TLS_FAILED, failure.problem, "permitted $permitted")
                assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it }, "permitted $permitted")
            }
        }
    }

    private companion object {
        const val MEBIBYTE = 1024L * 1024
        const val CACHING_SHA2 = "caching_sha2_password"
        const val CLEAR = "mysql_clear_password"
        const val DIALOG = "dialog"
        const val SCRAMBLE = "12345678901234567890\u0000"

        /** What the server asks for, and what it greeted with before: MySQL 8 greets with the first of the two. */
        val WAYS_TO_ASK = listOf(
            CACHING_SHA2 to "mysql_native_password",
            CACHING_SHA2 to CACHING_SHA2,
            CLEAR to "mysql_native_password",
            CLEAR to CLEAR,
            DIALOG to "mysql_native_password",
            DIALOG to DIALOG,
        )
    }
}
