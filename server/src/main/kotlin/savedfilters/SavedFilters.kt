package ch.nokillswit.savedfilters

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.enumOrNull
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.noticeDamaged
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.validation.requireNoInvisibleCharacters
import ch.nokillswit.infra.validation.sanitizeSingleLine
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val SavedFilterServiceKey = AttributeKey<SavedFilterService>("SavedFilterService")

private const val MAX_NAME_LENGTH = 100
private const val MAX_PARAMS = 100
private const val MAX_VALUE_LENGTH = 2000

/** All names and values of one saved filter together, in characters. */
private const val MAX_PARAMS_LENGTH = 8000

/** How many one person keeps on one page; deleted ones do not count. */
const val MAX_SAVED_FILTERS_PER_VIEW = 50

private val PARAM_NAME = Regex("[A-Za-z][A-Za-z0-9]{0,39}")

val SAVED_FILTER_SORT_FIELDS: Set<String> = setOf("id", "name", "updatedAt")
val SAVED_FILTER_DEFAULT_SORT: List<SortField> = listOf(SortField("name", descending = false))

/** The pages that keep saved filters. */
enum class FilterView { TABLES, COLUMNS, GRAPH, LINEAGE, SUGGESTIONS }

enum class FilterVisibility { PRIVATE, PUBLIC }

/** One parameter of a page's address, decoded; a name may come more than once, and the order is kept. */
@Serializable
data class FilterParam(val name: String, val value: String)

@Serializable
data class SavedFilterRequest(val name: String, val visibility: FilterVisibility, val view: FilterView, val params: List<FilterParam>)

@Serializable
data class SavedFilterResponse(
    val id: UInt,
    val name: String,
    val visibility: FilterVisibility,
    val view: FilterView,
    val params: List<FilterParam>,
    val createdBy: UInt,
    val createdByName: String,
    val createdAt: Long,
    val updatedAt: Long,
)

typealias SavedFilterPage = PageResponse<SavedFilterResponse>

class SavedFilterLimit : TypedConflictException(
    "You cannot keep more than $MAX_SAVED_FILTERS_PER_VIEW saved filters on one page",
    "urn:hypatia:saved-filter-limit",
)

/**
 * The request with its name trimmed, and everything checked for its shape only: which parameters a page knows and whether what they
 * name still exists is for the page that opens them. A value is kept as it was sent. No message repeats what was sent.
 */
fun SavedFilterRequest.validated(): SavedFilterRequest {
    // Others read the name of a shared one beside its author's, and only the author could take a misleading one away.
    requireNoInvisibleCharacters(name, "name")
    val sanitized = copy(name = sanitizeSingleLine(name, "name"))
    if (sanitized.name.isEmpty() || sanitized.name.length > MAX_NAME_LENGTH) {
        throw BadRequestException("name must be between 1 and $MAX_NAME_LENGTH characters")
    }
    if (params.size > MAX_PARAMS) throw BadRequestException("params must hold at most $MAX_PARAMS items")
    params.forEach { it.requireSound() }
    if (params.sumOf { it.name.length + it.value.length } > MAX_PARAMS_LENGTH) {
        throw BadRequestException("the names and values of params must not exceed $MAX_PARAMS_LENGTH characters together")
    }
    return sanitized
}

private fun FilterParam.requireSound() {
    if (!PARAM_NAME.matches(name)) {
        throw BadRequestException("a name of params must be a letter followed by at most 39 letters or digits")
    }
    if (value.isEmpty() || value.length > MAX_VALUE_LENGTH) {
        throw BadRequestException("a value of params must be between 1 and $MAX_VALUE_LENGTH characters")
    }
    if (value.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) {
        throw BadRequestException("a value of params must not contain control characters")
    }
}

/**
 * Named filters of a page: PRIVATE ones exist for their creator only, PUBLIC ones for everybody; only the creator changes either.
 * Those of a deleted account are gone for everybody, and their rows stay.
 */
class SavedFilterService(private val database: R2dbcDatabase) {
    private object SavedFilters : UIntIdTable("saved_filters") {
        val name = varchar("name", MAX_NAME_LENGTH)
        val visibility = enumerationByName<FilterVisibility>("visibility", 10)
        val view = enumerationByName<FilterView>("view", 20)
        val params = text("params")
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val updatedAt = long("updated_at")
        val markedAsDeleted = bool("marked_as_deleted").default(false)
    }

    private val sortColumns =
        mapOf("id" to SavedFilters.id, "name" to SavedFilters.name, "updatedAt" to SavedFilters.updatedAt)

    private fun joined() = SavedFilters.join(UserService.Users, JoinType.INNER, SavedFilters.createdBy, UserService.Users.id)

    /** A subquery and not a join, so that a `FOR UPDATE` over this locks no account. */
    private fun ofAnActiveAccount(): Op<Boolean> = SavedFilters.createdBy inSubQuery
        UserService.Users.select(UserService.Users.id).where { UserService.Users.markedAsDeleted eq false }

    private fun visibleTo(userId: UInt): Op<Boolean> = (SavedFilters.markedAsDeleted eq false) and
        ((SavedFilters.visibility eq FilterVisibility.PUBLIC) or (SavedFilters.createdBy eq userId)) and
        ofAnActiveAccount()

    suspend fun list(userId: UInt, view: FilterView, paging: PageRequest): SavedFilterPage = suspendTransaction(database) {
        noticeUnknownViews()
        val listed = visibleTo(userId) and (SavedFilters.view eq view)
        val total = SavedFilters.selectAll().where { listed }.count()
        val items = joined().selectAll().where { listed }.applyPaging(paging, sortColumns).map { it.toResponse(view) }.toList()
        paging.toPage(items, total)
    }

    suspend fun read(id: UInt, userId: UInt): SavedFilterResponse? = suspendTransaction(database) {
        joined().selectAll().where { visibleTo(userId) and (SavedFilters.id eq id) }.singleOrNull()
            ?.let { row -> row.viewOrNull()?.let { row.toResponse(it) } }
    }

    suspend fun create(request: SavedFilterRequest, userId: UInt): UInt {
        val valid = request.validated()
        return suspendTransaction(database) {
            requireRoom(userId, valid.view)
            val now = System.currentTimeMillis()
            SavedFilters.insert {
                it.fill(valid, now)
                it[view] = valid.view
                it[createdBy] = userId
                it[createdAt] = now
            }[SavedFilters.id].value
        }
    }

    /** Answers who may before it looks at what they sent, so the request never tells a stranger that a private one exists. */
    suspend fun update(id: UInt, request: SavedFilterRequest, userId: UInt) = suspendTransaction(database) {
        val stored = requireCreator(id, userId)
        val valid = request.validated()
        if (valid.view != stored) throw BadRequestException("view cannot be changed")
        SavedFilters.update({ SavedFilters.id eq id }) { it.fill(valid, System.currentTimeMillis()) }
    }

    suspend fun delete(id: UInt, userId: UInt) = suspendTransaction(database) {
        requireCreator(id, userId)
        SavedFilters.update({ SavedFilters.id eq id }) { it[markedAsDeleted] = true }
    }

    /** The verdict on [userId] before a body is read; the change itself decides again under its lock. */
    suspend fun requireChangeable(id: UInt, userId: UInt) = suspendTransaction(database) { requireCreator(id, userId) }

    /**
     * Refuses one more than [MAX_SAVED_FILTERS_PER_VIEW]. It locks what the person keeps on the page and counts in a second statement:
     * a create that waited for the lock then sees the row of the one it waited for. Runs in the caller's transaction.
     */
    private suspend fun requireRoom(userId: UInt, view: FilterView) {
        val kept = (SavedFilters.createdBy eq userId) and (SavedFilters.view eq view) and (SavedFilters.markedAsDeleted eq false)
        SavedFilters.select(SavedFilters.id).where { kept }.forUpdate().toList()
        if (SavedFilters.selectAll().where { kept }.count() >= MAX_SAVED_FILTERS_PER_VIEW) throw SavedFilterLimit()
    }

    /**
     * Somebody else's PRIVATE one is not found; a PUBLIC one everybody sees anyway, so there it is an honest `403`. Answers the page
     * of the row, which it holds locked.
     */
    private suspend fun requireCreator(id: UInt, userId: UInt): FilterView {
        val stored = SavedFilters.selectAll().where { visibleTo(userId) and (SavedFilters.id eq id) }.forUpdate().singleOrNull()
        val view = stored?.viewOrNull() ?: throw NotFoundException("Saved filter not found")
        if (stored[SavedFilters.createdBy].value != userId) throw ForbiddenException("Only its creator may change saved filters")
        return view
    }

    /** The list asks for one page's name, so a row with a name that is none is never read; this is what names it in the log. */
    private suspend fun noticeUnknownViews() = noticeDamaged(
        census = "saved_filters.view",
        kind = "Saved filter",
        table = "saved_filters",
        column = "view",
        damaged = "NOT t.marked_as_deleted AND NOT ${known<FilterView>("t.view")}",
    )

    private fun UpdateBuilder<*>.fill(request: SavedFilterRequest, now: Long) {
        this[SavedFilters.name] = request.name
        this[SavedFilters.visibility] = request.visibility
        this[SavedFilters.params] = Json.encodeToString(request.params)
        this[SavedFilters.updatedAt] = now
    }

    private fun ResultRow.stored() = StoredRow("Saved filter", this[SavedFilters.id].value)

    /** A page that was damaged outside the app cannot be told, and neither can the row. */
    private fun ResultRow.viewOrNull(): FilterView? = enumOrNull(SavedFilters.view, stored(), "view", leftOut = true)

    /** Parameters that were damaged outside the app read as none; the decoder's message holds the text, so it goes nowhere. */
    private fun ResultRow.readParams(): List<FilterParam> = try {
        Json.decodeFromString<List<FilterParam>>(this[SavedFilters.params])
    } catch (_: IllegalArgumentException) {
        DamagedRows.report(stored(), "params", leftOut = false)
        emptyList()
    }

    /** A visibility that was damaged outside the app reads as PRIVATE, which is what the statements that find it already take it for. */
    private fun ResultRow.toResponse(view: FilterView) = SavedFilterResponse(
        id = this[SavedFilters.id].value,
        name = this[SavedFilters.name],
        visibility = enumOrNull(SavedFilters.visibility, stored(), "visibility") ?: FilterVisibility.PRIVATE,
        view = view,
        params = readParams(),
        createdBy = this[SavedFilters.createdBy].value,
        createdByName = this[UserService.Users.name],
        createdAt = this[SavedFilters.createdAt],
        updatedAt = this[SavedFilters.updatedAt],
    )
}
