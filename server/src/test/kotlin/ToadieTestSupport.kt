package ch.nokillswit

import ch.nokillswit.toadie.ToadieConnectionRequest
import ch.nokillswit.toadie.ToadieConnectionService
import ch.nokillswit.toadie.ToadieConnectionState
import ch.nokillswit.toadie.ToadieSaved
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val TOADIE_TEST_ADDRESS = "https://toadie.example"
internal const val TOADIE_TEST_KEY = "toadie-test-key-not-a-secret"

/**
 * Saves the connection as an administrator would, over what is stored now. No reading is started by it: the clock looks at the row
 * at its next round. Only in a database of the test's own: the connection is one row, and everybody over it would read Toadie.
 */
internal suspend fun ToadieConnectionService.saveForTest(
    baseUrl: String? = TOADIE_TEST_ADDRESS,
    apiKey: String? = TOADIE_TEST_KEY,
    enabled: Boolean = true,
    refreshSeconds: Int = 3_600,
    browserUrl: String? = null,
    usageRelations: List<String>? = null,
): ToadieSaved {
    val stored = state()
    val request = ToadieConnectionRequest(
        baseUrl, browserUrl, apiKey, enabled, refreshSeconds, stored.revision, usageRelations ?: stored.usageRelations,
    )
    return save(request, actingUserId = null)
}

internal const val TOADIE_CONNECTION_PATH = "/api/v1/toadie/connection"
internal const val TOADIE_CONNECTION_TEST_PATH = "/api/v1/toadie/connection-test"

internal suspend fun HttpClient.connection(): ToadieConnectionState {
    val response = get(TOADIE_CONNECTION_PATH)
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body()
}

/** A save of what the form was loaded with, changed where said; no key unless one is given. */
internal fun ToadieConnectionState.request(
    baseUrl: String? = this.baseUrl,
    apiKey: String? = null,
    enabled: Boolean = this.enabled,
    refreshSeconds: Int = this.refreshSeconds,
    browserUrl: String? = this.browserUrl,
    revision: Long = this.revision,
    usageRelations: List<String> = this.usageRelations,
) = ToadieConnectionRequest(baseUrl, browserUrl, apiKey, enabled, refreshSeconds, revision, usageRelations)

internal suspend fun HttpClient.saveConnection(request: ToadieConnectionRequest): HttpResponse = put(TOADIE_CONNECTION_PATH) {
    contentType(ContentType.Application.Json)
    setBody(request)
}

/** A Toadie on a loopback port with one blueprint and two services, as far as the real reader asks. */
internal class LoopbackToadie : AutoCloseable {
    val authorizations = CopyOnWriteArrayList<String>()

    @Volatile
    var status = 200
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/integration/graphql") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
            val variables = request.getValue("variables").jsonObject
            fun page(field: String, items: List<String>) = """{"data":{"$field":{"items":[${items.joinToString()}],""" +
                """"page":${variables.getValue("page").jsonPrimitive.int},""" +
                """"pageSize":${variables.getValue("pageSize").jsonPrimitive.int},"total":${items.size},"revision":"7"}}}"""
            fun service(id: Int, identifier: String) =
                """{"id":"$id","blueprint":"service","identifier":"$identifier","title":"$identifier","team":null,"relations":{}}"""
            val answer = when (request.getValue("operationName").jsonPrimitive.content) {
                "HypatiaToadieBlueprints" -> page("blueprints", listOf("""{"identifier":"service","relations":{}}"""))
                "HypatiaToadieEntities" -> page("entities", listOf(service(1, "checkout"), service(2, "orders")))
                else -> """{"data":{"blueprints":{"revision":"7"}}}"""
            }.encodeToByteArray()
            exchange.sendResponseHeaders(status, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}
