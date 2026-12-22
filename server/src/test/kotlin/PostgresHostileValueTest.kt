package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.MAX_VALUE_BYTES
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.SchemaLimits
import org.postgresql.core.Oid
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [PostgresConnector] reading values that are lawful for the types a server describes and that the driver would turn into much more
 * than they are: a number in the form `1e400000000` (the driver makes a `BigDecimal` of it and expands it: minutes of one thread, or the
 * heap), a list of text that is long (a 4 MiB `{a,a,...}` is 2.1 million strings and 155 MiB) or deep (400,000 braces took four
 * minutes). The connector reads every column as text and every number and list by hand, one pass, and refuses what PostgreSQL does not
 * write; so each of these ends at once, in words of Hypatia's.
 */
class PostgresHostileValueTest {
    private companion object {
        const val NOT_POSTGRESQL = "The server sent a message that a PostgreSQL server does not send"
        const val UNKNOWN_TYPE = "The server sends a column of a type that PostgreSQL does not for the reads of Hypatia"
        const val QUICKLY_MILLIS = 20_000L
    }

    private val connector = PostgresConnector()

    /**
     * What an import reads of a database with one table, as PostgreSQL describes it, with the table's [oid], its [estimate] and the
     * [keyColumns] of its primary key as the server says them, described as [keyColumnsType].
     */
    private fun answers(
        oid: String = "2",
        estimate: String? = null,
        keyColumns: String? = "{a}",
        keyColumnsType: Int = Oid.TEXT_ARRAY,
    ): List<FakePostgresServer.Answer> {
        fun answer(matches: String, description: ByteArray, vararg rows: ByteArray) =
            FakePostgresServer.Answer(matches, description, rows.asSequence())
        return listOf(
            answer(
                "n.nspname !~",
                described(Field("oid", Oid.OID), Field("name", Oid.NAME), Field("comment", Oid.TEXT)),
                row("1", "a", null),
            ),
            answer(
                "c.relkind::text AS relkind",
                described(
                    Field("oid", Oid.OID), Field("schema_oid", Oid.OID), Field("name", Oid.NAME), Field("relkind", Oid.TEXT),
                    Field("comment", Oid.TEXT), Field("row_estimate", Oid.INT8),
                ),
                row(oid, "1", "t", "r", null, estimate),
            ),
            answer("a.atttypid AS type_oid", described(Field("table_oid", Oid.OID))),
            answer("pg_enum e", described(Field("type_oid", Oid.OID), Field("value", Oid.TEXT))),
            answer(
                "con.conparentid",
                described(
                    Field("table_oid", Oid.OID), Field("name", Oid.NAME), Field("type", Oid.TEXT), Field("target_oid", Oid.OID),
                    Field("definition", Oid.TEXT), Field("columns", keyColumnsType), Field("target_columns", Oid.TEXT_ARRAY),
                ),
                row(oid, "pk", "p", "0", null, keyColumns, "{}"),
            ),
            answer("pg_index i", described(Field("table_oid", Oid.OID))),
            answer("SELECT DISTINCT r.ev_class", described(Field("view_oid", Oid.OID), Field("source_oid", Oid.OID))),
            answer("r.rulename", described(Field("view_oid", Oid.OID), Field("rule", Oid.TEXT))),
        )
    }

    private fun refusedAs(problem: ConnectionProblem, detail: String, answers: List<FakePostgresServer.Answer>): FakePostgresServer {
        val server = FakePostgresServer(at = Moment.NEVER).also { it.answers = answers }
        server.use {
            val failure = assertFailsWith<ConnectorException> { connector.read(it.target(TlsMode.DISABLED)) }
            assertEquals(problem, failure.problem, "${failure.cause}")
            assertTrue(failure.detail?.startsWith(detail) == true, "${failure.detail}")
            val said = generateSequence<Throwable>(failure) { it.cause }.flatMap { listOfNotNull(it.message, it.toString()) }.joinToString()
            assertTrue(FakePostgresServer.PASSWORD !in said)
        }
        return server
    }

    @Test
    fun `numbers as PostgreSQL writes them are read, the most an oid is and a sign included`() {
        for ((oid, estimate) in listOf("4294967295" to "9223372036854775807", "+7" to "0", "0" to null, "-5" to "-1")) {
            FakePostgresServer(at = Moment.NEVER).use { server ->
                server.answers = answers(oid = oid, estimate = estimate)

                assertEquals(1, connector.read(server.target(TlsMode.DISABLED)).size, "$oid, $estimate")
            }
        }
    }

    @Test
    fun `a number that is no number is refused at once, in the form of an exponent too`() {
        val notNumbers = listOf(
            "1e400000000", "1E5", "1e0", "12345678901234567890", "9999999999999999999", "0x10", " 5", "5 ", "5.0", "+", "-", "--5", "", "٣",
            "5\u0000", "1_000", "NaN", "Infinity",
        )
        for (value in notNumbers) {
            val took = measureTimeMillis {
                refusedAs(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, answers(oid = value))
            }
            assertTrue(took < QUICKLY_MILLIS, "'$value' took $took ms")
        }
        // The same in a column that may be null, and in the one that a table's size is read from.
        refusedAs(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, answers(estimate = "1e400000000"))
        refusedAs(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, answers(estimate = "9223372036854775808"))
    }

    @Test
    fun `the columns of a key are read as PostgreSQL writes them, quoted or not`() {
        val honest = """{a,"b c","d\"e","f\\g",h}"""
        val keys = FakePostgresServer(at = Moment.NEVER).use { server ->
            server.answers = answers(keyColumns = honest)
            connector.read(server.target(TlsMode.DISABLED)).flatMap { it.tables }.flatMap { it.keys }
        }

        assertEquals(listOf(listOf("a", "b c", "d\"e", "f\\g", "h")), keys.map { it.columns })
    }

    @Test
    fun `a list of text that is not one PostgreSQL writes for names is refused, deep or not`() {
        val notLists = listOf(
            "{{a}}", "{a,{b}}", "{NULL}", "{a,NULL}", "{a,}", "{,a}", "{a,,b}", "[1:2]={a,b}", "{a}x", "x{a}", "a", "{", "}", "",
            "{\"a}", "{\"a\\", "{a\"b}", "{a\\b}", "{a}}", "{" + "a".repeat(SchemaLimits.MAX_NAME + 1) + "}",
            "{" + "\"" + "a".repeat(SchemaLimits.MAX_NAME + 1) + "\"" + "}",
        )
        for (list in notLists) {
            refusedAs(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, answers(keyColumns = list))
        }
    }

    /** The list of braces took four minutes of the driver, and one of 400,000 elements 239 seconds. */
    @Test
    fun `a list of 400,000 braces is refused at once`() {
        val took = measureTimeMillis {
            refusedAs(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, answers(keyColumns = "{".repeat(400_000)))
        }

        assertTrue(took < QUICKLY_MILLIS, "took $took ms")
    }

    /** A value of the most a value may be, which is lawful: a list of 2.1 million elements, 155 MiB of strings in the driver. */
    @Test
    fun `a list of the most a value may be is counted as it is split, and the import ends as too large at half a million`() {
        val bytes = MAX_VALUE_BYTES.toInt()
        val list = buildString(bytes) {
            append('{')
            while (length < bytes - 4) append("a,")
            append("a}")
        }
        val took = measureTimeMillis {
            refusedAs(ConnectionProblem.TOO_LARGE, "More than ${SchemaLimits.MAX_KEY_COLUMNS} key columns", answers(keyColumns = list))
        }

        assertTrue(took < QUICKLY_MILLIS, "took $took ms")
    }

    @Test
    fun `a column that is described as another type than an array of text is refused before the driver is asked what it is`() {
        for (type in listOf(Oid.TEXT, Oid.INT4, Oid.NAME, Oid.OID, Oid.BOOL, Oid.INT8)) {
            val server = refusedAs(ConnectionProblem.UNEXPECTED_SERVER, UNKNOWN_TYPE, answers(keyColumnsType = type))

            // The driver asks the server what a type is when it is made to read a value as an array of it, and keeps the answer.
            assertEquals(emptyList(), server.statements.filter { "pg_type_is_visible" in it }, "$type: ${server.statements}")
        }
    }
}
