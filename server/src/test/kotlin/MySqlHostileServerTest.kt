package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.connectors.ConnectionProblem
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

    private fun refused(problem: ConnectionProblem, maxSent: Long, answer: FakeMySqlServer.(String) -> Boolean) =
        FakeMySqlServer(answer).use { server ->
            val failure = assertFailsWith<ConnectorException> { connector.test(server.target()) }
            assertEquals(problem, failure.problem, "${failure.cause}")
            assertTrue(server.sentBytes < maxSent, "the server could send ${server.sentBytes} bytes")
            assertFalse(server.received.any { FakeMySqlServer.PASSWORD in it }, "the password as it is")
        }

    @Test
    fun `a server that behaves is tested`() = FakeMySqlServer { "SCHEMATA" in it && run { result("name", "shop"); true } }.use { server ->
        val facts = connector.test(server.target())
        assertEquals("8.4.0" to listOf("shop"), facts.version to facts.schemas)
    }

    @Test
    fun `a statement gets one result and not one after the other`() = refused(ConnectionProblem.TOO_LARGE, MEBIBYTE) { statement ->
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
            refused(ConnectionProblem.TOO_LARGE, MEBIBYTE) { statement ->
                if (if (asked == "x") statement == "x" else asked.lowercase() in statement.lowercase().replace("read only", "read_only")) {
                    send(1)
                    column("v")
                    while (true) send(0)
                }
                false
            }
        }
    }

    /**
     * The limit is 4 MiB, and `MySqlConnectorTest` checks that it is kept to the byte. What the server got rid of is more, because the
     * network of the machine holds some as well: several MiB on Linux. So all this tells is a test's limit from the 64 MiB of an import.
     */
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

    private companion object {
        const val MEBIBYTE = 1024L * 1024
    }
}
