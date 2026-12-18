package ch.nokillswit.query

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.enumOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val SavedQueryServiceKey = AttributeKey<SavedQueryService>("SavedQueryService")

private const val MAX_NAME_LENGTH = 100
val SAVED_QUERY_SORT_FIELDS: Set<String> = setOf("id", "name", "updatedAt")
val SAVED_QUERY_DEFAULT_SORT: List<SortField> = listOf(SortField("name", descending = false))

enum class QueryVisibility { PRIVATE, PUBLIC }

@Serializable
data class SavedQueryRequest(val name: String, val visibility: QueryVisibility, val query: String)

@Serializable
data class SavedQueryResponse(
    val id: UInt,
    val name: String,
    val visibility: QueryVisibility,
    val query: String,
    val createdBy: UInt,
    val createdByName: String,
    val createdAt: Long,
    val updatedAt: Long,
)

typealias SavedQueryPage = PageResponse<SavedQueryResponse>

/**
 * The request trimmed and checked. The text only has to parse: whether its names still exist can change after it was saved, so that
 * is for the moment it runs.
 */
fun SavedQueryRequest.validated(): SavedQueryRequest {
    val sanitized = copy(name = sanitizeSingleLine(name, "name"), query = sanitizeMultiLine(query, "query"))
    if (sanitized.name.isEmpty() || sanitized.name.length > MAX_NAME_LENGTH) {
        throw BadRequestException("name must be between 1 and $MAX_NAME_LENGTH characters")
    }
    try {
        parseQuery(sanitized.query)
    } catch (expected: QueryException) {
        throw InvalidQueryException(listOf(expected.diagnostic))
    }
    return sanitized
}

/** Named queries: PRIVATE ones exist for their creator only, PUBLIC ones for everybody; only the creator changes either. */
class SavedQueryService(private val database: R2dbcDatabase) {
    private object SavedQueries : UIntIdTable("saved_queries") {
        val name = varchar("name", MAX_NAME_LENGTH)
        val visibility = enumerationByName<QueryVisibility>("visibility", 10)
        val query = text("query")
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val updatedAt = long("updated_at")
        val markedAsDeleted = bool("marked_as_deleted").default(false)
    }

    private val sortColumns =
        mapOf("id" to SavedQueries.id, "name" to SavedQueries.name, "updatedAt" to SavedQueries.updatedAt)

    private fun joined() = SavedQueries.join(UserService.Users, JoinType.INNER, SavedQueries.createdBy, UserService.Users.id)

    private fun visibleTo(userId: UInt): Op<Boolean> = (SavedQueries.markedAsDeleted eq false) and
        ((SavedQueries.visibility eq QueryVisibility.PUBLIC) or (SavedQueries.createdBy eq userId))

    suspend fun list(userId: UInt, paging: PageRequest): SavedQueryPage = suspendTransaction(database) {
        val total = SavedQueries.selectAll().where { visibleTo(userId) }.count()
        val items = joined().selectAll().where { visibleTo(userId) }.applyPaging(paging, sortColumns).map { it.toResponse() }.toList()
        paging.toPage(items, total)
    }

    suspend fun read(id: UInt, userId: UInt): SavedQueryResponse? = suspendTransaction(database) {
        joined().selectAll().where { visibleTo(userId) and (SavedQueries.id eq id) }.singleOrNull()?.toResponse()
    }

    suspend fun create(request: SavedQueryRequest, userId: UInt): UInt {
        val valid = request.validated()
        return suspendTransaction(database) {
            val now = System.currentTimeMillis()
            SavedQueries.insert {
                it.fill(valid, now)
                it[createdBy] = userId
                it[createdAt] = now
            }[SavedQueries.id].value
        }
    }

    /** Answers who may before it looks at what they sent, so the request never tells a stranger that a private query exists. */
    suspend fun update(id: UInt, request: SavedQueryRequest, userId: UInt) = suspendTransaction(database) {
        requireCreator(id, userId)
        val valid = request.validated()
        SavedQueries.update({ SavedQueries.id eq id }) { it.fill(valid, System.currentTimeMillis()) }
    }

    suspend fun delete(id: UInt, userId: UInt) = suspendTransaction(database) {
        requireCreator(id, userId)
        SavedQueries.update({ SavedQueries.id eq id }) { it[markedAsDeleted] = true }
    }

    /** The verdict on [userId] before a body is read; the change itself decides again under its lock. */
    suspend fun requireChangeable(id: UInt, userId: UInt) = suspendTransaction(database) { requireCreator(id, userId) }

    /** Somebody else's PRIVATE query is not found; a PUBLIC one everybody sees anyway, so there it is an honest `403`. */
    private suspend fun requireCreator(id: UInt, userId: UInt) {
        val stored = SavedQueries.selectAll().where { visibleTo(userId) and (SavedQueries.id eq id) }.forUpdate().singleOrNull()
            ?: throw NotFoundException("Saved query not found")
        if (stored[SavedQueries.createdBy].value != userId) throw ForbiddenException("Only its creator may change a saved query")
    }

    private fun UpdateBuilder<*>.fill(request: SavedQueryRequest, now: Long) {
        this[SavedQueries.name] = request.name
        this[SavedQueries.visibility] = request.visibility
        this[SavedQueries.query] = request.query
        this[SavedQueries.updatedAt] = now
    }

    /** A visibility that was damaged outside the app reads as PRIVATE, which is what the statements that find it already take it for. */
    private fun ResultRow.toResponse() = SavedQueryResponse(
        id = this[SavedQueries.id].value,
        name = this[SavedQueries.name],
        visibility = enumOrNull(SavedQueries.visibility, StoredRow("Saved query", this[SavedQueries.id].value), "visibility")
            ?: QueryVisibility.PRIVATE,
        query = this[SavedQueries.query],
        createdBy = this[SavedQueries.createdBy].value,
        createdByName = this[UserService.Users.name],
        createdAt = this[SavedQueries.createdAt],
        updatedAt = this[SavedQueries.updatedAt],
    )
}
