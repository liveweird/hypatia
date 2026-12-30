package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.integration.IntegrationScope
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** What the agents are told while the database is slow: a held lock stands for a statement that has much to do. */
class McpBusyTest {
    private suspend fun ApplicationTestBuilder.enabled(vararg settings: Pair<String, String>) {
        configureApp("integration.enabled" to "true", *settings)
        startApplication()
    }

    /** How many statements wait for the locks of [holder]. */
    private suspend fun waitingFor(holder: LockHolder): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM pg_stat_activity WHERE ${holder.pid} = ANY(pg_blocking_pids(pid))").long()
    }

    private suspend fun until(within: Long, holder: LockHolder, count: Long) = withContext(Dispatchers.IO) {
        withTimeoutOrNull(within) { while (waitingFor(holder) != count) delay(25) }
        assertEquals(count, waitingFor(holder))
    }

    @Test
    fun `a key whose requests are slow leaves room for the other keys`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { busy ->
            withMcpAgent(IntegrationScope.READ) { other ->
                val holder = holdLocks("LOCK TABLE classifications IN ACCESS EXCLUSIVE MODE")
                try {
                    coroutineScope {
                        val slow = List(4) { async(Dispatchers.IO) { runCatching { busy.call("list_classifications") } } }
                        until(within = 4_000, holder, count = 2)
                        // Before the fair share those four held every place, and this was a 429.
                        val answered = withContext(Dispatchers.IO) { other.call("list_databases") }
                        assertEquals(false, answered.isError, "${answered.data}")
                        assertTrue(waitingFor(holder) <= 2, "no more than two of the key's requests run")
                        holder.release()
                        // How they end depends on how long the machine took: what is asserted is the other key's answer.
                        slow.awaitAll()
                    }
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `calls that a key makes at once are all answered, though only two run at a time`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            val answers = coroutineScope { List(6) { async(Dispatchers.IO) { agent.call("list_databases") } }.awaitAll() }
            answers.forEach { assertEquals(false, it.isError, "${it.data}") }
        }
    }

    /** What each tool that reads is asked. A new one has to be named here. */
    private val calls: Map<String, JsonObject> = mapOf(
        "list_databases" to mcpArgs(),
        "list_classifications" to mcpArgs(),
        "list_owners" to mcpArgs(),
        "search_assets" to mcpArgs("q" to "orders"),
        "get_asset" to mcpArgs("path" to "nowhere.public"),
        "list_links" to mcpArgs("within" to "nowhere.public"),
        "run_query" to mcpArgs("query" to "MATCH (t:Table) RETURN t"),
        "describe_query_language" to mcpArgs(),
        "list_duplicate_candidates" to mcpArgs(),
        "list_suggestions" to mcpArgs(),
    )

    @Test
    fun `every tool that reads answers TIMEOUT after its five seconds and leaves nothing working in the database`() = testApplication {
        // A place for each call, so that what is measured is the read and not the wait for a turn.
        enabled("integration.admissionPermits" to "${calls.size}")
        withMcpAgent(IntegrationScope.READ) { agent ->
            val reading = agent.tools().filter { it["annotations"]?.jsonObject?.get("readOnlyHint")?.jsonPrimitive?.boolean == true }
            // `describe_lineage_method` is a text: it reads nothing.
            assertEquals(calls.keys + "describe_lineage_method", reading.map { it["name"]!!.jsonPrimitive.content }.toSet())
        }
        // The keys are made before the lock, which making one would wait for.
        withMcpAgents(calls.size / 2) { agents ->
            val holder = holdLocks(
                "LOCK TABLE databases, assets, asset_links, classifications, owners, suggestions IN ACCESS EXCLUSIVE MODE",
            )
            try {
                coroutineScope {
                    calls.entries.mapIndexed { index, (tool, arguments) ->
                        async(Dispatchers.IO) {
                            val asked = TimeSource.Monotonic.markNow()
                            val answer = agents[index / 2].call(tool, arguments)
                            assertEquals("TIMEOUT", answer.code, "$tool: ${answer.data}")
                            assertTrue(asked.elapsedNow() < ANSWERED_WITHIN, "$tool took ${asked.elapsedNow()}")
                        }
                    }.awaitAll()
                }
                until(within = 3_000, holder, count = 0)
            } finally {
                holder.release()
            }
        }
    }

    /** Runs [block] with [count] keys, each of which may have two requests running. */
    private suspend fun ApplicationTestBuilder.withMcpAgents(
        count: Int,
        agents: List<McpAgent> = emptyList(),
        block: suspend (List<McpAgent>) -> Unit,
    ) {
        if (agents.size == count) return block(agents)
        withMcpAgent(IntegrationScope.READ) { withMcpAgents(count, agents + it, block) }
    }

    private companion object {
        /** Well under the 30 s any other statement has, and room for a loaded machine. */
        val ANSWERED_WITHIN = 20.seconds
    }
}
