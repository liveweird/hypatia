package ch.nokillswit

import ch.nokillswit.catalog.AssetFilter
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.conditions
import ch.nokillswit.infra.db.SearchIndexes
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.hasTrigram
import ch.nokillswit.infra.db.lowercaseByCodePoint
import ch.nokillswit.infra.db.orVanished
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun `a needle narrows a trigram index only with three letters or digits in a row`() {
        listOf("abc", "customer id", "100", "\u017c\u00f3\u0142w", "a_bcd").forEach { assertTrue(hasTrigram(it), it) }
        listOf("", "id", "a b", "x%y", "\u017c\u00f3", "_ _ _").forEach { assertFalse(hasTrigram(it), it) }
    }

    @Test
    fun `only the three indexed texts of an asset are folded through the indexed function`() {
        val scan = "LOWER(public.unaccent(a.name)) LIKE public.fold_contains_pattern(?) ESCAPE '\\'"
        assertEquals(scan, SqlText().containsNormalized("a.name", "customer").toString())
        val indexed = "public.fold_text(a.name) LIKE public.fold_contains_pattern(?) ESCAPE '\\'"
        assertEquals(indexed, SqlText().containsAssetText("a.name", "customer").toString())
        assertEquals(scan, SqlText().containsAssetText("a.name", "id").toString(), "a needle without a trigram is left to the scan")
        SearchIndexes.trigram = false
        try {
            assertEquals(scan, SqlText().containsAssetText("a.name", "customer").toString(), "no trigram index: no fold_text")
        } finally {
            SearchIndexes.trigram = true
        }
        val filter = AssetFilter(kind = AssetKind.COLUMN, search = "customer", dataType = "varchar")
        val (search, dataType) = filter.conditions("a", Reach.EVERYTHING).map { it.toString() }.filter { "LIKE" in it }
        assertEquals(3, Regex("public\\.fold_text\\(").findAll(search).count())
        assertFalse("fold_text" in dataType, dataType)
    }

    @Test
    fun `a needle is lowercased one code point at a time, so a capital sigma is never a final sigma`() {
        assertEquals("\u03bf\u03b4\u03bf\u03c3", "\u039f\u0394\u039f\u03a3".lowercaseByCodePoint())
        assertEquals("\u0437\u0430\u043a\u0430\u0437", "\u0417\u0410\u041a\u0410\u0417".lowercaseByCodePoint())
        assertEquals("a\ud83d\ude00b", "A\ud83d\ude00B".lowercaseByCodePoint())
    }
}
