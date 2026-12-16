package ch.nokillswit

import ch.nokillswit.query.MAX_SUGGESTION_INPUT_CHARS
import ch.nokillswit.query.levenshtein
import ch.nokillswit.query.suggest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The "did you mean" lookup behind every unknown name in a query: pure, no database. */
class SuggestionsTest {

    @Test
    fun `levenshtein distance over known pairs`() {
        assertEquals(0, levenshtein("table", "table"))
        assertEquals(0, levenshtein("", ""))
        assertEquals(3, levenshtein("", "abc"))
        assertEquals(3, levenshtein("abc", ""))
        assertEquals(3, levenshtein("kitten", "sitting"))
        assertEquals(1, levenshtein("column", "colum"))
        assertEquals(levenshtein("flaw", "lawn"), levenshtein("lawn", "flaw"))
    }

    @Test
    fun `an exact match ignoring case and padding wins outright`() {
        assertEquals("Table", suggest("  table  ", listOf("Table", "Tables")))
        assertEquals("SERVICE", suggest("service", listOf("SERVICE", "Service")))
    }

    @Test
    fun `a candidate within a third of the length qualifies, with 2 as the least`() {
        assertEquals("Column", suggest("Colum", listOf("Column", "Schema")))
        assertEquals("Column", suggest("Colunm", listOf("Column", "Schema")))
        // 'dataTyp' is 7 characters: the threshold is 2, 'dataType' is 1 away.
        assertEquals("dataType", suggest("dataTyp", listOf("dataType", "typeName")))
    }

    @Test
    fun `a prefix qualifies however far it is`() {
        assertEquals("classifications", suggest("class", listOf("classifications", "name")))
    }

    @Test
    fun `a part of a candidate qualifies from three characters on`() {
        assertEquals("ownClassifications", suggest("classif", listOf("ownClassifications", "unrelated")))
        assertNull(suggest("ab", listOf("xxabxxxxxx")))
    }

    @Test
    fun `ties go to the closer one, then to the alphabet`() {
        assertEquals("cat", suggest("cot", listOf("dot", "cat")))
        assertEquals("bat", suggest("cat", listOf("cot", "bat")))
        assertEquals("abc", suggest("abcd", listOf("abcde", "abc")))
    }

    @Test
    fun `nothing near answers null, so does nothing to choose from`() {
        assertNull(suggest("xyz", listOf("completelyDifferent", "alsoUnrelated")))
        assertNull(suggest("anything", emptyList()))
    }

    @Test
    fun `a name too long to be a typo is not compared`() {
        val long = "a".repeat(MAX_SUGGESTION_INPUT_CHARS + 1)
        assertNull(suggest(long, listOf(long)))
        val longest = "a".repeat(MAX_SUGGESTION_INPUT_CHARS)
        assertEquals(longest, suggest(longest, listOf(longest)))
    }
}
