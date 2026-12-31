package ch.nokillswit.toadie

import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.infra.fetch.OperatorHttpException
import ch.nokillswit.infra.fetch.OperatorHttpFailure
import ch.nokillswit.infra.fetch.OperatorResponse
import ch.nokillswit.infra.validation.JsonShapeVerdict
import ch.nokillswit.infra.validation.scanJsonShape
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The fixed queries: the only texts ever sent. They ask for no `properties`, and what varies travels as variables. */
internal enum class ToadieQuery(val field: String, val operation: String, val text: String) {
    REVISION(
        "blueprints",
        "HypatiaToadieRevision",
        "query HypatiaToadieRevision { blueprints(page: 1, pageSize: 1) { revision } }",
    ),
    BLUEPRINTS(
        "blueprints",
        "HypatiaToadieBlueprints",
        "query HypatiaToadieBlueprints(\$page: Int!, \$pageSize: Int!) { " +
            "blueprints(page: \$page, pageSize: \$pageSize) { items { identifier relations } page pageSize total revision } }",
    ),
    ENTITIES(
        "entities",
        "HypatiaToadieEntities",
        "query HypatiaToadieEntities(\$blueprint: String!, \$page: Int!, \$pageSize: Int!) { " +
            "entities(blueprint: \$blueprint, page: \$page, pageSize: \$pageSize) " +
            "{ items { id blueprint identifier title team relations } page pageSize total revision } }",
    ),
}

/** What one request brought. */
internal sealed interface ToadieAnswer {
    /** The query's own field of `data`. */
    class Data(val field: JsonObject) : ToadieAnswer

    /**
     * Nothing, and fewer rows may bring it: the answer is too large for us or for Toadie, or Toadie gave a GraphQL error, which is
     * how it refuses a page over its own budgets (with HTTP 200). [otherwise] is the failure when a page cannot be made smaller.
     */
    class Smaller(val otherwise: ToadieProblem) : ToadieAnswer

    /** `429`: Toadie asks to come back after [retryAfterSeconds], or does not say. */
    class Wait(val retryAfterSeconds: Long?) : ToadieAnswer
}

private const val MAX_DEPTH = 100

/** Above any page within the limits of a reading, and low enough that the tree of one answer stays a few megabytes. */
private const val MAX_VALUES = 150_000

private const val OK = 200
private const val UNAUTHORIZED = 401
private const val FORBIDDEN = 403
private const val REQUEST_TIMEOUT = 408
private const val PAYLOAD_TOO_LARGE = 413
private const val TOO_MANY_REQUESTS = 429

/** One request to Toadie and what its answer means. No pacing, no retries and no budget: the reading has those. */
internal class ToadieExchange(private val connection: ToadieConnection, private val http: OperatorHttp) {
    suspend fun send(query: ToadieQuery, variables: JsonObject): ToadieAnswer {
        val body = buildJsonObject {
            put("query", query.text)
            put("operationName", query.operation)
            put("variables", variables)
        }.toString()
        val response = try {
            http.postJson("${connection.baseUrl}/integration/graphql", body, connection.apiKey)
        } catch (failure: OperatorHttpException) {
            return when (failure.kind) {
                OperatorHttpFailure.TOO_LARGE -> ToadieAnswer.Smaller(ToadieProblem.LIMIT_EXCEEDED)
                OperatorHttpFailure.TIMEOUT -> toadieFailure(ToadieProblem.TIMEOUT)
                OperatorHttpFailure.INVALID_URL,
                OperatorHttpFailure.UNAVAILABLE,
                OperatorHttpFailure.BUSY,
                OperatorHttpFailure.HOST_NOT_ALLOWED,
                -> toadieFailure(ToadieProblem.UPSTREAM_UNAVAILABLE)
            }
        }
        return answer(response, query.field)
    }

    private fun answer(response: OperatorResponse, field: String): ToadieAnswer = when (response.status) {
        OK -> parsed(response.body, field)
        UNAUTHORIZED, FORBIDDEN -> toadieFailure(ToadieProblem.AUTHENTICATION_FAILED)
        REQUEST_TIMEOUT -> toadieFailure(ToadieProblem.TIMEOUT)
        PAYLOAD_TOO_LARGE -> ToadieAnswer.Smaller(ToadieProblem.LIMIT_EXCEEDED)
        TOO_MANY_REQUESTS -> ToadieAnswer.Wait(response.retryAfterSeconds)
        else -> toadieFailure(ToadieProblem.UPSTREAM_UNAVAILABLE)
    }

    private fun parsed(body: String, field: String): ToadieAnswer {
        when (scanJsonShape(body.toByteArray(Charsets.UTF_8), MAX_DEPTH, MAX_VALUES)) {
            JsonShapeVerdict.TooDeep -> toadieFailure(ToadieProblem.INVALID_RESPONSE)
            JsonShapeVerdict.TooManyValues, JsonShapeVerdict.TooManyMessages -> return ToadieAnswer.Smaller(ToadieProblem.LIMIT_EXCEEDED)
            JsonShapeVerdict.Ok -> Unit
        }
        val root: JsonElement = try {
            Json.parseToJsonElement(body)
        } catch (_: IllegalArgumentException) {
            // The parser's message quotes the answer, so it goes no further.
            toadieFailure(ToadieProblem.INVALID_RESPONSE)
        }
        val fields = root.asObject()
        if (hasErrors(fields["errors"])) return ToadieAnswer.Smaller(ToadieProblem.GRAPHQL_ERROR)
        return ToadieAnswer.Data(fields["data"].asObject()[field].asObject())
    }

    private fun hasErrors(errors: JsonElement?): Boolean = when (errors) {
        null, JsonNull -> false
        is JsonArray -> errors.isNotEmpty()
        is JsonObject, is JsonPrimitive -> toadieFailure(ToadieProblem.INVALID_RESPONSE)
    }
}
