package ch.nokillswit

import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.enumNamed
import ch.nokillswit.infra.db.known
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The one way a stored name of an enumeration is read, and told when it is none (`infra/db/DamagedRows.kt`). The database side, every
 * place that reads such a column, is `DamagedRowTest`.
 */
class DamagedRowsTest {
    private enum class Colour { RED, GREEN }

    @BeforeTest
    fun forgetEverything() = DamagedRows.forget()

    @AfterTest
    fun leaveNothingTold() = DamagedRows.forget()

    private fun told(block: () -> Unit): List<String> {
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            block()
        } finally {
            logs.detach()
        }
        return logs.events.map { it.formattedMessage }
    }

    @Test
    fun `a name is the constant that has it, and a name nobody has is none`() {
        assertEquals(Colour.GREEN, enumNamed<Colour>("GREEN"))
        assertNull(enumNamed<Colour>("green"), "the names are exact, as they are stored")
        assertNull(enumNamed<Colour>("BLUE"))
        assertNull(enumNamed<Colour>(null))
    }

    @Test
    fun `known says which names count, and a NULL only where the column may be unset`() {
        assertEquals("c IN ('RED', 'GREEN')", known<Colour>("c"))
        assertEquals("(c IS NULL OR c IN ('RED', 'GREEN'))", known<Colour>("c", nullable = true))
    }

    @Test
    fun `a damaged row is told once with its id and never with what was found, and again after an hour`() {
        val row = StoredRow("Asset", 41u)
        val lines = told {
            DamagedRows.report(row, "origin", leftOut = false, now = 1_000)
            DamagedRows.report(row, "origin", leftOut = false, now = 2_000)
            DamagedRows.report(row, "origin", leftOut = false, now = 3_599_999)
            DamagedRows.report(row, "origin", leftOut = false, now = 3_601_000)
        }
        assertEquals(2, lines.size, "once, and once more an hour after: $lines")
        assertEquals("Asset 41 is read without its origin: it was damaged outside the app", lines.first())
    }

    @Test
    fun `a row left out says so, and each of its columns is told on its own`() {
        val lines = told {
            DamagedRows.report(StoredRow("Database", 7u), "engine", leftOut = true)
            DamagedRows.report(StoredRow("Database", 7u), "tls", leftOut = true)
            DamagedRows.report(StoredRow("Database", 8u), "engine", leftOut = true)
        }
        assertEquals(
            listOf(
                "Database 7 is left out: its engine was damaged outside the app",
                "Database 7 is left out: its tls was damaged outside the app",
                "Database 8 is left out: its engine was damaged outside the app",
            ),
            lines,
        )
    }

    @Test
    fun `what is remembered is bounded, so a table of damaged rows cannot fill the heap`() {
        val first = StoredRow("Asset", 1u)
        val lines = told {
            DamagedRows.report(first, "origin", leftOut = false, now = 1)
            for (id in 2u..1_100u) DamagedRows.report(StoredRow("Asset", id), "origin", leftOut = false, now = 2)
            DamagedRows.report(first, "origin", leftOut = false, now = 3)
        }
        assertEquals(1_101, lines.size, "the oldest was forgotten and is told again")
    }

    @Test
    fun `a census is due once in its interval, for each of its names`() {
        assertTrue(DamagedRows.due("a", 10_000, now = 1_000))
        assertFalse(DamagedRows.due("a", 10_000, now = 10_999))
        assertTrue(DamagedRows.due("b", 10_000, now = 10_999), "another question is its own")
        assertTrue(DamagedRows.due("a", 10_000, now = 11_000))
    }
}
