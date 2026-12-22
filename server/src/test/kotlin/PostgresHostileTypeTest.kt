package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.UnexpectedDescriptionException
import ch.nokillswit.connectors.UnexpectedDescriptionException.Reason
import org.postgresql.core.Oid
import org.postgresql.jdbc.PgConnection
import org.postgresql.jdbc.TypeInfoCache
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [PostgresConnector] against a server that describes its columns as PostgreSQL does not (a type of its own, an array of a type of
 * its own, a column in binary form). The driver asks a server for the name of a type it has none for, and keeps the answer in the
 * `TypeInfoCache` of the connection for as long as the connection lives: the server chooses what is kept. So the description is refused by
 * `ServerMessageGuard` before the driver has made a field of it, and the connection ends as a server that is not PostgreSQL, in words of
 * Hypatia's and never the server's.
 */
class PostgresHostileTypeTest {
    private companion object {
        const val CANARY = "canary-name-of-a-type"
        const val OTHER_TYPE = 600_000

        /** `_uuid`: an array the driver has no name for, and so has to ask the server what its element is. */
        const val UUID_ARRAY = 2_951
        const val SELECT = "n.nspname !~"
        const val UNKNOWN = "The server sends a column of a type that PostgreSQL does not for the reads of Hypatia"
        const val BINARY = "The server sends a column in binary form, which PostgreSQL does not for the reads of Hypatia"
    }

    private val connector = PostgresConnector()

    /** The answer of a server that describes `oid, name, comment` as [fields], with one row. */
    private fun schemas(vararg fields: Field) =
        FakePostgresServer.Answer(SELECT, described(*fields), sequenceOf(row("1", "a", null)))

    /** What a server answers when the driver asks for the name of a type it has none for: the name the server chooses. */
    private val typeNameLookup = FakePostgresServer.Answer(
        "pg_type_is_visible(t.oid)",
        described(Field("is_visible", Oid.BOOL), Field("nspname", Oid.NAME), Field("typname", Oid.NAME)),
        sequenceOf(row("t", "public", CANARY)),
    )

    private fun asksForTypes(server: FakePostgresServer) = server.statements.filter { "pg_type_is_visible" in it }

    private fun serving(answers: List<FakePostgresServer.Answer>) =
        FakePostgresServer(at = Moment.NEVER).also { it.answers = answers }

    /** Every name the driver's cache of types holds, wherever it holds it: what a server could have chosen is among them. */
    private fun namesKept(cache: TypeInfoCache): Set<String> {
        fun field(name: String) = TypeInfoCache::class.java.getDeclaredField(name).apply { isAccessible = true }.get(cache) as Map<*, *>
        return buildSet {
            field("oidToPgName").forEach { add(it.value.toString()) }
            for (name in listOf("pgNameToOid", "pgNameToSQLType", "pgNameToJavaClass", "pgNameToPgObject")) {
                field(name).keys.forEach { add(it.toString()) }
            }
        }
    }

    /** Taken while the connection lives: the cache stays what it is, and can be read after the connection has been cut. */
    private fun cacheOf(connection: Connection): TypeInfoCache =
        connection.unwrap(PgConnection::class.java).typeInfo as TypeInfoCache

    private fun open(server: FakePostgresServer, guarded: Boolean): Connection {
        val properties = connector.properties(server.target(TlsMode.DISABLED))
        // The control: the same connection but for the guard, which sits on the socket the driver reads from.
        if (!guarded) properties.remove("socketFactory")
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:${server.target(TlsMode.DISABLED).port}/x", properties)
    }

    /** The select as the driver reads it, and the type of its first column asked for, which is when it needs the name of the type. */
    private fun readFirstColumn(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 /* $SELECT */").use { rows ->
                rows.next()
                rows.getObject(1)
            }
        }
    }

    private fun refusedBy(failure: SQLException): UnexpectedDescriptionException? =
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<UnexpectedDescriptionException>().firstOrNull()

    /** Without the guard, which is what makes the other tests worth something: the server does choose what the cache keeps. */
    @Test
    fun `without the guard a server that declares a type of its own makes the driver keep the name that it gives it`() =
        serving(listOf(schemas(Field("oid", OTHER_TYPE)), typeNameLookup)).use { server ->
            open(server, guarded = false).use { connection ->
                val cache = cacheOf(connection)
                val before = namesKept(cache)

                // The driver asks for the name and keeps it, and then goes on asking about the type: that it fails later is of no matter.
                runCatching { readFirstColumn(connection) }

                assertContains(namesKept(cache) - before, CANARY)
                assertTrue(asksForTypes(server).isNotEmpty(), "the driver did not ask the server for the type: ${server.statements}")
            }
        }

    @Test
    fun `a description of a type of the server's own is refused before the driver asks for the name of it, and keeps nothing`() =
        serving(listOf(schemas(Field("oid", OTHER_TYPE)), typeNameLookup)).use { server ->
            open(server, guarded = true).use { connection ->
                val cache = cacheOf(connection)
                val before = namesKept(cache)

                val failure = assertFailsWith<SQLException> { readFirstColumn(connection) }

                assertEquals(Reason.UNKNOWN_TYPE, assertNotNull(refusedBy(failure), "$failure").reason)
                assertEquals(before, namesKept(cache), "the driver kept a name of the server's")
                assertEquals(emptyList(), asksForTypes(server), "the driver asked the server for a type: ${server.statements}")
            }
        }

    @Test
    fun `so is an array of a type that the driver does not have, which it asks the element of`() =
        serving(listOf(schemas(Field("oid", UUID_ARRAY)), typeNameLookup)).use { server ->
            open(server, guarded = true).use { connection ->
                val cache = cacheOf(connection)
                val before = namesKept(cache)

                val failure = assertFailsWith<SQLException> { readFirstColumn(connection) }

                assertEquals(Reason.UNKNOWN_TYPE, assertNotNull(refusedBy(failure), "$failure").reason)
                assertEquals(before, namesKept(cache))
                assertEquals(emptyList(), asksForTypes(server))
            }
        }

    @Test
    fun `a column in binary form is refused, of any type`() {
        for (type in listOf(Oid.TEXT, Oid.INT4, Oid.TEXT_ARRAY)) {
            serving(listOf(schemas(Field("oid", type, format = 1)), typeNameLookup)).use { server ->
                open(server, guarded = true).use { connection ->
                    val cache = cacheOf(connection)
                val before = namesKept(cache)

                    val failure = assertFailsWith<SQLException>("$type") { readFirstColumn(connection) }

                    assertEquals(Reason.BINARY_FORMAT, assertNotNull(refusedBy(failure), "$failure").reason)
                    assertEquals(before, namesKept(cache))
                    assertEquals(emptyList(), asksForTypes(server))
                }
            }
        }
    }

    @Test
    fun `a description of the types of the selects goes through the driver, which then needs no question and keeps nothing`() =
        serving(
            listOf(
                schemas(Field("oid", Oid.OID), Field("name", Oid.NAME), Field("comment", Oid.TEXT)),
                typeNameLookup,
            ),
        ).use { server ->
            open(server, guarded = true).use { connection ->
                val cache = cacheOf(connection)
                val before = namesKept(cache)

                readFirstColumn(connection)

                assertEquals(before, namesKept(cache))
                assertEquals(emptyList(), asksForTypes(server))
            }
        }

    private fun refused(server: FakePostgresServer, tls: TlsMode = TlsMode.DISABLED, read: Boolean = false, detail: String) {
        val target = server.target(tls)
        val failure = assertFailsWith<ConnectorException> { if (read) connector.read(target) else connector.test(target) }

        // The same outcome as a server that sent a message no PostgreSQL sends: a failure of the connection, with the reason in our words.
        assertEquals(ConnectionProblem.UNEXPECTED_SERVER, failure.problem, "${failure.cause}")
        assertEquals(detail, failure.detail)
        assertTrue(failure.cause is UnexpectedDescriptionException, "${failure.cause}")
        val said = generateSequence<Throwable>(failure) { it.cause }.flatMap { listOfNotNull(it.message, it.toString()) }.joinToString()
        assertFalse(CANARY in said, "the server's words are in the failure")
        assertFalse(FakePostgresServer.PASSWORD in said, "the password is in the failure")
        assertEquals(emptyList(), asksForTypes(server), "the driver asked the server for a type: ${server.statements}")
    }

    @Test
    fun `a connection test and an import end as a server that is not PostgreSQL, and say why`() {
        serving(listOf(schemas(Field(CANARY, OTHER_TYPE)), typeNameLookup)).use { refused(it, detail = UNKNOWN) }
        serving(listOf(schemas(Field(CANARY, OTHER_TYPE)), typeNameLookup)).use { refused(it, read = true, detail = UNKNOWN) }
        serving(listOf(schemas(Field(CANARY, Oid.TEXT, format = 1)), typeNameLookup)).use { refused(it, detail = BINARY) }
        serving(listOf(schemas(Field(CANARY, Oid.TEXT, format = 1)), typeNameLookup)).use { refused(it, read = true, detail = BINARY) }
    }

    @Test
    fun `the reasons are told apart and each is in plain words`() {
        assertEquals(setOf(UNKNOWN, BINARY), Reason.entries.map { it.detail }.toSet())
    }

    /** The guard sits on the bytes that are decrypted, in every mode of TLS: here the one that encrypts and checks nothing. */
    @Test
    fun `the same inside TLS that nobody checked, which is REQUIRED`() {
        val context = TestCertificates.serving(TestCertificates.server("127.0.0.1"))
        FakePostgresServer(context, at = Moment.NEVER).use { server ->
            server.answers = listOf(schemas(Field(CANARY, OTHER_TYPE)), typeNameLookup)
            refused(server, TlsMode.REQUIRED, detail = UNKNOWN)
        }
    }
}
