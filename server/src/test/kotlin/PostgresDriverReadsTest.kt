package ch.nokillswit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the connector of PostgreSQL may ask the driver to turn a cell into. The driver's own conversions are ways a server makes
 * expensive: `getLong` of `1e400000000` expands a `BigDecimal`, `getArray` builds an object for every element of what the text says
 * and nests as deep as it does, `getObject` asks the server for the name of a type it does not know and keeps the answer. The files
 * of PostgreSQL read every cell as text (`getString`) and convert it themselves (`PostgresRows.kt`). Detekt runs without type
 * resolution here, so its `ForbiddenMethodCall` has nothing to match: this is the same rule, over the source.
 */
class PostgresDriverReadsTest {
    private val forbidden =
        Regex("""\.(getArray|getObject|getLong|getInt|getShort|getBoolean|getBigDecimal|getDouble|getFloat|getBytes)\(""")

    private fun postgresFiles() = File("src/main/kotlin/connectors").listFiles { file -> file.name.startsWith("Postgres") }.orEmpty()

    @Test
    fun `no cell of PostgreSQL is turned into anything by the driver`() {
        val files = postgresFiles()
        assertTrue(files.any { it.name == "PostgresConnector.kt" } && files.any { it.name == "PostgresRows.kt" }, "the files are found")
        val found = files.flatMap { file ->
            file.readLines().withIndex().filter { (_, line) -> forbidden.containsMatchIn(line) }.map { "${file.name}:${it.index + 1}" }
        }
        assertEquals(emptyList(), found)
    }

    @Test
    fun `the check sees what it is for`() {
        for (call in listOf("row.getLong(\"a\")", "rows.getInt(1)", "it.getBoolean(\"a\")", "row.getArray(\"a\")", "x.getObject(1)")) {
            assertTrue(forbidden.containsMatchIn(call), call)
        }
        for (call in listOf("row.getString(\"a\")", "row.readLong(\"a\")", "row.readInt(\"a\")", "row.readBoolean(\"a\")")) {
            assertEquals(false, forbidden.containsMatchIn(call), call)
        }
    }
}
