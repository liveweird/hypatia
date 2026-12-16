package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.query.QueryCheckRequest
import ch.nokillswit.query.QueryCheckResponse
import ch.nokillswit.query.QueryDiagnostic
import ch.nokillswit.query.QueryProblem
import ch.nokillswit.query.QueryRequest
import ch.nokillswit.auth.LoginResponse
import io.ktor.client.HttpClient
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `[line, column, endLine, endColumn]` of the [occurrence]th [fragment] in [text], 1-based and end exclusive, as a diagnostic has them. */
fun placeOf(text: String, fragment: String, occurrence: Int = 0): List<Int> {
    var start = -1
    repeat(occurrence + 1) { start = text.indexOf(fragment, start + 1) }
    require(start >= 0) { "`$fragment` is not in `$text`" }
    fun at(offset: Int): Pair<Int, Int> {
        val before = text.substring(0, offset)
        return (before.count { it == '\n' } + 1) to (offset - (before.lastIndexOf('\n') + 1) + 1)
    }
    val (line, column) = at(start)
    val (endLine, endColumn) = at(start + fragment.length)
    return listOf(line, column, endLine, endColumn)
}

fun QueryDiagnostic.place(): List<Int?> = listOf(line, column, endLine, endColumn)

suspend fun HttpClient.runQuery(query: String, page: Int = 1, pageSize: Int = 100): HttpResponse =
    postJson("/api/v1/query", QueryRequest(query, page, pageSize))

suspend fun HttpClient.queryPage(query: String, page: Int = 1, pageSize: Int = 100): AssetPage {
    val response = runQuery(query, page, pageSize)
    assertEquals(HttpStatusCode.OK, response.status, "$query: ${response.bodyAsText()}")
    return response.body()
}

/**
 * The problem a refused query answers with: always a `400` carrying diagnostics. A problem leaves out a null place, which
 * [QueryDiagnostic] does not default, so it is read by hand.
 */
suspend fun HttpClient.refusedQuery(query: String): QueryProblem {
    val response = runQuery(query)
    assertEquals(HttpStatusCode.BadRequest, response.status, query)
    val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
    fun JsonObject.number(name: String) = this[name]?.takeIf { it !is JsonNull }?.jsonPrimitive?.int
    val diagnostics = body.getValue("diagnostics").jsonArray.map { element ->
        val found = element.jsonObject
        QueryDiagnostic(
            found.getValue("code").jsonPrimitive.content,
            found.getValue("message").jsonPrimitive.content,
            found.number("line"),
            found.number("column"),
            found.number("endLine"),
            found.number("endColumn"),
        )
    }
    val title = body.getValue("title").jsonPrimitive.content
    return QueryProblem(title = title, status = body.getValue("status").jsonPrimitive.int, diagnostics = diagnostics)
}

suspend fun HttpClient.checkQuery(query: String): QueryCheckResponse {
    val response = postJson("/api/v1/query/check", QueryCheckRequest(query))
    assertEquals(HttpStatusCode.OK, response.status, query)
    return response.body()
}

/** Runs every query of [cases] against the dense catalog and compares the assets it answers, as a set of `@D.public.orders` paths. */
suspend fun HttpClient.assertQueries(catalog: DenseCatalog, cases: Map<String, Collection<String>>) {
    for ((text, expected) in cases) {
        val query = catalog.q(text)
        val page = queryPage(query)
        val actual = page.items.map { catalog.pretty(it.path) }
        assertEquals(actual.size, actual.toSet().size, "an asset is answered once: $text")
        assertEquals(expected.toSortedSet(), actual.toSortedSet(), text)
        assertEquals(actual.size.toLong(), page.total, "total of $text")
    }
}

/**
 * A signed-in client that does not check responses against the contract. Only for what the contract gets wrong: a saved query
 * that does not parse is refused with a problem that carries `diagnostics`, which the `400` of that route does not declare.
 */
suspend fun ApplicationTestBuilder.unvalidatedClient(email: String, password: String): HttpClient {
    val token = jsonClient().login(email, password).body<LoginResponse>().token
    return createClient {
        install(ContentNegotiation) { json(); json(contentType = ContentType.parse("application/problem+json")) }
        install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
    }
}
