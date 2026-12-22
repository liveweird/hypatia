package ch.nokillswit

import ch.nokillswit.connectors.UnexpectedMessageException
import ch.nokillswit.connectors.splitTextArray
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The array of text as the connector splits it: the way PostgreSQL writes one, in one pass, and nothing it does not write for names. */
class PostgresRowsTest {
    private fun split(text: String) = buildList { splitTextArray(text) { add(it) } }

    @Test
    fun `an array is split the way PostgreSQL writes it`() {
        assertEquals(emptyList(), split("{}"))
        assertEquals(listOf("a"), split("{a}"))
        assertEquals(listOf("a", "b", "c"), split("{a,b,c}"))
        val written = "{\"a b\",\",\",\"{\",\"}\",\"\\\"\",\"\\\\\",\"NULL\",\"tab\there\",\"new\nline\",\u00e9,\u00a0x,\ud83d\ude00}"
        val names = listOf("a b", ",", "{", "}", "\"", "\\", "NULL", "tab\there", "new\nline", "\u00e9", "\u00a0x", "\ud83d\ude00")
        assertEquals(names, split(written))
        assertEquals(listOf("a'b", "with space"), split("{a'b,\"with space\"}"))
    }

    @Test
    fun `what PostgreSQL does not write for the names of columns is refused`() {
        val refused = listOf(
            "", "{", "}", "a", "{a", "a}", "{{a}}", "{a,{b}}", "{{}}", "{NULL}", "{null}", "{a,NULL}", "{,}", "{a,}", "{,a}", "{a,,b}",
            // An empty name, a name with a space that is not quoted, NUL, and the halves of surrogate pairs.
            "{\"\"}", "{a,\"\"}", "{\"\",a}", "{a b}", "{a\tb}", "{a\nb}", "{a\rb}", "{a\u000Bb}", "{a\u000Cb}", "{ a}", "{a }",
            "{\"a\u0000b\"}", "{a\u0000b}", "{\"\ud83d\"}", "{\"\ude00\"}", "{\"\ude00\ud83d\"}", "{\ud83dx}",
            "[1:1]={a}", "{a}{b}", "{a}x", "x{a}", "{\"a}", "{\"a\\}", "{\"a\"b}", "{a\"b}", "{a\\b}", "{a}}", "{a},{b}",
        )
        for (text in refused) assertFailsWith<UnexpectedMessageException>("'$text'") { split(text) }
    }

    @Test
    fun `the work is linear, whatever shape the text has`() {
        val long = "{" + "a,".repeat(2_100_000) + "a}"
        var count = 0
        val took = measureTimeMillis { splitTextArray(long) { count++ } }

        assertEquals(2_100_001, count)
        assertTrue(took < LIMIT_MILLIS, "$took ms")
        for (text in listOf("{".repeat(400_000), "{".repeat(400_000) + "}".repeat(400_000), "{\"" + "\\".repeat(400_000))) {
            val refused = measureTimeMillis { assertFailsWith<UnexpectedMessageException> { split(text) } }
            assertTrue(refused < LIMIT_MILLIS, "$refused ms")
        }
    }

    private companion object {
        const val LIMIT_MILLIS = 5_000L
    }
}
