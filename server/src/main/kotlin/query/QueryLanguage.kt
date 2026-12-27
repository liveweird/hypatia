package ch.nokillswit.query

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.infra.validation.InvalidPayloadException
import ch.nokillswit.infra.validation.invalidPayloadJson
import kotlinx.serialization.Serializable

/*
 * The catalog's query language (`.claude/docs/query-language.md`): a read-only openCypher subset over metadata, never over the data
 * the metadata describes. Text becomes an AST (`QueryParser.kt`), the AST gets its meaning (`QueryBinder.kt`: which variable is
 * which kind of asset, which property has which type), and that becomes one SQL statement (`QuerySql.kt`) PostgreSQL plans and
 * runs. This file holds the caps, the diagnostics and the wire shapes.
 */

/** Declared as `maxLength` in the contract. */
const val MAX_QUERY_LENGTH = 2_000

/** Node patterns in the whole query, `EXISTS` blocks included: each one is a join. */
const val MAX_QUERY_NODE_PATTERNS = 32
const val MAX_QUERY_VARIABLES = 32

/** The upper bound of a variable-length relationship; `*` alone is `1..10`. */
const val MAX_QUERY_HOPS = 10
const val MAX_QUERY_LIMIT = 1_000_000

/** Longer names than this are no typo of anything. */
const val MAX_SUGGESTION_INPUT_CHARS = 128

/** Why a query was refused: stable codes clients may switch on. A query is accepted whole or not at all. */
enum class QueryCode {
    /** It does not read as a query. */
    SYNTAX,

    /** Cypher that this subset leaves out, named in the message. */
    UNSUPPORTED,
    UNKNOWN_LABEL,
    UNKNOWN_RELATIONSHIP,
    UNKNOWN_PROPERTY,
    UNKNOWN_VARIABLE,
    DUPLICATE_VARIABLE,

    /** A property or pattern that a relationship variable does not have. */
    RELATIONSHIP_VARIABLE,

    /** Kinds that cannot stand at the two ends of the relationship. */
    KIND_MISMATCH,

    /** A relationship end that could be a table or a column: the query has to say which. */
    AMBIGUOUS_KIND,
    TYPE_MISMATCH,

    /** A value the property can never have. */
    UNKNOWN_VALUE,
    INVALID_REGEX,
    INVALID_RANGE,
    INVALID_LIMIT,

    /** Patterns that nothing connects: every combination would match. */
    DISCONNECTED_PATTERN,
    TOO_MANY_PATTERNS,
    TOO_MANY_VARIABLES,
    QUERY_TOO_LONG,

    /** It ran out of its time budget. */
    TIMEOUT,

    /** It needed more temporary disk space than the database gives a query. */
    TOO_MUCH_SPACE,
    ;

    fun at(span: Span?, message: String): QueryDiagnostic =
        QueryDiagnostic(name, message, span?.line, span?.column, span?.endLine, span?.endColumn)
}

/** One problem with a query, with its place in the text when it has one (1-based, end exclusive). */
@Serializable
data class QueryDiagnostic(
    val code: String,
    val message: String,
    val line: Int?,
    val column: Int?,
    val endLine: Int?,
    val endColumn: Int?,
)

/** Stops the parser: it cannot make sense of what follows its first error. */
internal class QueryException(val diagnostic: QueryDiagnostic) : RuntimeException(diagnostic.message)

/** A refused query: a `400` problem that carries the [diagnostics]. */
class InvalidQueryException(val diagnostics: List<QueryDiagnostic>) : InvalidPayloadException(
    diagnostics.joinToString("; ") { if (it.line == null) it.message else "${it.line}:${it.column} ${it.message}" },
) {
    override fun problemJson(title: String, status: Int, instance: String?): String =
        invalidPayloadJson.encodeToString(
            QueryProblem(title = title, status = status, detail = message, instance = instance, diagnostics = diagnostics),
        )
}

@Serializable
data class QueryProblem(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
    val diagnostics: List<QueryDiagnostic>,
)

@Serializable
data class QueryRequest(val query: String, val page: Int = 1, val pageSize: Int = 20)

@Serializable
data class QueryCheckRequest(val query: String)

@Serializable
data class QueryCheckResponse(val valid: Boolean, val diagnostics: List<QueryDiagnostic>)

enum class PropertyType { STRING, NUMBER, BOOLEAN, LIST }

@Serializable
data class QueryPropertyResponse(val name: String, val type: PropertyType, val description: String, val values: List<String>?)

@Serializable
data class QueryLabelResponse(val name: String, val kind: AssetKind, val properties: List<QueryPropertyResponse>)

@Serializable
data class QueryRelationshipResponse(val name: String, val description: String, val properties: List<QueryPropertyResponse>)

@Serializable
data class QueryExample(val key: String, val query: String)

@Serializable
data class QueryVocabularyResponse(
    val labels: List<QueryLabelResponse>,
    val relationships: List<QueryRelationshipResponse>,
    val examples: List<QueryExample>,
)
