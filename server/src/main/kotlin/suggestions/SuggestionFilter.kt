package ch.nokillswit.suggestions

import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.optionalId
import ch.nokillswit.catalog.searchText
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import io.ktor.http.Parameters
import io.ktor.server.plugins.BadRequestException

private const val MAX_CLASSIFICATION_KEY_LENGTH = 63

/**
 * What the list of suggestions is narrowed by; every one set must hold. [status] is PENDING unless said otherwise, and [condition]
 * is only a question about pending suggestions. [databaseId], [schemaId] and [tableId] judge the asset (a link's source: a table or its
 * columns for [tableId]); only [assetId] finds either end of a link, and [startsAtId] is the one asset a suggestion is about (what a
 * link starts at, not where it ends: the tools' `within` on a column).
 *
 * A suggestion whose asset is DELETED (its database left the catalog) is in no answer, whatever its status.
 */
data class SuggestionFilter(
    val status: SuggestionStatus = SuggestionStatus.PENDING,
    val kind: SuggestionKind? = null,
    val condition: SuggestionCondition? = null,
    val databaseId: UInt? = null,
    val schemaId: UInt? = null,
    val tableId: UInt? = null,
    val assetId: UInt? = null,
    val startsAtId: UInt? = null,
    val classificationKey: String? = null,
    val clientId: UInt? = null,
    val search: String? = null,
    /** The link suggestions between two places of the catalog: what one line of the graph stands for (`SuggestionLinkScope.kt`). */
    val link: SuggestedLinkScope? = null,
)

fun Parameters.suggestionFilter(): SuggestionFilter {
    val status = optionalEnum<SuggestionStatus>("status") ?: SuggestionStatus.PENDING
    val condition = optionalEnum<SuggestionCondition>("condition")
    if (condition != null && status != SuggestionStatus.PENDING) {
        throw BadRequestException("condition only applies to PENDING suggestions, not to $status ones")
    }
    val classificationKey = optionalString("classification")?.trim()?.also {
        if (it.length > MAX_CLASSIFICATION_KEY_LENGTH) {
            throw BadRequestException("classification must be at most $MAX_CLASSIFICATION_KEY_LENGTH characters")
        }
    }
    return SuggestionFilter(
        status = status,
        kind = optionalEnum<SuggestionKind>("kind"),
        condition = condition,
        databaseId = optionalId("databaseId"),
        schemaId = optionalId("schemaId"),
        tableId = optionalId("tableId"),
        assetId = optionalId("assetId"),
        classificationKey = classificationKey,
        clientId = optionalId("clientId"),
        search = searchText("q"),
        link = suggestedLinkScope(),
    )
}

/**
 * The filter as conditions over the joins of `SUGGESTION_JOINS`: `sg` the suggestion, `a` its asset, `ta` the other end, `c` the
 * classification. The text searched is the asset's name, the suggested text and the two names of a suggested reference to Toadie
 * (each by itself); LIKE wildcards in it are escaped
 * (`SqlText.containsNormalized`). A suggestion exists for [reach] only when it sees every asset the suggestion names: its own and,
 * for a link, the other end. A person sees everything, and nothing is then added to the text.
 */
internal fun SuggestionFilter.conditions(reach: Reach): List<SqlText> = buildList {
    add(SqlText("a.state <> 'DELETED'"))
    add(SqlText("${inSoundDatabase("a")} AND ${soundSuggestion("sg")}"))
    reach.seen("a.database_id")?.let { add(it) }
    reach.seen("ta.database_id")?.let { add(SqlText("sg.kind <> 'LINK' OR ").add(it)) }
    add(SqlText("sg.status = ").bind(status.name))
    kind?.let { add(SqlText("sg.kind = ").bind(it.name)) }
    condition?.let { add(SqlText("($SUGGESTION_CONDITION) = ").bind(it.name)) }
    databaseId?.let { add(SqlText("a.database_id = ").bind(it)) }
    schemaId?.let { add(SqlText("(a.id = ").bind(it).sql(" OR a.schema_id = ").bind(it).sql(")")) }
    tableId?.let { add(SqlText("(a.id = ").bind(it).sql(" OR a.table_id = ").bind(it).sql(")")) }
    assetId?.let { add(SqlText("(sg.asset_id = ").bind(it).sql(" OR sg.target_id = ").bind(it).sql(")")) }
    startsAtId?.let { add(SqlText("sg.asset_id = ").bind(it)) }
    classificationKey?.let { add(SqlText("c.key = ").bind(it)) }
    clientId?.let { add(SqlText("sg.client_id = ").bind(it)) }
    search?.let { text ->
        val searched = listOf("a.name", "sg.text_value", "sg.toadie_blueprint", "sg.toadie_identifier")
        add(searched.map { SqlText().containsNormalized(it, text) }.joined(" OR "))
    }
    link?.let { addAll(it.conditions()) }
}
