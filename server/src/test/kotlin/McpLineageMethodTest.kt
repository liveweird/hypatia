package ch.nokillswit

import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.integration.CLIENT_REQUESTS_PER_MINUTE
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.integration.LINEAGE_METHOD_POINTER
import ch.nokillswit.suggestions.MAX_PENDING_PER_KEY
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The method `describe_lineage_method` answers is prose an agent follows, and nothing compiles it: what it names is read out of the
 * text here and looked for in the server, so that a renamed tool, argument or answer field, or a changed limit, fails.
 */
class McpLineageMethodTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private suspend fun McpAgent.method(): List<String> =
        call("describe_lineage_method").data.getValue("method").jsonArray.map { it.jsonPrimitive.content }

    /** The properties of a tool's arguments, those of the items of a list of objects among them. */
    private fun properties(tool: JsonObject): Map<String, JsonObject> {
        val own = tool.getValue("inputSchema").jsonObject["properties"]?.jsonObject.orEmpty().mapValues { it.value.jsonObject }
        val nested = own.values.mapNotNull { it["items"]?.jsonObject?.get("properties")?.jsonObject }
        return own + nested.flatMap { item -> item.entries.map { it.key to it.value.jsonObject } }
    }

    private fun values(property: JsonObject): Set<String> = property.getValue("enum").jsonArray.map { it.jsonPrimitive.content }.toSet()

    private fun Regex.found(text: String): Set<String> = findAll(text).map { it.value }.toSet()

    @Test
    fun `every tool and argument the method names is in tools list`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            val tools = agent.tools().associateBy { it.getValue("name").jsonPrimitive.content }
            val method = agent.method()

            val snake = SNAKE_CASE.found(method.joinToString("\n"))
            assertTrue(snake.containsAll(EXAMPLE_COLUMNS), "an example column that is gone leaves the list")
            assertEquals(emptySet(), snake - EXAMPLE_COLUMNS - tools.keys, "no such tool")
            assertTrue("list_links" in snake && "remove_link" in snake, snake.toString())

            var checked = 0
            for (line in method) {
                val named = (SNAKE_CASE.found(line) - EXAMPLE_COLUMNS).map { properties(tools.getValue(it)) }
                if (named.isEmpty()) continue
                for ((_, argument, value) in ASSIGNED.findAll(line).map { it.groupValues }) {
                    val property = named.firstNotNullOfOrNull { it[argument] }
                    assertTrue(property != null, "no argument '$argument' of a tool in: $line")
                    if (value.isNotEmpty()) assertContains(values(property), value)
                    checked++
                }
                for ((_, first, second) in STATUSES.findAll(line).map { it.groupValues }) {
                    val status = named.firstNotNullOf { it["status"] }
                    assertTrue(values(status).containsAll(listOf(first, second)), line)
                    checked++
                }
            }
            assertTrue(checked >= 4, "the patterns found the arguments: $checked")

            // The part on how to write a link names every argument of one, and every transformation there is.
            val writing = method.dropWhile { it != "HOW TO WRITE A LINK" }.takeWhile { it.isNotEmpty() }
            val link = tools.getValue("add_links").getValue("inputSchema").jsonObject.getValue("properties").jsonObject
                .getValue("links").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
            for (argument in link.keys) {
                assertTrue(writing.any { Regex("""\b$argument\b""").containsMatchIn(it) }, "the method does not say what $argument is")
            }
            val transformations = writing.single { it.startsWith("- transformation:") }
            assertEquals(
                values(link.getValue("transformation").jsonObject),
                Regex("""\b[A-Z]{3,}(?= \()""").found(transformations),
            )
            assertContains(values(link.getValue("kind").jsonObject), LinkKind.DERIVED_FROM.name)
            assertTrue(writing.any { "kind ${LinkKind.DERIVED_FROM.name}." in it })
        }
    }

    @Test
    fun `every answer field the method names is in an answer`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = "${db.name}.public.orders.total"
        val customer = "${db.name}.public.orders.customer_id"
        admin.addLink(LinkKind.DUPLICATES, admin.assetAt(db.id, total).id, admin.assetAt(db.id, customer).id)
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val link = mapOf("kind" to LinkKind.DERIVED_FROM.name, "source" to total, "target" to customer)
            val suggested = agent.call("add_links", mcpArgs("links" to listOf(link)))
            val item = agent.call("list_links", mcpArgs("within" to total)).items.first()
            val arguments = agent.tools().flatMap { properties(it).keys }.toSet()
            val text = agent.method().joinToString("\n")
            withMcpAgent(IntegrationScope.READ) { other ->
                val asset = other.call("get_asset", mcpArgs("path" to total))

                val fields = suggested.data.keys + item.keys + asset.data.keys
                for (field in listOf("mode", "unchanged", "alreadyWaiting", "refused", "provenance", "suggestionsOfOthers")) {
                    assertContains(text, field)
                    assertContains(fields, field)
                }
                assertEquals(emptySet(), CAMEL_CASE.found(text) - arguments - fields, "neither an argument nor an answer field")
                assertContains(text, "mode \"${suggested.text("mode")}\"")
            }
        }
    }

    @Test
    fun `the numbers in the method are the server's limits`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            val tools = agent.tools().associateBy { it.getValue("name").jsonPrimitive.content }
            val perCall = listOf("add_links", "update_links").map {
                properties(tools.getValue(it)).getValue("links").getValue("maxItems").jsonPrimitive.int
            }.distinct().single()
            val text = agent.method().joinToString("\n")

            fun grouped(number: Int) = "%,d".format(Locale.US, number)
            val tooMany = HttpStatusCode.TooManyRequests.value
            assertContains(text, "at most ${grouped(MAX_NOTE_LENGTH)} characters")
            assertContains(text, "about ${grouped(MAX_PENDING_PER_KEY)} suggestions waiting")
            assertContains(text, "at most $perCall links in a call of add_links or update_links")
            assertContains(text, "A key has $CLIENT_REQUESTS_PER_MINUTE calls a minute")
            assertContains(text, "HTTP $tooMany")
            // No other number but those of the steps.
            val numbers = Regex("""\d+(?:,\d{3})*""").found(text).map { it.replace(",", "").toInt() }.filter { it >= 10 }.toSet()
            assertEquals(setOf(MAX_NOTE_LENGTH, MAX_PENDING_PER_KEY, perCall, CLIENT_REQUESTS_PER_MINUTE, tooMany), numbers)
        }
    }

    @Test
    fun `the method is one text for every key, also one that sees nothing`() = testApplication {
        enabled()
        catalogAdmin().shopDatabase()
        var whole = ""
        withMcpAgent(IntegrationScope.TRUSTED) { agent -> whole = agent.answer("describe_lineage_method") }
        val nothing = KeyAccess(IntegrationScope.READ, seesAll = false, emptyList(), changesAll = false, emptyList())
        withMcpAgent(nothing) { agent ->
            assertEquals(0, agent.call("list_databases").int("total"))
            assertEquals(whole, agent.answer("describe_lineage_method"))
        }
        assertContains(whole, "LINEAGE FROM APPLICATION CODE")
    }

    @Test
    fun `the tools an agent would record lineage with point to the method`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            val pointing = agent.tools().filter { LINEAGE_METHOD_POINTER in it.getValue("description").jsonPrimitive.content }
            assertEquals(
                setOf("add_links", "update_links", "list_links"),
                pointing.map { it.getValue("name").jsonPrimitive.content }.toSet(),
            )
        }
    }

    private companion object {
        val SNAKE_CASE = Regex("""\b[a-z]+(?:_[a-z]+)+\b""")
        val CAMEL_CASE = Regex("""\b[a-z]+(?:[A-Z][a-z]*)+\b""")

        /** `within = the database`, `kind = DERIVED_FROM`: an argument, and its value when that is a constant. */
        val ASSIGNED = Regex("""\b([a-zA-Z]+) = (?:([A-Z][A-Z_]+)\b)?""")
        val STATUSES = Regex("""\bstatus ([A-Z]+), then ([A-Z]+)""")

        /** The columns of the method's examples, the only other words written like a tool's name. */
        val EXAMPLE_COLUMNS = setOf("order_id", "recipient_id", "user_id")
    }
}
