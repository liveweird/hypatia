package ch.nokillswit.toadie

import ch.nokillswit.catalog.MAX_TOADIE_BLUEPRINT_LENGTH
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.catalog.searchText
import ch.nokillswit.infra.paging.singleValue
import io.ktor.http.Parameters
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** What a search box shows at once. */
internal const val MAX_TOADIE_SEARCH_RESULTS = 20

/** An entity that is still in Toadie, as a person picks it: nothing of it but its two names and its title. */
@Serializable
data class ToadieEntityMatch(val blueprint: String, val identifier: String, val title: String?)

/**
 * [copyRead] false: nothing could be searched, because the server does not read Toadie or has not read it yet; [items] is empty
 * then, which is not "nothing found". [truncated]: more entities match than the list holds.
 */
@Serializable
data class ToadieEntitySearch(val copyRead: Boolean, val items: List<ToadieEntityMatch>, val truncated: Boolean)

/** How many relation names are offered at once. */
private const val MAX_TOADIE_RELATION_NAMES = 200

/** A relation name of the copy, and how many relations have it. */
@Serializable
data class ToadieRelationCount(val relation: String, val count: Int)

@Serializable
data class ToadieRelationList(val items: List<ToadieRelationCount>)

/** Whether the entity at the [end] of the relation `r` is gone. */
private fun gone(end: String) = "EXISTS (SELECT 1 FROM toadie_entities e WHERE e.id = r.$end AND e.gone_since IS NOT NULL)"

/** What a search asks: [text] and [blueprint] null where the request leaves them out or blank. */
internal class ToadieSearchRequest(val text: String?, val blueprint: String?)

internal fun Parameters.toadieSearchRequest(): ToadieSearchRequest {
    val blueprint = singleValue("blueprint")?.takeIf { it.isNotBlank() }
    if (blueprint != null && blueprint.length > MAX_TOADIE_BLUEPRINT_LENGTH) {
        throw BadRequestException("blueprint must be at most $MAX_TOADIE_BLUEPRINT_LENGTH characters")
    }
    return ToadieSearchRequest(searchText("q"), blueprint)
}

/** `value`, folded as both sides of a search are: without diacritics and case, by PostgreSQL alone. */
private fun folded(value: String) = "LOWER(public.unaccent($value))"

/**
 * Searching the entities of Hypatia's copy of Toadie (`.claude/docs/catalog-model.md` "References to Toadie"), which holds at most
 * 10,000: a scan, without a search index (`.claude/docs/persistence.md` "Toadie copy (V27)").
 */
internal class ToadieSearch(private val database: R2dbcDatabase) {
    /**
     * The entities still in Toadie whose title, identifier or blueprint holds the text, without case and diacritics: those whose title
     * or identifier is the text first, then those that start with it, then those that hold it, then those whose blueprint alone does;
     * by title within each. Without a text, the first ones by title.
     */
    suspend fun search(request: ToadieSearchRequest): ToadieEntitySearch = suspendTransaction(database) {
        val read = toadieIsRead() &&
            SqlText("SELECT id FROM toadie_status WHERE id = 1 AND last_success_at IS NOT NULL").rows { true }.isNotEmpty()
        if (!read) return@suspendTransaction ToadieEntitySearch(copyRead = false, items = emptyList(), truncated = false)
        val query = SqlText(
            "SELECT e.blueprint, e.identifier, NULLIF(e.title, '') AS title FROM toadie_entities e WHERE e.gone_since IS NULL",
        )
        request.blueprint?.let { query.sql(" AND LOWER(e.blueprint) = LOWER(").bind(it).sql(")") }
        val text = request.text
        if (text != null) {
            query.sql(" AND (").containsNormalized("e.title", text)
                .sql(" OR ").containsNormalized("e.identifier", text)
                .sql(" OR ").containsNormalized("e.blueprint", text)
                .sql(")")
        }
        query.sql(" ORDER BY ")
        if (text != null) query.add(rank(text)).sql(", ")
        val found = query.sql("${folded("COALESCE(NULLIF(e.title, ''), e.identifier)")}, e.blueprint, e.identifier, e.id LIMIT ")
            .bind((MAX_TOADIE_SEARCH_RESULTS + 1).toLong())
            .rows { ToadieEntityMatch(it.text("blueprint"), it.text("identifier"), it.textOrNull("title")) }
        ToadieEntitySearch(true, found.take(MAX_TOADIE_SEARCH_RESULTS), found.size > MAX_TOADIE_SEARCH_RESULTS)
    }

    /**
     * The relation names of the copy, the most frequent first and then by name, for choosing those that mean use. Relations of
     * entities that are gone are left out. Read from the copy whether or not Toadie is read just now.
     */
    suspend fun relations(): ToadieRelationList = suspendTransaction(database) {
        val names = SqlText(
            "SELECT r.relation, count(*) AS uses FROM toadie_relations r WHERE NOT ${gone("from_id")} AND NOT ${gone("to_id")} " +
                "GROUP BY r.relation ORDER BY uses DESC, r.relation LIMIT ",
        ).bind(MAX_TOADIE_RELATION_NAMES.toLong()).rows { ToadieRelationCount(it.text("relation"), it.int("uses")) }
        ToadieRelationList(names)
    }

    /** 0 the text itself, 1 starts with it, 2 holds it (title or identifier); 3 only the blueprint matched. */
    private fun rank(text: String): SqlText {
        fun SqlText.either(condition: SqlText.(column: String) -> SqlText): SqlText =
            condition("e.title").sql(" OR ").condition("e.identifier")
        return SqlText("CASE WHEN ").either { sql("${folded(it)} = LOWER(public.unaccent(").bind(text).sql("))") }
            .sql(" THEN 0 WHEN ").either { sql("starts_with(${folded(it)}, LOWER(public.unaccent(").bind(text).sql(")))") }
            .sql(" THEN 1 WHEN ").either { containsNormalized(it, text) }
            .sql(" THEN 2 ELSE 3 END")
    }
}
