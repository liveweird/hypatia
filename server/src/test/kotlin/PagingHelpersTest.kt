package ch.nokillswit

import ch.nokillswit.infra.paging.DEFAULT_PAGE_SIZE
import ch.nokillswit.infra.paging.MAX_PAGE_SIZE
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.validatedPage
import io.ktor.server.plugins.BadRequestException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [validatedPage] (`infra/paging/Paging.kt`), the bound check behind the MCP list tools.
 */
class PagingHelpersTest {
    @Test
    fun `validatedPage defaults, accepts the bounds, and refuses everything outside them`() {
        val defaults = validatedPage(null, null)
        assertEquals(1, defaults.page)
        assertEquals(DEFAULT_PAGE_SIZE, defaults.pageSize)
        assertEquals(listOf(SortField("id", descending = false)), defaults.sort)

        assertEquals(MAX_PAGE_SIZE, validatedPage(1, MAX_PAGE_SIZE).pageSize)
        assertEquals(1, validatedPage(1, 1).pageSize)
        assertEquals(Int.MAX_VALUE, validatedPage(Int.MAX_VALUE, 1).page)
        val sort = listOf(SortField("identifier", false), SortField("id", false))
        assertEquals(sort, validatedPage(2, 5, sort).sort)

        assertEquals(
            "pageSize must be between 1 and $MAX_PAGE_SIZE",
            assertFailsWith<BadRequestException> { validatedPage(1, MAX_PAGE_SIZE + 1) }.message,
        )
        assertEquals("pageSize must be between 1 and $MAX_PAGE_SIZE", assertFailsWith<BadRequestException> { validatedPage(1, 0) }.message)
        assertEquals("pageSize must be between 1 and $MAX_PAGE_SIZE", assertFailsWith<BadRequestException> { validatedPage(1, -1) }.message)
        assertEquals("page must be >= 1", assertFailsWith<BadRequestException> { validatedPage(0, 10) }.message)
        assertEquals("page must be >= 1", assertFailsWith<BadRequestException> { validatedPage(-3, null) }.message)
    }
}
