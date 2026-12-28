package ch.nokillswit

import ch.nokillswit.toadie.ToadieQuery
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A Toadie that holds the most one reading takes (`ToadieReadLimits`, `security.md` "Heap layout"), for `PostgresServiceHeapTest`. It
 * runs in the test's JVM and makes every answer when it is asked, so that nothing of it is in the heap that is measured.
 *
 * [BLUEPRINTS] blueprints (Toadie's own ceiling) of [DEFINITIONS] relations each are the 20,000 definitions; [PEOPLED] of them hold
 * [PER_BLUEPRINT] entities each, 10,000 in all, and every entity has [ENDS] relation ends and [ENDS] teams, 100,000 of each. Every
 * name and title is as long as Toadie allows, and two of five of its characters are `€`: three bytes on the wire and two in the
 * heap, which brings a page of 100 entities to just under the 1 MiB that an answer may have. Every reading finds a new revision, in
 * which every title differs, so that every publish writes every entity.
 */
internal class ToadieAtCaps : AutoCloseable {
    private val revision = AtomicLong()

    /** The bytes of the largest page of entities served. */
    val largestEntityPage = AtomicInteger()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { handle(it) }
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"

    private fun handle(exchange: HttpExchange) {
        try {
            val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
            val operation = request.getValue("operationName").jsonPrimitive.content
            val variables = request.getValue("variables").jsonObject
            fun number(name: String) = variables.getValue(name).jsonPrimitive.int
            val body = when (operation) {
                ToadieQuery.REVISION.operation -> """{"data":{"blueprints":{"revision":"${revision.incrementAndGet()}"}}}"""
                ToadieQuery.BLUEPRINTS.operation -> page("blueprints", number("page"), number("pageSize"), BLUEPRINTS, ::blueprint)
                else -> {
                    val of = variables.getValue("blueprint").jsonPrimitive.content.substringAfter('b').substringBefore('-').toInt()
                    val total = if (of < PEOPLED) PER_BLUEPRINT else 0
                    page("entities", number("page"), number("pageSize"), total) { entity(of, it) }
                }
            }.encodeToByteArray()
            if (operation == ToadieQuery.ENTITIES.operation) largestEntityPage.accumulateAndGet(body.size, ::maxOf)
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.write(body)
        } catch (_: IOException) {
            // The reader hangs up on an answer over its cap, and asks for fewer rows.
        } finally {
            exchange.close()
        }
    }

    private fun page(field: String, page: Int, size: Int, total: Int, item: (Int) -> String): String {
        val first = (page - 1) * size
        val items = (first until minOf(first + size, total)).joinToString(",", transform = item)
        return """{"data":{"$field":{"items":[$items],"page":$page,"pageSize":$size,"total":$total,""" +
            """"revision":"${revision.get()}"}}}"""
    }

    private fun blueprint(number: Int): String {
        val relations = (0 until DEFINITIONS).joinToString(",") {
            """"${relationName(number, it)}":{"target":"${blueprintName(target(number, it))}"}"""
        }
        return """{"identifier":"${blueprintName(number)}","relations":{$relations}}"""
    }

    private fun entity(blueprint: Int, number: Int): String {
        val id = blueprint * PER_BLUEPRINT + number + 1
        val teams = (0 until ENDS).joinToString(",") { "\"${long("m$id-$it-", MAX_TEXT)}\"" }
        val relations = (0 until ENDS).joinToString(",") {
            """"${relationName(blueprint, it)}":"${identifier(target(blueprint, it), number)}""""
        }
        return """{"id":"$id","blueprint":"${blueprintName(blueprint)}","identifier":"${identifier(blueprint, number)}",""" +
            """"title":"${long("t${revision.get()}-$id-", MAX_TEXT)}","team":[$teams],"relations":{$relations}}"""
    }

    override fun close() = server.stop(0)

    companion object {
        const val BLUEPRINTS = 200
        const val DEFINITIONS = 100
        const val PEOPLED = 100
        const val PER_BLUEPRINT = 100

        /** The relation ends, and the teams, of one entity. */
        const val ENDS = 10
        const val ENTITIES = PEOPLED * PER_BLUEPRINT
        const val RELATION_ENDS = ENTITIES * ENDS

        private const val MAX_NAME = 100
        private const val MAX_TEXT = 200
        private const val HTTP_OK = 200

        /** [length] characters: [head], which keeps it apart from every other, then `€` for two of five and plain letters. */
        private fun long(head: String, length: Int): String {
            val euros = length * 2 / 5
            return head + "€".repeat(euros) + "x".repeat(length - head.length - euros)
        }

        private fun blueprintName(number: Int) = long("b$number-", MAX_NAME)

        /** No two definitions of the 20,000 have one name. */
        private fun relationName(blueprint: Int, number: Int) = long("r$blueprint-$number-", MAX_NAME)

        private fun identifier(blueprint: Int, number: Int) = long("e$blueprint-$number-", MAX_TEXT)

        /** Always a blueprint with entities, so that every relation end finds its entity at the publish. */
        private fun target(blueprint: Int, relation: Int) = (blueprint + relation + 1) % PEOPLED
    }
}
