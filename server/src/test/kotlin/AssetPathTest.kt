package ch.nokillswit

import ch.nokillswit.catalog.AssetPath
import io.ktor.server.plugins.BadRequestException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The address of an asset by name (`catalog/AssetPath.kt`): its quoting rules and what is refused as malformed. */
class AssetPathTest {
    @Test
    fun `plain names are joined with dots and left unquoted`() {
        assertEquals("shop", AssetPath.format(listOf("shop")))
        assertEquals("shop.public.orders.customer_id", AssetPath.format(listOf("shop", "public", "orders", "customer_id")))
        assertEquals("a-b.c d", AssetPath.format(listOf("a-b", "c d")))
    }

    @Test
    fun `a name with a dot, a quote or surrounding whitespace is quoted and inner quotes are doubled`() {
        assertEquals("\"a.b\".c", AssetPath.format(listOf("a.b", "c")))
        assertEquals("\"say \"\"hi\"\"\"", AssetPath.format(listOf("say \"hi\"")))
        assertEquals("\" padded \".x", AssetPath.format(listOf(" padded ", "x")))
        assertEquals("\"trailing \"", AssetPath.format(listOf("trailing ")))
    }

    @Test
    fun `parse reads one to four names`() {
        assertEquals(listOf("shop"), AssetPath.parse("shop"))
        assertEquals(listOf("shop", "public", "orders", "total"), AssetPath.parse("shop.public.orders.total"))
        assertEquals(listOf("a.b", "c"), AssetPath.parse("\"a.b\".c"))
        assertEquals(listOf("x", "say \"hi\""), AssetPath.parse("x.\"say \"\"hi\"\"\""))
    }

    @Test
    fun `parse accepts a quote inside an unquoted name as it is`() {
        assertEquals(listOf("a\"b"), AssetPath.parse("a\"b"))
    }

    @Test
    fun `format and parse are inverse for awkward names`() {
        val awkward = listOf(
            listOf("plain"),
            listOf("a.b", "c.d", "e.f", "g.h"),
            listOf("\"", "\"\"", "\".\""),
            listOf(" leading", "trailing ", "  both  "),
            listOf("with space", "with-dash", "tab\tinside"),
            listOf("zażółć", "gęślą", "jaźń"),
            listOf(".", "..", "..."),
        )
        for (names in awkward) {
            assertEquals(names, AssetPath.parse(AssetPath.format(names)), "round trip of $names")
        }
    }

    @Test
    fun `malformed paths are a 400 that names the problem`() {
        val malformed = listOf(
            "", ".", "a.", ".a", "a..b", "\"abc", "\"a\"b", "\"a\" .b", "\"\"", "a.\"", "a.b.c.d.e", "\"a\".\"b\".\"c\".\"d\".\"e\"",
        )
        for (path in malformed) {
            val failure = assertFailsWith<BadRequestException>("path <$path>") { AssetPath.parse(path) }
            assertTrue(failure.message!!.contains("asset path", ignoreCase = true), failure.message)
        }
    }

    @Test
    fun `a malformed path is shown cut to 200 characters in the message`() {
        val failure = assertFailsWith<BadRequestException> { AssetPath.parse("a.".repeat(500)) }
        assertTrue(failure.message!!.length < 400, "the message must not echo a huge input: ${failure.message!!.length}")
        val tooMany = assertFailsWith<BadRequestException> { AssetPath.parse("a.b.c.d.e") }
        assertTrue(tooMany.message!!.contains("more than four"))
    }
}
