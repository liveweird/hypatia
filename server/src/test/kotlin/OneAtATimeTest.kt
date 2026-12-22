package ch.nokillswit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OneAtATimeTest {
    private val log = mutableListOf<String>()

    private fun servers(failPreparing: Set<String> = emptySet(), failMaking: Set<String> = emptySet()) = OneAtATime<String, StringBuilder>(
        make = { key ->
            log += "make $key"
            check(key !in failMaking) { "no container for $key" }
            StringBuilder(key)
        },
        prepare = { _, server ->
            log += "prepare $server"
            check(server.toString() !in failPreparing) { "DDL failed on $server" }
        },
        stop = { server -> log += "stop $server" },
    )

    @Test
    fun `a server is made once, and the one before is stopped when the next is asked for`() {
        val servers = servers()
        val first = servers.of("a")
        assertSame(first, servers.of("a"))
        servers.of("b")
        servers.release()
        servers.release()
        assertEquals(listOf("make a", "prepare a", "stop a", "make b", "prepare b", "stop b"), log)
    }

    @Test
    fun `a server that cannot be prepared is stopped, and every later ask fails at once with the first cause`() {
        val servers = servers(failPreparing = setOf("a"))
        val first = assertFailsWith<IllegalStateException> { servers.of("a") }
        assertEquals("DDL failed on a", first.message)
        repeat(3) {
            val again = assertFailsWith<IllegalStateException> { servers.of("a") }
            assertSame(first, again.cause)
        }
        assertEquals(listOf("make a", "prepare a", "stop a"), log, "one start, one stop, and nothing left behind")
        servers.of("b")
        assertTrue(log.takeLast(2) == listOf("make b", "prepare b"), "the next version is not held back")
    }

    @Test
    fun `a server that cannot be made has nothing to stop, and fails the same way`() {
        val servers = servers(failMaking = setOf("a"))
        assertFailsWith<IllegalStateException> { servers.of("a") }
        assertFailsWith<IllegalStateException> { servers.of("a") }
        assertEquals(listOf("make a"), log)
    }

    @Test
    fun `a failed server does not stop the one that is up`() {
        val servers = servers(failPreparing = setOf("b"))
        servers.of("a")
        assertFailsWith<IllegalStateException> { servers.of("b") }
        assertEquals(listOf("make a", "prepare a", "stop a", "make b", "prepare b", "stop b"), log)
    }
}
