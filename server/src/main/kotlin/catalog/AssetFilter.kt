package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.paging.optionalBoolean
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.repeatedValues
import ch.nokillswit.infra.paging.singleValue
import ch.nokillswit.suggestions.waitingSuggestions
import io.ktor.http.Parameters
import io.ktor.server.plugins.BadRequestException

/**
 * The filters the asset list and the graph share; every one set must hold. [hasWaitingSuggestions] is the ONE filter of the confirmed
 * catalog that asks what waits (`suggestions/SuggestionCounts.kt`), and it is for people looking at the list of tables or columns:
 * only [assetListFilter] sets it, so the graph, the query language, a saved query and the tools of a key never do (a key cannot
 * search, filter or enumerate by what waits; only the per-asset number `suggestionsOfOthers` of `get_asset` exists).
 * `SuggestionSeparationTest` pins that.
 */
data class AssetFilter(
    val kind: AssetKind,
    val state: AssetState = AssetState.ACTIVE,
    val search: String? = null,
    val databaseId: UInt? = null,
    val schemaId: UInt? = null,
    val tableId: UInt? = null,
    val parentId: UInt? = null,
    val classificationKeys: List<String> = emptyList(),
    val unclassified: Boolean = false,
    val ownerKeys: List<String> = emptyList(),
    val unowned: Boolean = false,
    val origin: DataOrigin? = null,
    val described: Boolean? = null,
    val tableType: TableType? = null,
    val linked: LinkKind? = null,
    val dataType: String? = null,
    val hasWaitingSuggestions: Boolean? = null,
    val toadieReference: ToadieLinkFilter? = null,
)

/** As many owner keys as an asset has classifications: more is a request that was not thought through. */
private const val MAX_OWNER_FILTER_KEYS = 50
internal const val MAX_SEARCH_LENGTH = 200
private const val MAX_SEARCH_WORDS = 10
private val WHITESPACE = Regex("\\s+")

/** The filters both endpoints read from the query string. */
fun Parameters.assetFilter(kind: AssetKind): AssetFilter {
    val keys = repeatedValues("classification")
    if (keys.size > MAX_CLASSIFICATIONS_PER_ASSET) throw BadRequestException("Too many classification values")
    val owners = repeatedValues("owner")
    if (owners.size > MAX_OWNER_FILTER_KEYS) throw BadRequestException("Too many owner values")
    return AssetFilter(
        kind = kind,
        search = searchText("q"),
        databaseId = optionalId("databaseId"),
        schemaId = optionalId("schemaId"),
        classificationKeys = keys,
        unclassified = optionalBoolean("unclassified") ?: false,
        ownerKeys = owners,
        unowned = optionalBoolean("unowned") ?: false,
        origin = optionalEnum<DataOrigin>("origin"),
        described = optionalBoolean("described"),
        tableType = optionalEnum<TableType>("tableType"),
        toadieReference = optionalEnum<ToadieLinkFilter>("toadieReference"),
    )
}

/** The asset list's own filters on top of the shared ones. */
fun Parameters.assetListFilter(): AssetFilter {
    val state = optionalEnum<AssetState>("state") ?: AssetState.ACTIVE
    if (state == AssetState.DELETED) throw BadRequestException("Unknown state: DELETED (allowed: ACTIVE, REMOVED)")
    val filter = assetFilter(optionalEnum<AssetKind>("kind") ?: AssetKind.TABLE)
    val hasWaiting = optionalBoolean("hasWaitingSuggestions")
    if (hasWaiting != null && filter.kind != AssetKind.TABLE && filter.kind != AssetKind.COLUMN) {
        throw BadRequestException("hasWaitingSuggestions only applies to tables and columns, not to ${filter.kind} assets")
    }
    return filter.copy(
        hasWaitingSuggestions = hasWaiting,
        state = state,
        tableId = optionalId("tableId"),
        parentId = optionalId("parentId"),
        linked = optionalEnum<LinkKind>("linked"),
        dataType = searchText("dataType"),
    )
}

fun Parameters.optionalId(name: String): UInt? {
    val raw = singleValue(name)?.takeIf { it.isNotBlank() } ?: return null
    return raw.toUIntOrNull() ?: throw BadRequestException("$name must be a non-negative integer")
}

fun Parameters.searchText(name: String): String? = optionalString(name)?.trim()?.also {
    if (it.length > MAX_SEARCH_LENGTH) throw BadRequestException("$name must be at most $MAX_SEARCH_LENGTH characters")
}

/** The filter as conditions over `assets` aliased [a], for who sees what [reach] does. */
fun AssetFilter.conditions(a: String, reach: Reach): List<SqlText> = buildList {
    add(SqlText(inSoundDatabase(a)))
    reach.seen("$a.database_id")?.let { add(it) }
    add(SqlText("$a.kind = ").bind(kind.name))
    add(SqlText("$a.state = ").bind(state.name))
    parentId?.let { add(SqlText("$a.parent_id = ").bind(it)) }
    databaseId?.let { add(SqlText("$a.database_id = ").bind(it)) }
    schemaId?.let { add(if (kind == AssetKind.SCHEMA) SqlText("$a.id = ").bind(it) else SqlText("$a.schema_id = ").bind(it)) }
    tableId?.let { add(if (kind == AssetKind.TABLE) SqlText("$a.id = ").bind(it) else SqlText("$a.table_id = ").bind(it)) }
    tableType?.let { add(SqlText("$a.table_type = ").bind(it.name)) }
    search?.let { addAll(searchConditions(a, it)) }
    dataType?.let { add(SqlText().containsNormalized("$a.data_type", it)) }
    if (classificationKeys.isNotEmpty()) {
        add(classified(a) { SqlText("c.key = ").bindAnyText(classificationKeys) })
    }
    if (unclassified) add(SqlText("NOT ").add(classified(a) { SqlText("TRUE") }))
    if (ownerKeys.isNotEmpty()) {
        val owned = ownedBy(a) { SqlText("o.key = ").bindAnyText(ownerKeys) }
        val narrowed = listOfNotNull(parentId, databaseId, schemaId, tableId).isNotEmpty()
        add(if (narrowed) owned else asHashedSet(owned))
    }
    if (unowned) add(unowned(a))
    origin?.let { add(originCondition(a, it)) }
    described?.let { add(SqlText(if (it) "${description(a)} IS NOT NULL" else "${description(a)} IS NULL")) }
    linked?.let { add(linkedCondition(a, kind, it, reach)) }
    toadieReference?.let { add(toadieCondition(a, it)) }
    hasWaitingSuggestions?.let { add(waitingSuggestions(a, kind, it)) }
}

/** Hypatia's own description, or the comment in the database. Both are NULL rather than blank. */
fun description(a: String): String = "COALESCE($a.description, $a.db_comment)"

private fun searchConditions(a: String, search: String): List<SqlText> =
    search.split(WHITESPACE).filter { it.isNotEmpty() }.take(MAX_SEARCH_WORDS).map { word ->
        SqlText().containsAssetText("$a.name", word).sql(" OR ")
            .containsAssetText("$a.description", word).sql(" OR ").containsAssetText("$a.db_comment", word)
    }

/**
 * Whether the asset [a] carries a classification for which [matching] (a condition over `classifications c`) holds: its own, one
 * inherited from its table, schema or database, or, for a table, one of its columns'. The subqueries do not depend on [a], so
 * PostgreSQL evaluates each once and hashes it however many assets are tested. Never NULL, so it can be negated.
 */
fun classified(a: String, matching: () -> SqlText): SqlText {
    fun carriers() = ownClassified(matching)
    return SqlText("COALESCE($a.id IN (").add(carriers())
        .sql(") OR $a.table_id IN (").add(carriers())
        .sql(") OR $a.schema_id IN (").add(carriers())
        .sql(") OR $a.database_id IN (SELECT r.database_id FROM assets r WHERE r.kind = 'DATABASE' AND r.id IN (").add(carriers())
        .sql(")) OR $a.id IN (SELECT k.table_id FROM assets k WHERE k.table_id IS NOT NULL AND k.state = 'ACTIVE' AND k.id IN (")
        .add(carriers()).sql(")), FALSE)")
}

/** The ids of the assets that carry a classification themselves for which [matching] holds. */
fun ownClassified(matching: () -> SqlText): SqlText =
    SqlText("SELECT ac.asset_id FROM asset_classifications ac JOIN classifications c ON c.id = ac.classification_id WHERE ")
        .add(matching())

/**
 * The id of the owner in effect for the asset [a], whatever its kind: its own, else the one Toadie gives it ([toadieOwnerOf]), else
 * the same two of its table, then of its schema, then of its database. The nearest replaces the ones above (unlike classifications,
 * which add up), and a column has none of its own. NULL when there is none.
 * The one definition of "in effect" in SQL: the filters, the overview and the query language all read it.
 *
 * Toadie's owner of the table and of the schema is looked up by the id the row has, outside the subquery of their hand-set owner:
 * inside, PostgreSQL costs the object of [toadieOwnerOf] again for every row and then picks plans that are several times slower.
 */
fun ownerInEffect(a: String): String {
    fun handSet(where: String) = "(SELECT h.owner_id FROM assets h WHERE $where)"
    val database = "(SELECT COALESCE(h.owner_id, ${toadieOwnerOf("h.id")}) FROM assets h " +
        "WHERE h.database_id = $a.database_id AND h.kind = 'DATABASE')"
    return "COALESCE($a.owner_id, ${toadieOwnerOf("$a.id")}, " +
        "${handSet("h.id = $a.table_id")}, ${toadieOwnerOf("$a.table_id")}, " +
        "${handSet("h.id = $a.schema_id")}, ${toadieOwnerOf("$a.schema_id")}, $database)"
}

/**
 * Whether the asset [a], or for a column its table, has an owner in effect for which [matching] (a condition over `owners o`) holds.
 * A column has the owner of its table, so only the assets above columns are asked; the subquery does not depend on [a], so
 * PostgreSQL can evaluate it once however many assets are tested (over the whole catalog [asHashedSet] makes sure that it does).
 * For the opposite see [unowned].
 */
fun ownedBy(a: String, matching: () -> SqlText): SqlText =
    SqlText("COALESCE($a.table_id, $a.id) IN (SELECT x.id FROM assets x WHERE x.kind <> 'COLUMN' AND ${ownerInEffect("x")} IN (")
        .sql("SELECT o.id FROM owners o WHERE ").add(matching()).sql("))")

/**
 * The `IN` of [condition] as a set built once and probed by its hash, not a join that PostgreSQL chooses: for [ownedBy] over the
 * whole catalog. A prepared statement's generic plan expects a few times fewer columns than there are, asks the owner of each in a
 * nested loop and takes four times as long (measured with 500,000 columns: 1.3 s as a join, 0.27 s as a set). A list narrowed to
 * a database, a schema or a table keeps the join, which asks only the owners of that part.
 */
private fun asHashedSet(condition: SqlText): SqlText = SqlText("(").add(condition).sql(") IS TRUE")

/**
 * Whether nobody answers for the asset [a]. Not a negated [ownedBy]: PostgreSQL cannot join a `NOT IN`, and once most tables have an
 * owner its list may no longer fit in memory, when it is read again for every asset.
 */
private fun unowned(a: String): SqlText = SqlText(
    "NOT EXISTS (SELECT 1 FROM assets x WHERE x.id = COALESCE($a.table_id, $a.id) AND ${ownerInEffect("x")} IS NOT NULL)",
)

private fun originCondition(a: String, origin: DataOrigin): SqlText =
    SqlText("$a.origin = ").bind(origin.name)
        .sql(" OR $a.id IN (SELECT k.table_id FROM assets k WHERE k.table_id IS NOT NULL AND k.state = 'ACTIVE' AND k.origin = ")
        .bind(origin.name).sql(")")

private fun linkedCondition(a: String, kind: AssetKind, link: LinkKind, reach: Reach): SqlText {
    fun end(column: String): SqlText {
        val ends = SqlText("SELECT l.$column FROM asset_links l WHERE l.active AND ${linkEndsSound("l")} AND l.kind = ").bind(link.name)
        reach.seenLink("l")?.let { ends.sql(" AND ").add(it) }
        return ends
    }
    return when (kind) {
        AssetKind.COLUMN -> SqlText("$a.id IN (").add(end("source_id")).sql(") OR $a.id IN (").add(end("target_id")).sql(")")
        AssetKind.TABLE ->
            SqlText("$a.id IN (").add(end("source_table_id")).sql(") OR $a.id IN (").add(end("target_table_id")).sql(")")
        else -> {
            val level = if (kind == AssetKind.SCHEMA) "$a.id = t.schema_id" else "$a.database_id = t.database_id"
            SqlText("EXISTS (SELECT 1 FROM assets t WHERE $level AND (t.id IN (").add(end("source_table_id"))
                .sql(") OR t.id IN (").add(end("target_table_id")).sql(")))")
        }
    }
}
