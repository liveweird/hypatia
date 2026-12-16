package ch.nokillswit

import ch.nokillswit.infra.db.orVanished
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Pure unit tests of infra/db/Sql.kt; what [containsNormalized] renders is covered by the list filters against the real database. */
class SqlHelpersTest {
    @Test
    fun `orVanished returns the value when present and errors when it is gone`() {
        assertEquals("here", ("here" as String?).orVanished("Row", 1u))
        val failure = assertFailsWith<IllegalStateException> {
            (null as String?).orVanished("Row", 7u, "after opening")
        }
        assertEquals("Row 7 vanished after opening", failure.message)
    }
}
